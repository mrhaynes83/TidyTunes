package com.mrhaynes.routeplanner

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

data class GeoPoint(val lat: Double, val lng: Double)

/**
 * Orders stops into a short route (a travelling-salesman heuristic).
 *
 * Uses straight-line distances, a nearest-neighbour start, then 2-opt and
 * Or-opt improvements with several random restarts. Handles hundreds of stops
 * in well under a second on a phone.
 */
object RouteOptimizer {
    private const val EARTH_RADIUS_M = 6_371_000.0

    fun distanceMeters(a: GeoPoint, b: GeoPoint): Double {
        val dLat = Math.toRadians(b.lat - a.lat)
        val dLng = Math.toRadians(b.lng - a.lng)
        val h = sin(dLat / 2).pow(2) +
            cos(Math.toRadians(a.lat)) * cos(Math.toRadians(b.lat)) * sin(dLng / 2).pow(2)
        return 2 * EARTH_RADIUS_M * asin(min(1.0, sqrt(h)))
    }

    /**
     * Total length of visiting [stops] in order, starting at [start] and then
     * driving to [end] (null = the route stops at the last stop).
     */
    fun routeLength(start: GeoPoint, stops: List<GeoPoint>, end: GeoPoint?): Double {
        if (stops.isEmpty()) return end?.let { distanceMeters(start, it) } ?: 0.0
        var total = distanceMeters(start, stops[0])
        for (i in 1 until stops.size) total += distanceMeters(stops[i - 1], stops[i])
        if (end != null) total += distanceMeters(stops.last(), end)
        return total
    }

    /** Straight-line distances between every pair of [points]. */
    fun matrix(points: List<GeoPoint>): Array<DoubleArray> =
        Array(points.size) { i -> DoubleArray(points.size) { j -> distanceMeters(points[i], points[j]) } }

    /**
     * Returns indices into [stops] in the order they should be visited.
     * The route begins at [start] and, if [end] is given, finishes there
     * (pass the start again for a round trip).
     */
    fun optimize(
        start: GeoPoint,
        stops: List<GeoPoint>,
        end: GeoPoint?,
        restarts: Int = defaultRestarts(stops.size),
        seed: Long = 42L,
    ): List<Int> {
        val n = stops.size
        if (n <= 1) return List(n) { it }
        // Node 0 is the start, 1..n the stops, n+1 the end (if any).
        val dist = matrix(listOf(start) + stops + listOfNotNull(end))
        val solver = Solver(dist, pathSize = n + 1, endNode = if (end != null) n + 1 else -1, pinnedAt = emptyMap())
        return solver.best(restarts, seed).drop(1).map { it - 1 }
    }

    /**
     * Plans a route from [base] using straight-line distances.
     * See [planMatrix] for the options.
     */
    fun plan(
        base: GeoPoint,
        stops: List<GeoPoint>,
        returnToBase: Boolean,
        farthestFirst: Boolean,
        pins: Map<Int, Int> = emptyMap(),
    ): List<Int> = planMatrix(matrix(listOf(base) + stops), returnToBase, farthestFirst, pins)

    /**
     * Plans a route and returns stop indexes in visiting order.
     *
     * [dist] holds distances between every pair: index 0 is the base (where
     * the route starts), 1..n are the stops. Road distances work as well as
     * straight-line ones.
     * - [returnToBase]: the route ends back at the base.
     * - [farthestFirst]: go straight to the stop farthest from the base, then
     *   work back toward the base, visiting the rest on the way.
     * - [pins]: stop index -> position (0 = first) that stop must keep.
     */
    fun planMatrix(
        dist: Array<DoubleArray>,
        returnToBase: Boolean,
        farthestFirst: Boolean,
        pins: Map<Int, Int> = emptyMap(),
        restarts: Int = defaultRestarts(dist.size - 1),
        seed: Long = 42L,
    ): List<Int> {
        val n = dist.size - 1
        if (n <= 0) return emptyList()
        val fixed = normalizePins(pins, n).toMutableMap()
        if (farthestFirst && n >= 2 && 0 !in fixed) {
            // The farthest stop that isn't pinned elsewhere goes first.
            val pinnedStops = fixed.values.toSet()
            (0 until n).filter { it !in pinnedStops }.maxByOrNull { dist[0][it + 1] }?.let { fixed[0] = it }
        }
        if (n == 1) return listOf(0)
        // Farthest first always aims back toward the base, even if the trip ends at the last stop.
        val endNode = if (returnToBase || farthestFirst) 0 else -1
        val pinnedAt = fixed.entries.associate { (position, stop) -> position + 1 to stop + 1 }
        val solver = Solver(dist, pathSize = n + 1, endNode = endNode, pinnedAt = pinnedAt)
        return solver.best(restarts, seed).drop(1).map { it - 1 }
    }

    /**
     * Turns stop -> wanted position into position -> stop, keeping positions
     * in range and moving a pin to the nearest free spot if two want the same.
     */
    fun normalizePins(pins: Map<Int, Int>, n: Int): Map<Int, Int> {
        val taken = BooleanArray(n)
        val result = mutableMapOf<Int, Int>()
        for ((stop, wanted) in pins.entries.filter { it.key in 0 until n }.sortedBy { it.value }) {
            val start = wanted.coerceIn(0, n - 1)
            var position = start
            while (position < n && taken[position]) position++
            if (position == n) {
                position = start
                while (position >= 0 && taken[position]) position--
            }
            if (position < 0) continue
            taken[position] = true
            result[position] = stop
        }
        return result
    }

    private fun defaultRestarts(n: Int) = when {
        n <= 15 -> 40
        n <= 60 -> 25
        n <= 150 -> 8
        else -> 2
    }

    /**
     * Works on paths of node indices where node 0 (the start) is always first.
     * After the last node the route continues to [endNode], unless it is -1.
     * [pinnedAt] maps path positions to the node that must stay there; moves
     * never shift a pinned node.
     */
    private class Solver(
        private val d: Array<DoubleArray>,
        private val pathSize: Int,
        private val endNode: Int,
        private val pinnedAt: Map<Int, Int>,
    ) {
        private val eps = 1e-9
        private val hasPins = pinnedAt.isNotEmpty()
        private val pinnedPos = BooleanArray(pathSize).also { flags -> pinnedAt.keys.forEach { flags[it] = true } }
        private val pinPrefix = IntArray(pathSize + 1).also { sums ->
            for (i in 0 until pathSize) sums[i + 1] = sums[i] + if (pinnedPos[i]) 1 else 0
        }
        private val freeNodes = (1 until pathSize).filter { it !in pinnedAt.values }

        /** Number of pinned positions in a..b (inclusive). */
        private fun pinsIn(a: Int, b: Int): Int = if (a > b) 0 else pinPrefix[b + 1] - pinPrefix[a]

        fun best(restarts: Int, seed: Long): List<Int> {
            var best = improve(nearestNeighbor())
            var bestCost = cost(best)
            val random = Random(seed)
            repeat(restarts) {
                val tour = improve(randomTour(random))
                val cost = cost(tour)
                if (cost < bestCost - eps) {
                    best = tour
                    bestCost = cost
                }
            }
            return best
        }

        fun cost(path: List<Int>): Double {
            var total = 0.0
            for (i in 1 until path.size) total += d[path[i - 1]][path[i]]
            if (endNode >= 0) total += d[path.last()][endNode]
            return total
        }

        fun nearestNeighbor(): MutableList<Int> {
            val visited = BooleanArray(pathSize)
            val path = mutableListOf(0)
            visited[0] = true
            for (position in 1 until pathSize) {
                val pinned = pinnedAt[position]
                if (pinned != null) {
                    visited[pinned] = true
                    path.add(pinned)
                    continue
                }
                val last = path.last()
                var bestNode = -1
                var bestDist = Double.MAX_VALUE
                for (j in freeNodes) {
                    if (!visited[j] && d[last][j] < bestDist) {
                        bestDist = d[last][j]
                        bestNode = j
                    }
                }
                visited[bestNode] = true
                path.add(bestNode)
            }
            return path
        }

        fun randomTour(random: Random): MutableList<Int> {
            val shuffled = freeNodes.shuffled(random).iterator()
            return MutableList(pathSize) { position ->
                when {
                    position == 0 -> 0
                    else -> pinnedAt[position] ?: shuffled.next()
                }
            }
        }

        fun improve(path: MutableList<Int>): MutableList<Int> {
            var improved = true
            while (improved) {
                improved = twoOpt(path) or orOpt(path)
                if (hasPins) improved = swap(path) or improved
            }
            return path
        }

        /** Node after position [k]: the next stop, the end node, or -1 for none. */
        private fun next(path: List<Int>, k: Int): Int =
            if (k < path.size - 1) path[k + 1] else endNode

        private fun dist(a: Int, b: Int): Double = if (a < 0 || b < 0) 0.0 else d[a][b]

        /** Reverses a section of the path when that makes it shorter (never across a pin). */
        private fun twoOpt(path: MutableList<Int>): Boolean {
            var any = false
            val n = path.size
            var changed = true
            while (changed) {
                changed = false
                for (i in 1 until n - 1) {
                    if (pinnedPos[i]) continue
                    val a = path[i - 1]
                    val b = path[i]
                    for (j in i + 1 until n) {
                        if (pinnedPos[j]) break
                        val c = path[j]
                        val e = next(path, j)
                        val delta = dist(a, c) + dist(b, e) - dist(a, b) - dist(c, e)
                        if (delta < -eps) {
                            path.subList(i, j + 1).reverse()
                            changed = true
                            any = true
                            break
                        }
                    }
                    if (changed) break
                }
            }
            return any
        }

        /** Moves runs of 1-3 stops (optionally flipped) to a better spot, without shifting a pin. */
        private fun orOpt(path: MutableList<Int>): Boolean {
            val n = path.size
            for (len in 1..3) {
                for (i in 1..n - len) {
                    val segEnd = i + len - 1
                    if (pinsIn(i, segEnd) > 0) continue
                    val prev = path[i - 1]
                    val first = path[i]
                    val last = path[segEnd]
                    val after = next(path, segEnd)
                    val removeGain = dist(prev, first) + dist(last, after) - dist(prev, after)

                    for (p in 0 until n) {
                        if (p >= i - 1 && p <= segEnd) continue
                        // Stops between the old and new spot shift by len; none may be pinned.
                        val shifted = if (p > segEnd) pinsIn(segEnd + 1, p) else pinsIn(p + 1, i - 1)
                        if (shifted > 0) continue
                        val x = path[p]
                        val y = next(path, p)
                        val forward = dist(x, first) + dist(last, y) - dist(x, y)
                        val reversed = dist(x, last) + dist(first, y) - dist(x, y)
                        val insertCost = min(forward, reversed)
                        if (insertCost - removeGain < -eps) {
                            val segment = path.subList(i, i + len).toMutableList()
                            if (reversed < forward) segment.reverse()
                            repeat(len) { path.removeAt(i) }
                            val at = path.indexOf(x) + 1
                            path.addAll(at, segment)
                            return true
                        }
                    }
                }
            }
            return false
        }

        /** Swaps two unpinned stops when that helps; lets stops move past pins. */
        private fun swap(path: MutableList<Int>): Boolean {
            var any = false
            val n = path.size
            for (a in 1 until n) {
                if (pinnedPos[a]) continue
                for (b in a + 1 until n) {
                    if (pinnedPos[b]) continue
                    val edges = sortedSetOf(a - 1, a, b - 1, b)
                    val before = edges.sumOf { dist(path[it], next(path, it)) }
                    path[a] = path[b].also { path[b] = path[a] }
                    val after = edges.sumOf { dist(path[it], next(path, it)) }
                    if (after < before - eps) {
                        any = true
                    } else {
                        path[a] = path[b].also { path[b] = path[a] }
                    }
                }
            }
            return any
        }
    }
}
