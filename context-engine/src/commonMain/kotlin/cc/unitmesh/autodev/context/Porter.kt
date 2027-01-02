package cc.unitmesh.autodev.context

/** Porter stemmer used by the SQLite FTS5 porter tokenizer. Non-ASCII tokens stay unchanged. */
internal fun porter(term: String): String {
    if (term.length <= 2 || term.any { it.code > 127 || !it.isLetter() }) return term
    var word = term
    word = step1a(word)
    word = step1b(word)
    word = step1c(word)
    word = step2(word)
    word = step3(word)
    word = step4(word)
    word = step5(word)
    return word
}

private fun consonant(word: String, i: Int): Boolean {
    return when (word[i]) {
        'a', 'e', 'i', 'o', 'u' -> false
        'y' -> i == 0 || !consonant(word, i - 1)
        else -> true
    }
}

private fun measure(word: String): Int {
    var n = 0
    var i = 0
    val end = word.length
    while (i < end && consonant(word, i)) i++
    while (i < end) {
        while (i < end && !consonant(word, i)) i++
        if (i >= end) break
        n++
        while (i < end && consonant(word, i)) i++
    }
    return n
}

private fun vowelInStem(word: String): Boolean = word.indices.any { !consonant(word, it) }

private fun doubleConsonant(word: String): Boolean {
    val n = word.length
    return n >= 2 && word[n - 1] == word[n - 2] && consonant(word, n - 1)
}

private fun cvc(word: String): Boolean {
    val n = word.length
    if (n < 3 || !consonant(word, n - 1) || consonant(word, n - 2) || !consonant(word, n - 3)) return false
    return word[n - 1] !in "wxy"
}

private fun replaceSuffix(word: String, suffix: String, replacement: String, minMeasure: Int = 0): String? {
    if (!word.endsWith(suffix)) return null
    val stem = word.dropLast(suffix.length)
    if (measure(stem) <= minMeasure) return word
    return stem + replacement
}

private fun step1a(word: String): String = when {
    word.endsWith("sses") -> word.dropLast(2)
    word.endsWith("ies") -> word.dropLast(2)
    word.endsWith("ss") -> word
    word.endsWith("s") -> word.dropLast(1)
    else -> word
}

private fun step1b(word: String): String {
    if (word.endsWith("eed")) {
        val stem = word.dropLast(3)
        return if (measure(stem) > 0) stem + "ee" else word
    }
    val stripped = when {
        word.endsWith("ed") && vowelInStem(word.dropLast(2)) -> word.dropLast(2)
        word.endsWith("ing") && vowelInStem(word.dropLast(3)) -> word.dropLast(3)
        else -> return word
    }
    return when {
        stripped.endsWith("at") || stripped.endsWith("bl") || stripped.endsWith("iz") -> stripped + "e"
        doubleConsonant(stripped) && stripped.last() !in "lsz" -> stripped.dropLast(1)
        measure(stripped) == 1 && cvc(stripped) -> stripped + "e"
        else -> stripped
    }
}

private fun step1c(word: String): String =
    if (word.endsWith("y") && vowelInStem(word.dropLast(1))) word.dropLast(1) + "i" else word

private fun step2(word: String): String {
    val rules = listOf(
        "ational" to "ate", "tional" to "tion", "enci" to "ence", "anci" to "ance",
        "izer" to "ize", "abli" to "able", "alli" to "al", "entli" to "ent",
        "eli" to "e", "ousli" to "ous", "ization" to "ize", "ation" to "ate",
        "ator" to "ate", "alism" to "al", "iveness" to "ive", "fulness" to "ful",
        "ousness" to "ous", "aliti" to "al", "iviti" to "ive", "biliti" to "ble",
    )
    for ((suffix, replacement) in rules) {
        replaceSuffix(word, suffix, replacement)?.let { return it }
    }
    return word
}

private fun step3(word: String): String {
    val rules = listOf(
        "icate" to "ic", "ative" to "", "alize" to "al", "iciti" to "ic",
        "ical" to "ic", "ful" to "", "ness" to "",
    )
    for ((suffix, replacement) in rules) {
        replaceSuffix(word, suffix, replacement)?.let { return it }
    }
    return word
}

private fun step4(word: String): String {
    val suffixes = listOf(
        "al", "ance", "ence", "er", "ic", "able", "ible", "ant", "ement", "ment", "ent",
        "ion", "ou", "ism", "ate", "iti", "ous", "ive", "ize",
    )
    for (suffix in suffixes) {
        if (!word.endsWith(suffix)) continue
        val stem = word.dropLast(suffix.length)
        if (measure(stem) <= 1) return word
        if (suffix == "ion" && (stem.endsWith("s") || stem.endsWith("t"))) return stem
        if (suffix == "ion") return word
        return stem
    }
    return word
}

private fun step5(word: String): String {
    var stem = word
    if (stem.endsWith("e")) {
        val next = stem.dropLast(1)
        val m = measure(next)
        if (m > 1 || (m == 1 && !cvc(next))) stem = next
    }
    if (measure(stem) > 1 && doubleConsonant(stem) && stem.endsWith("l")) stem = stem.dropLast(1)
    return stem
}
