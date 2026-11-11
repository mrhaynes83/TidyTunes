package com.mrhaynes.routeplanner

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Road distances, drive times and road-following route lines from the
 * Google Routes API, using the same key as the map.
 *
 * Every call is counted, and calls stop for the month at [MONTHLY_LIMIT],
 * well under Google's free monthly allowance.
 */
class RoadRouting(private val context: Context) {

    data class Result(
        val meters: Double,
        val seconds: Long,
        val path: List<GeoPoint>,
        /** With optimize: the best order of the in-between stops, as indexes into them. */
        val order: List<Int>?,
    )

    enum class Problem { NOT_ENABLED, MONTHLY_LIMIT, NETWORK, OTHER }

    sealed class Outcome {
        data class Ok(val result: Result) : Outcome()
        data class Failed(val problem: Problem, val detail: String? = null) : Outcome()
    }

    private val prefs = context.getSharedPreferences("road_routing", Context.MODE_PRIVATE)
    private val certSha1: String? by lazy { signingCertSha1() }

    val isAvailable: Boolean get() = BuildConfig.HAS_MAPS_KEY

    /**
     * Drives through [points] in order (first = start, last = end). With
     * [optimize], Google picks the best order of the points in between
     * (at most [MAX_INTERMEDIATES] of them).
     */
    suspend fun route(points: List<GeoPoint>, optimize: Boolean): Outcome = withContext(Dispatchers.IO) {
        if (points.size < 2) return@withContext Outcome.Ok(Result(0.0, 0, points, emptyList()))
        val chunks = RoadMath.chunkRanges(points.size, MAX_INTERMEDIATES)
        if (optimize && chunks.size > 1) {
            return@withContext Outcome.Failed(Problem.OTHER, "Too many stops to optimize by road")
        }
        if (!reserveCalls(chunks.size)) return@withContext Outcome.Failed(Problem.MONTHLY_LIMIT)

        var meters = 0.0
        var seconds = 0L
        val path = mutableListOf<GeoPoint>()
        var order: List<Int>? = null
        for (range in chunks) {
            val part = points.subList(range.first, range.last + 1)
            when (val outcome = request(part, optimize)) {
                is Outcome.Failed -> return@withContext outcome
                is Outcome.Ok -> {
                    meters += outcome.result.meters
                    seconds += outcome.result.seconds
                    path += if (path.isEmpty()) outcome.result.path else outcome.result.path.drop(1)
                    order = outcome.result.order
                }
            }
        }
        Outcome.Ok(Result(meters, seconds, path, if (optimize) order else null))
    }

    private fun request(points: List<GeoPoint>, optimize: Boolean): Outcome {
        val body = JSONObject()
            .put("origin", waypoint(points.first()))
            .put("destination", waypoint(points.last()))
            .put("intermediates", JSONArray().apply { points.subList(1, points.size - 1).forEach { put(waypoint(it)) } })
            .put("travelMode", "DRIVE")
            // No live traffic keeps requests on the cheaper tier.
            .put("routingPreference", "TRAFFIC_UNAWARE")
            .put("optimizeWaypointOrder", optimize && points.size > 3)
            .put("units", "IMPERIAL")

        val connection = try {
            URL(ENDPOINT).openConnection() as HttpURLConnection
        } catch (e: Exception) {
            return Outcome.Failed(Problem.NETWORK, e.message)
        }
        return try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 15_000
            connection.readTimeout = 20_000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("X-Goog-Api-Key", BuildConfig.MAPS_API_KEY)
            connection.setRequestProperty("X-Goog-FieldMask", FIELDS)
            // Lets a key restricted to this Android app work for these calls.
            connection.setRequestProperty("X-Android-Package", context.packageName)
            certSha1?.let { connection.setRequestProperty("X-Android-Cert", it) }
            connection.outputStream.use { it.write(body.toString().toByteArray()) }

            val code = connection.responseCode
            val text = (if (code in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) return failure(code, text)
            parse(text, points)
        } catch (e: java.io.IOException) {
            Outcome.Failed(Problem.NETWORK, e.message)
        } catch (e: Exception) {
            Outcome.Failed(Problem.OTHER, e.message)
        } finally {
            connection.disconnect()
        }
    }

    private fun parse(text: String, points: List<GeoPoint>): Outcome {
        val route = JSONObject(text).optJSONArray("routes")?.optJSONObject(0)
            ?: return Outcome.Failed(Problem.OTHER, "No road route found")
        val encoded = route.optJSONObject("polyline")?.optString("encodedPolyline").orEmpty()
        val path = if (encoded.isNotEmpty()) RoadMath.decodePolyline(encoded) else points
        val orderJson = route.optJSONArray("optimizedIntermediateWaypointIndex")
        val order = orderJson?.let { array -> List(array.length()) { array.getInt(it) } }?.filter { it >= 0 }
        return Outcome.Ok(
            Result(
                meters = route.optDouble("distanceMeters", 0.0),
                seconds = RoadMath.parseDurationSeconds(route.optString("duration")),
                path = path,
                order = order?.takeIf { it.size == points.size - 2 },
            ),
        )
    }

    private fun failure(code: Int, text: String): Outcome.Failed {
        val error = runCatching { JSONObject(text).optJSONObject("error") }.getOrNull()
        val message = error?.optString("message").orEmpty()
        val status = error?.optString("status").orEmpty()
        val blocked = code == 403 || status == "PERMISSION_DENIED" ||
            message.contains("not been used", ignoreCase = true) ||
            message.contains("disabled", ignoreCase = true) ||
            message.contains("blocked", ignoreCase = true)
        return Outcome.Failed(if (blocked) Problem.NOT_ENABLED else Problem.OTHER, message.ifEmpty { "HTTP $code" })
    }

    private fun waypoint(p: GeoPoint) = JSONObject().put(
        "location",
        JSONObject().put("latLng", JSONObject().put("latitude", p.lat).put("longitude", p.lng)),
    )

    /** Counts calls this month; false once the monthly safety limit would be passed. */
    @Synchronized
    private fun reserveCalls(count: Int): Boolean {
        val month = SimpleDateFormat("yyyyMM", Locale.US).format(Date())
        val key = "calls_$month"
        val used = prefs.getInt(key, 0)
        if (used + count > MONTHLY_LIMIT) return false
        prefs.edit().putInt(key, used + count).apply()
        return true
    }

    @Suppress("DEPRECATION")
    private fun signingCertSha1(): String? = try {
        val pm = context.packageManager
        val signatures = if (Build.VERSION.SDK_INT >= 28) {
            pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                .signingInfo?.apkContentsSigners
        } else {
            pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES).signatures
        }
        signatures?.firstOrNull()?.toByteArray()?.let { bytes ->
            MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02X".format(it) }
        }
    } catch (e: Exception) {
        null
    }

    companion object {
        const val MAX_INTERMEDIATES = 25

        /** Safety cap on calls per month, far below Google's free allowance. */
        const val MONTHLY_LIMIT = 2000

        private const val ENDPOINT = "https://routes.googleapis.com/directions/v2:computeRoutes"
        private const val FIELDS =
            "routes.distanceMeters,routes.duration,routes.polyline.encodedPolyline,routes.optimizedIntermediateWaypointIndex"
    }
}
