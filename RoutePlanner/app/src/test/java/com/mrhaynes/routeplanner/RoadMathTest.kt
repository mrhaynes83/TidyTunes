package com.mrhaynes.routeplanner

import org.junit.Assert.assertEquals
import org.junit.Test

class RoadMathTest {

    @Test
    fun decodesGoogleExamplePolyline() {
        // Example from Google's encoded polyline documentation.
        val points = RoadMath.decodePolyline("_p~iF~ps|U_ulLnnqC_mqNvxq`@")
        assertEquals(3, points.size)
        assertEquals(38.5, points[0].lat, 1e-9)
        assertEquals(-120.2, points[0].lng, 1e-9)
        assertEquals(40.7, points[1].lat, 1e-9)
        assertEquals(-120.95, points[1].lng, 1e-9)
        assertEquals(43.252, points[2].lat, 1e-9)
        assertEquals(-126.453, points[2].lng, 1e-9)
    }

    @Test
    fun splitsLongRoutesIntoRequests() {
        assertEquals(emptyList<IntRange>(), RoadMath.chunkRanges(1, 25))
        assertEquals(listOf(0..1), RoadMath.chunkRanges(2, 25))
        assertEquals(listOf(0..26), RoadMath.chunkRanges(27, 25))
        // 30 points: 0..26 has 25 stops in between, then 26..29.
        assertEquals(listOf(0..26, 26..29), RoadMath.chunkRanges(30, 25))
    }

    @Test
    fun readsAndFormatsDurations() {
        assertEquals(1234L, RoadMath.parseDurationSeconds("1234s"))
        assertEquals(12L, RoadMath.parseDurationSeconds("12.5s"))
        assertEquals(0L, RoadMath.parseDurationSeconds(null))
        assertEquals("21 min", RoadMath.formatDuration(1234))
        assertEquals("2 h 05 min", RoadMath.formatDuration(7500))
    }

    @Test
    fun buildsOsrmCoordinatesLongitudeFirst() {
        val points = listOf(GeoPoint(41.7107, -72.2154), GeoPoint(41.712812, -72.196734))
        assertEquals("-72.215400,41.710700;-72.196734,41.712812", RoadMath.osrmCoordinates(points))
    }

    @Test
    fun averagesRoadDistancesBothWays() {
        val raw = listOf(
            listOf(0.0, 100.0, null),
            listOf(120.0, 0.0, null),
            listOf(300.0, null, 0.0),
        )
        val m = RoadMath.symmetrize(raw) { _, _ -> 999.0 }
        assertEquals(110.0, m[0][1], 1e-9)
        assertEquals(110.0, m[1][0], 1e-9)
        assertEquals(300.0, m[0][2], 1e-9) // only one direction known
        assertEquals(300.0, m[2][0], 1e-9)
        assertEquals(999.0, m[1][2], 1e-9) // neither direction known
        assertEquals(0.0, m[2][2], 1e-9)
    }

    @Test
    fun routeKeyIgnoresTinyMovements() {
        val a = listOf(GeoPoint(41.712341, -72.215511), GeoPoint(41.6, -72.1))
        val b = listOf(GeoPoint(41.712349, -72.215519), GeoPoint(41.6, -72.1))
        assertEquals(RoadMath.routeKey(a), RoadMath.routeKey(b))
    }
}
