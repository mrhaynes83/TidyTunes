package com.mrhaynes.routeplanner

import java.util.Locale

/** Turns the route into text to share or a CSV file for spreadsheets. */
object RouteExport {

    data class Row(val number: Int, val label: String, val point: GeoPoint, val done: Boolean, val name: String = "")

    /** A start or end point that isn't a numbered stop, such as home. */
    data class Place(val name: String, val label: String, val point: GeoPoint)

    /** A Google Maps directions link for part of the route. */
    data class Link(val title: String, val url: String)

    /**
     * Plain-text version, for texting or emailing:
     * heading lines, start, numbered stops, end, then Google Maps links.
     */
    fun text(
        heading: List<String>,
        rows: List<Row>,
        start: Place?,
        end: Place?,
        links: List<Link>,
        doneTag: String = "(done)",
    ): String = buildString {
        heading.forEach { appendLine(it) }
        if (heading.isNotEmpty()) appendLine()
        start?.let { appendLine("${it.name}: ${it.label}") }
        rows.forEach { row ->
            append(row.number).append(". ")
            if (row.name.isNotBlank()) append(row.name).append(" – ")
            append(row.label)
            if (row.done) append(' ').append(doneTag)
            appendLine()
        }
        end?.let { appendLine("${it.name}: ${it.label}") }
        if (links.isNotEmpty()) {
            appendLine()
            links.forEach { appendLine(it.title).appendLine(it.url) }
        }
    }.trimEnd() + "\n"

    /** Spreadsheet version: one row per stop, plus start and end rows when set. */
    fun csv(
        rows: List<Row>,
        start: Place?,
        end: Place?,
        header: List<String> = listOf("Stop", "Name", "Address", "Latitude", "Longitude", "Status", "Google Maps"),
        doneLabel: String = "Done",
        todoLabel: String = "To do",
    ): String = buildString {
        appendLine(header.joinToString(",") { cell(it) })
        start?.let { appendLine(placeLine(it)) }
        rows.forEach { row ->
            appendLine(
                listOf(
                    row.number.toString(),
                    row.name,
                    row.label,
                    coordinate(row.point.lat),
                    coordinate(row.point.lng),
                    if (row.done) doneLabel else todoLabel,
                    mapLink(row.point),
                ).joinToString(",") { cell(it) },
            )
        }
        end?.let { appendLine(placeLine(it)) }
    }

    fun mapLink(point: GeoPoint): String =
        "https://www.google.com/maps/search/?api=1&query=${coordinate(point.lat)},${coordinate(point.lng)}"

    private fun placeLine(place: Place) = listOf(
        place.name,
        "",
        place.label,
        coordinate(place.point.lat),
        coordinate(place.point.lng),
        "",
        mapLink(place.point),
    ).joinToString(",") { cell(it) }

    private fun coordinate(value: Double) = String.format(Locale.US, "%.6f", value)

    /** Quotes a CSV cell when needed, and stops spreadsheets reading text as a formula. */
    private fun cell(value: String): String {
        val safe = if (value.isNotEmpty() && value[0] in "=+@" ) "'$value" else value
        return if (safe.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
            "\"" + safe.replace("\"", "\"\"") + "\""
        } else {
            safe
        }
    }
}
