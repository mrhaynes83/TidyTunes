package com.mrhaynes.routeplanner

import java.util.Locale

/** Small helpers for road routes that don't need Android. */
object RoadMath {

    /** Decodes a Google encoded polyline into points. */
    fun decodePolyline(encoded: String): List<GeoPoint> {
        val points = mutableListOf<GeoPoint>()
        var index = 0
        var lat = 0
        var lng = 0
        while (index < encoded.length) {
            var result = 0
            var shift = 0
            var b: Int
            do {
                b = encoded[index++].code - 63
                result = result or ((b and 0x1f) shl shift)
                shift += 5
            } while (b >= 0x20 && index < encoded.length)
            lat += if (result and 1 != 0) (result shr 1).inv() else result shr 1

            result = 0
            shift = 0
            do {
                b = encoded[index++].code - 63
                result = result or ((b and 0x1f) shl shift)
                shift += 5
            } while (b >= 0x20 && index < encoded.length)
            lng += if (result and 1 != 0) (result shr 1).inv() else result shr 1

            points.add(GeoPoint(lat / 1e5, lng / 1e5))
        }
        return points
    }

    /**
     * Splits a route of [pointCount] points into requests of at most
     * [maxIntermediates] stops between each request's start and end.
     * Neighbouring parts share their end/start point.
     */
    fun chunkRanges(pointCount: Int, maxIntermediates: Int): List<IntRange> {
        if (pointCount < 2) return emptyList()
        val ranges = mutableListOf<IntRange>()
        var start = 0
        while (start < pointCount - 1) {
            val end = minOf(start + maxIntermediates + 1, pointCount - 1)
            ranges.add(start..end)
            start = end
        }
        return ranges
    }

    /** Reads durations like "1234s" or "12.5s". */
    fun parseDurationSeconds(text: String?): Long =
        text?.removeSuffix("s")?.toDoubleOrNull()?.toLong() ?: 0L

    /** "45 min" or "2 h 05 min". */
    fun formatDuration(seconds: Long): String {
        val minutes = (seconds + 30) / 60
        return if (minutes < 60) "$minutes min"
        else String.format(Locale.US, "%d h %02d min", minutes / 60, minutes % 60)
    }

    /** OSRM wants points as "lng,lat;lng,lat;...". */
    fun osrmCoordinates(points: List<GeoPoint>): String =
        points.joinToString(";") { String.format(Locale.US, "%.6f,%.6f", it.lng, it.lat) }

    /**
     * Road distances can differ by direction (one-way streets). The route
     * optimizer needs the same distance both ways, so this averages them.
     * A missing distance (null) uses the other direction, or [fallback].
     */
    fun symmetrize(raw: List<List<Double?>>, fallback: (Int, Int) -> Double): Array<DoubleArray> {
        val n = raw.size
        return Array(n) { i ->
            DoubleArray(n) { j ->
                val there = raw[i].getOrNull(j)
                val back = raw.getOrNull(j)?.getOrNull(i)
                when {
                    i == j -> 0.0
                    there != null && back != null -> (there + back) / 2
                    there != null -> there
                    back != null -> back
                    else -> fallback(i, j)
                }
            }
        }
    }

    /** Identifies a route so its road result can be reused (about 10 m precision). */
    fun routeKey(points: List<GeoPoint>): String =
        points.joinToString("|") { String.format(Locale.US, "%.4f,%.4f", it.lat, it.lng) }
}
