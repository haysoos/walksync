package com.hiddenoutlier.walksync.core

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Stable Health Connect client record IDs: retrying a save updates the same records instead of adding copies. */
object RecordIds {
    fun steps(walkId: String) = "walksync-$walkId-steps"
    fun distance(walkId: String) = "walksync-$walkId-distance"
    fun session(walkId: String) = "walksync-$walkId-session"
    fun all(walkId: String) = listOf(steps(walkId), distance(walkId), session(walkId))
}

enum class Units { KM, MILES }

object Fmt {
    fun distance(m: Int, u: Units): String = when (u) {
        Units.KM -> String.format(Locale.US, "%.2f km", m / 1000.0)
        Units.MILES -> String.format(Locale.US, "%.2f mi", m / 1609.344)
    }

    fun speed(kmh: Double, u: Units): String = when (u) {
        Units.KM -> String.format(Locale.US, "%.1f km/h", kmh)
        Units.MILES -> String.format(Locale.US, "%.1f mph", kmh / 1.609344)
    }

    fun duration(s: Int): String {
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, sec) else String.format(Locale.US, "%d:%02d", m, sec)
    }
}

data class CsvRow(
    val id: String, val startMs: Long, val endMs: Long, val steps: Int, val distanceM: Int,
    val treadmillSeconds: Int, val status: String,
)

object Csv {
    private val ISO = DateTimeFormatter.ISO_OFFSET_DATE_TIME

    fun export(rows: List<CsvRow>, zone: ZoneId = ZoneId.systemDefault()): String = buildString {
        append("id,start,end,steps,distance_m,treadmill_seconds,health_connect_status\n")
        for (r in rows) {
            append(r.id).append(',')
            append(ISO.format(Instant.ofEpochMilli(r.startMs).atZone(zone))).append(',')
            append(ISO.format(Instant.ofEpochMilli(r.endMs).atZone(zone))).append(',')
            append(r.steps).append(',').append(r.distanceM).append(',').append(r.treadmillSeconds).append(',')
            append(r.status).append('\n')
        }
    }
}
