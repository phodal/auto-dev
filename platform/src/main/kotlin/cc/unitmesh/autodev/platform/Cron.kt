package cc.unitmesh.autodev.platform

import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

/** Compute the next fire time for a five-field cron expression in the given timezone. */
internal fun nextCron(cron: String, timezone: String, now: Long = System.currentTimeMillis()): Long {
    val fields = cron.trim().split(Regex("\\s+"))
    require(fields.size == 5) { "Cron must have five fields" }
    require(timezone.isNotBlank()) { "timezone is required" }
    val zone = ZoneId.of(timezone)
    var cursor = Instant.ofEpochMilli(now).atZone(zone).withSecond(0).withNano(0).plusMinutes(1)
    repeat(366 * 24 * 60) {
        if (matches(fields, cursor)) return cursor.toInstant().toEpochMilli()
        cursor = cursor.plusMinutes(1)
    }
    error("Cron has no occurrence in the next year")
}

private fun matches(fields: List<String>, time: ZonedDateTime): Boolean {
    val minute = fieldMatches(fields[0], time.minute, 0, 59)
    val hour = fieldMatches(fields[1], time.hour, 0, 23)
    val month = fieldMatches(fields[3], time.monthValue, 1, 12)
    val dayOfMonth = fieldMatches(fields[2], time.dayOfMonth, 1, 31)
    val dowValue = time.dayOfWeek.value % 7
    val dayOfWeek = fieldMatches(fields[4], dowValue, 0, 7) || (dowValue == 0 && fieldMatches(fields[4], 7, 0, 7))
    val day = if (fields[2] != "*" && fields[4] != "*") dayOfMonth || dayOfWeek else dayOfMonth && dayOfWeek
    return minute && hour && month && day
}

private fun fieldMatches(expr: String, value: Int, min: Int, max: Int): Boolean =
    expr.split(",").any { part ->
        val pieces = part.split("/")
        val range = pieces[0]
        val step = pieces.getOrNull(1)?.toInt() ?: 1
        require(step > 0) { "Cron step must be positive" }
        val (start, end) = when {
            range == "*" -> min to max
            range.contains("-") -> range.split("-").let { it[0].toInt() to it[1].toInt() }
            else -> range.toInt().let { it to it }
        }
        value in start..end && (value - start) % step == 0
    }
