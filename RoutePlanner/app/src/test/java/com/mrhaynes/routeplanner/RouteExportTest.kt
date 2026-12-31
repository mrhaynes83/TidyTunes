package com.mrhaynes.routeplanner

import org.junit.Assert.assertEquals
import org.junit.Test

class RouteExportTest {

    private val home = RouteExport.Place("Home", "10 Elm St, Willimantic, CT 06226", GeoPoint(41.71, -72.21))
    private val rows = listOf(
        RouteExport.Row(1, "651 Windham Rd, Willimantic, CT 06226", GeoPoint(41.7, -72.2), done = true, name = "Dollar General"),
        RouteExport.Row(2, "117 Main St, Willimantic, CT 06226", GeoPoint(41.712345, -72.2155), done = false),
    )

    @Test
    fun buildsShareableText() {
        val text = RouteExport.text(
            heading = listOf("TidyRoutes route", "2 stops · about 3.1 mi"),
            rows = rows,
            start = home,
            end = home,
            links = listOf(RouteExport.Link("Open in Google Maps:", "https://example.test/route")),
        )
        assertEquals(
            """
            TidyRoutes route
            2 stops · about 3.1 mi

            Home: 10 Elm St, Willimantic, CT 06226
            1. Dollar General – 651 Windham Rd, Willimantic, CT 06226 (done)
            2. 117 Main St, Willimantic, CT 06226
            Home: 10 Elm St, Willimantic, CT 06226

            Open in Google Maps:
            https://example.test/route

            """.trimIndent(),
            text,
        )
    }

    @Test
    fun buildsCsvWithQuotedAddresses() {
        val csv = RouteExport.csv(rows, start = home, end = null)
        val lines = csv.trimEnd().lines()
        assertEquals("Stop,Name,Address,Latitude,Longitude,Status,Google Maps", lines[0])
        assertEquals(
            "Home,,\"10 Elm St, Willimantic, CT 06226\",41.710000,-72.210000,," +
                "\"https://www.google.com/maps/search/?api=1&query=41.710000,-72.210000\"",
            lines[1],
        )
        assertEquals(
            "2,,\"117 Main St, Willimantic, CT 06226\",41.712345,-72.215500,To do," +
                "\"https://www.google.com/maps/search/?api=1&query=41.712345,-72.215500\"",
            lines[3],
        )
        assertEquals(4, lines.size)
    }

    @Test
    fun escapesQuotesAndFormulas() {
        val tricky = listOf(
            RouteExport.Row(1, "Bob's \"Shop\", Rear", GeoPoint(0.0, 0.0), false),
            RouteExport.Row(2, "=HYPERLINK(\"x\")", GeoPoint(0.0, 0.0), false),
        )
        val lines = RouteExport.csv(tricky, null, null).trimEnd().lines()
        assertEquals("\"Bob's \"\"Shop\"\", Rear\"", lines[1].split(",0.000000")[0].substringAfter("1,,"))
        assertEquals("\"'=HYPERLINK(\"\"x\"\")\"", lines[2].split(",0.000000")[0].substringAfter("2,,"))
    }
}
