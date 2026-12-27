package cc.unitmesh.autodev.coding.paths

data class PathCandidate(val spelling: String, val absolutePath: String)

class FileUrlNames(val names: List<String>, val withNames: (List<String>) -> String)

private val unicodeSpaces = Regex("[\u00A0\u2000-\u200A\u202F\u205F\u3000]")
private val screenshotTime = Regex(" (AM|PM)\\.", RegexOption.IGNORE_CASE)

private fun variants(path: String, decompose: (String) -> String): List<String> {
    val decomposed = decompose(path)
    return listOf(
        path,
        path.replace(screenshotTime) { "\u202F${it.groupValues[1]}." },
        decomposed,
        path.replace('\'', '\u2019'),
        decomposed.replace('\'', '\u2019'),
    )
}

private fun forms(path: String, decompose: (String) -> String): List<String> =
    variants(path, decompose) + variants(path.replace(unicodeSpaces, " "), decompose)

fun readCandidates(
    path: String,
    resolve: (String) -> String,
    decompose: (String) -> String,
    parseUrl: (String) -> FileUrlNames?,
): List<PathCandidate> {
    val spellings = if (path.startsWith("file://")) {
        listOf(path) + urlForms(parseUrl(path), decompose)
    } else {
        forms(path, decompose)
    }
    return spellings.distinct().map { PathCandidate(it, resolve(it)) }.distinctBy { it.absolutePath }
}

private fun urlForms(url: FileUrlNames?, decompose: (String) -> String): List<String> {
    if (url == null || url.names.isEmpty()) return emptyList()
    val names = url.names.map { forms(it, decompose) }
    return (1 until names.first().size).mapNotNull { index ->
        if (names.all { it[index] == it[0] }) null else url.withNames(names.map { it[index] })
    }
}
