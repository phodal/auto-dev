package cc.unitmesh.autodev.schema

import kotlin.time.Instant

private val hostLabel = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")
private val uri = Regex("""[a-zA-Z][a-zA-Z0-9+.-]*:[^\s<>"]*""")
private val uuid = Regex("[0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}")
private val isoDate = Regex("""\d{4}-\d{2}-\d{2}""")
private val isoTime = Regex("""\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:[zZ]|[+-]\d{2}:\d{2})""")
private val localEmail = Regex("""[a-zA-Z0-9!#$%&'*+/=?^_\x60{|}~.-]+""")

private fun hostname(value: String): Boolean =
    value.length <= 253 && value.removeSuffix(".").split('.').all { hostLabel.matches(it) }

private fun dateTime(text: String): Boolean =
    text.length > 11 && text[10].lowercaseChar() == 't' && isoDate.matches(text.take(10)) &&
        isoTime.matches(text.drop(11)) && Instant.parseOrNull(text.uppercase()) != null

// Unknown JSON Schema formats are annotations.
internal fun matchesFormat(name: String, value: String): Boolean = when (name) {
    "email" -> {
        val local = value.substringBefore('@')
        value.length <= 254 && local.length <= 64 && !local.startsWith('.') && !local.endsWith('.') &&
            ".." !in local && localEmail.matches(local) && hostname(value.substringAfter('@', ""))
    }
    "hostname" -> hostname(value)
    "uuid" -> uuid.matches(value)
    "uri", "iri" -> uri.matches(value) && !Regex("%(?![0-9a-fA-F]{2})").containsMatchIn(value)
    "url" -> uri.matches(value) && value.substringAfter("://", "").substringBefore('/').isNotBlank()
    "date-time" -> dateTime(value)
    "date" -> dateTime("${value}T00:00:00Z")
    "time" -> dateTime("2000-01-01T$value")
    "ipv4" -> value.split('.').let { parts ->
        parts.size == 4 && parts.all { segment ->
            segment.length in 1..3 && (segment.length == 1 || segment.first() != '0') &&
                segment.all { it in '0'..'9' } && segment.toInt() <= 255
        }
    }
    "regex" -> runCatching { Regex(value) }.isSuccess
    "json-pointer" -> value.isEmpty() || (value.startsWith('/') && !Regex("~(?![01])").containsMatchIn(value))
    else -> true
}
