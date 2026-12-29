package cc.unitmesh.autodev.schema

// Formats without a registered assertion remain annotations.
internal fun matchesFormat(name: String, value: String): Boolean = when (name) {
    "email", "idn-email", "hostname", "idn-hostname", "ipv4", "ipv6" -> matchesAddressFormat(name, value)
    "uri", "uri-reference", "iri", "iri-reference", "uri-template", "url" -> matchesUriFormat(name, value)
    "date", "date-time", "time", "duration", "uuid", "json-pointer", "json-pointer-uri-fragment",
    "relative-json-pointer", "regex" -> matchesStandardFormat(name, value)
    else -> true
}
