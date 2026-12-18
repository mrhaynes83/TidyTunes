package com.mrhaynes.routeplanner

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Road distances, drive times and road-following lines from OSRM, a free
 * OpenStreetMap routing service. No account, key or card.
 *
 * The public servers ask for light use, so calls are spaced at least a
 * second apart and capped per day; a second public server is tried if the
 * first one fails.
 */
class RoadRouting(private val context: Context) {

    data class Result(
        val meters: Double,
        val seconds: Long,
        val path: List<GeoPoint>,
    )

    enum class Problem { DAILY_LIMIT, NETWORK, NO_ROUTE }

    sealed class Outcome {
        data class Ok(val result: Result) : Outcome()
        data class Failed(val problem: Problem, val detail: String? = null) : Outcome()
    }

    private val prefs = context.getSharedPreferences("road_routing", Context.MODE_PRIVATE)
    private val pacing = Mutex()
    private var lastCallAt = 0L

    /** Drives through [points] in the given order. */
    suspend fun route(points: List<GeoPoint>): Outcome {
        if (points.size < 2) return Outcome.Ok(Result(0.0, 0, points))
        var meters = 0.0
        var seconds = 0L
        val path = mutableListOf<GeoPoint>()
        // Long routes go in parts so the web address stays a sensible length.
        for (range in RoadMath.chunkRanges(points.size, MAX_ROUTE_POINTS - 2)) {
            val part = points.subList(range.first, range.last + 1)
            val query = "route/v1/driving/${RoadMath.osrmCoordinates(part)}?overview=full&geometries=polyline&steps=false"
            val json = when (val call = call(query)) {
                is Call.Ok -> call.json
                is Call.Failed -> return call.outcome
            }
            val route = json.optJSONArray("routes")?.optJSONObject(0)
                ?: return Outcome.Failed(Problem.NO_ROUTE)
            meters += route.optDouble("distance", 0.0)
            seconds += route.optDouble("duration", 0.0).toLong()
            val line = decode(route, part)
            path += if (path.isEmpty()) line else line.drop(1)
        }
        return Outcome.Ok(Result(meters, seconds, path))
    }

    sealed class MatrixOutcome {
        class Ok(val meters: Array<DoubleArray>) : MatrixOutcome()
        class Failed(val problem: Problem) : MatrixOutcome()
    }

    /**
     * Road distance in meters between every pair of [points], in one request
     * (the same both ways, for the route optimizer).
     */
    suspend fun distanceMatrix(points: List<GeoPoint>): MatrixOutcome {
        if (points.size > MAX_TABLE_POINTS) return MatrixOutcome.Failed(Problem.NO_ROUTE)
        val query = "table/v1/driving/${RoadMath.osrmCoordinates(points)}?annotations=distance"
        val json = when (val call = call(query)) {
            is Call.Ok -> call.json
            is Call.Failed -> return MatrixOutcome.Failed(call.outcome.problem)
        }
        val rows = json.optJSONArray("distances")
        if (rows == null || rows.length() != points.size) return MatrixOutcome.Failed(Problem.NO_ROUTE)
        val raw = List(points.size) { i ->
            val row = rows.optJSONArray(i)
            List(points.size) { j ->
                if (row == null || row.isNull(j)) null else row.optDouble(j).takeIf { !it.isNaN() }
            }
        }
        // No road between two points (rare): treat them as far apart.
        val meters = RoadMath.symmetrize(raw) { i, j -> RouteOptimizer.distanceMeters(points[i], points[j]) * 3 }
        return MatrixOutcome.Ok(meters)
    }

    private fun decode(route: JSONObject, fallback: List<GeoPoint>): List<GeoPoint> {
        val encoded = route.optString("geometry")
        return if (encoded.isNullOrEmpty()) fallback else RoadMath.decodePolyline(encoded)
    }

    private sealed class Call {
        class Ok(val json: JSONObject) : Call()
        class Failed(val outcome: Outcome.Failed) : Call()
    }

    /** Tries each server in turn; the first good answer wins. */
    private suspend fun call(query: String): Call {
        if (!reserveCall()) return Call.Failed(Outcome.Failed(Problem.DAILY_LIMIT))
        var last: Outcome.Failed = Outcome.Failed(Problem.NETWORK)
        for (server in SERVERS) {
            when (val result = politely { get("$server/$query") }) {
                is Call.Ok -> return result
                is Call.Failed -> last = result.outcome
            }
        }
        return Call.Failed(last)
    }

    /** Keeps at least [MIN_GAP_MS] between calls, as the free servers ask. */
    private suspend fun <T> politely(block: suspend () -> T): T = pacing.withLock {
        val wait = lastCallAt + MIN_GAP_MS - SystemClock.elapsedRealtime()
        if (wait > 0) delay(wait)
        try {
            block()
        } finally {
            lastCallAt = SystemClock.elapsedRealtime()
        }
    }

    private suspend fun get(url: String): Call = withContext(Dispatchers.IO) {
        val connection = try {
            URL(url).openConnection() as HttpURLConnection
        } catch (e: Exception) {
            return@withContext Call.Failed(Outcome.Failed(Problem.NETWORK, e.message))
        }
        try {
            connection.connectTimeout = 15_000
            connection.readTimeout = 25_000
            connection.setRequestProperty("User-Agent", "TidyRoutes/${BuildConfig.VERSION_NAME} (Android; ${context.packageName})")
            connection.setRequestProperty("Accept", "application/json")
            val code = connection.responseCode
            val text = (if (code in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            val json = runCatching { JSONObject(text) }.getOrNull()
                ?: return@withContext Call.Failed(Outcome.Failed(Problem.NETWORK, "HTTP $code"))
            if (code in 200..299 && json.optString("code") == "Ok") {
                Call.Ok(json)
            } else {
                // e.g. NoRoute, NoTrips, TooBig, or the server being busy.
                Call.Failed(Outcome.Failed(Problem.NO_ROUTE, json.optString("message").ifEmpty { "HTTP $code" }))
            }
        } catch (e: IOException) {
            Call.Failed(Outcome.Failed(Problem.NETWORK, e.message))
        } catch (e: Exception) {
            Call.Failed(Outcome.Failed(Problem.NO_ROUTE, e.message))
        } finally {
            connection.disconnect()
        }
    }

    /** Counts calls today; false once the daily limit is reached. */
    @Synchronized
    private fun reserveCall(): Boolean {
        val key = "calls_" + SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
        val used = prefs.getInt(key, 0)
        if (used >= DAILY_LIMIT) return false
        prefs.edit().putInt(key, used + 1).apply()
        return true
    }

    companion object {
        /** Most points (start plus stops) sent for one road-distance table. */
        const val MAX_TABLE_POINTS = 100

        private const val MAX_ROUTE_POINTS = 50
        private const val MIN_GAP_MS = 1100L
        private const val DAILY_LIMIT = 300

        private val SERVERS = listOf(
            "https://router.project-osrm.org",
            "https://routing.openstreetmap.de/routed-car",
        )
    }
}
