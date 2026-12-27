@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding.tools

import kotlin.js.json
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

@JsExport val jsDefaultMaxBytes = DEFAULT_MAX_BYTES
@JsExport val jsDefaultMaxLines = DEFAULT_MAX_LINES
@JsExport val jsGrepMaxLineLength = GREP_MAX_LINE_LENGTH
@JsExport fun jsFormatSize(bytes: Int) = formatSize(bytes)
@JsExport fun jsSliceHead(text: String, maxUnits: Int) = sliceHead(text, maxUnits)
@JsExport fun jsSliceTail(text: String, maxUnits: Int) = sliceTail(text, maxUnits)

@JsExport
fun jsTruncateLine(line: String, maxChars: Int = GREP_MAX_LINE_LENGTH): dynamic {
    val result = truncateLine(line, maxChars)
    return json("text" to result.text, "wasTruncated" to result.wasTruncated)
}

private fun option(value: dynamic, fallback: Int) = (value as? Double)?.toInt() ?: fallback
private fun TruncationResult.export(options: dynamic): dynamic {
    val result = JSON.parse<dynamic>(toJson().toString())
    // Pi uses Number.MAX_SAFE_INTEGER to disable line limits.
    result.maxLines = options?.maxLines ?: maxLines
    result.maxBytes = options?.maxBytes ?: maxBytes
    return result
}

@JsExport
fun jsTruncateHead(content: String, options: dynamic = undefined): dynamic =
    truncateHead(content, option(options?.maxLines, DEFAULT_MAX_LINES), option(options?.maxBytes, DEFAULT_MAX_BYTES))
        .export(options)

@JsExport
fun jsTruncateTail(content: String, options: dynamic = undefined): dynamic =
    truncateTail(content, option(options?.maxLines, DEFAULT_MAX_LINES), option(options?.maxBytes, DEFAULT_MAX_BYTES))
        .export(options)

@JsExport
fun jsSplitBom(content: String): dynamic {
    val (bom, text) = splitBom(content)
    return json("bom" to bom, "text" to text)
}

@JsExport fun jsStripBom(content: String) = splitBom(content).text
@JsExport fun jsNormalizeToLF(text: String) = normalizeToLF(text)
private fun nfkc(text: String): String = text.asDynamic().normalize("NFKC")
@JsExport fun jsNormalizeForFuzzyMatch(text: String) = normalizeForFuzzyMatch(text, ::nfkc)

@JsExport
fun jsFuzzyFindText(content: String, oldText: String): dynamic {
    val exact = content.indexOf(oldText)
    val base = if (exact >= 0) content else jsNormalizeForFuzzyMatch(content)
    val needle = if (exact >= 0) oldText else jsNormalizeForFuzzyMatch(oldText)
    val index = if (exact >= 0) exact else base.indexOf(needle)
    return json(
        "found" to (index >= 0), "index" to index, "matchLength" to (if (index >= 0) needle.length else 0),
        "usedFuzzyMatch" to (exact < 0 && index >= 0), "contentForReplacement" to (if (index >= 0) base else content)
    )
}

@JsExport
fun jsPrepareEditArguments(input: dynamic): dynamic {
    if (input == null || jsTypeOf(input) != "object" || js("Array").isArray(input) == true) return input
    val args = Json.parseToJsonElement(JSON.stringify(input)).jsonObject
    val prepared = prepareEditArguments(args)
    return if (prepared === args) input else JSON.parse<dynamic>(prepared.toString())
}

@JsExport
fun jsApplyEditsToNormalizedContent(content: String, edits: dynamic, path: String): dynamic {
    val items = List(edits.length as Int) { Edit(edits[it].oldText, edits[it].newText) }
    val result = applyEditsToNormalizedContent(content, items, path, ::nfkc)
    val replacements = result.replacements.map {
        json("matchIndex" to it.matchIndex, "matchLength" to it.matchLength, "newText" to it.newText)
    }.toTypedArray()
    return json("baseContent" to result.baseContent, "newContent" to result.newContent, "replacements" to replacements)
}

private fun spans(items: dynamic) = List(items.length as Int) {
    TextReplacement(items[it].matchIndex, items[it].matchLength, items[it].newText)
}

@JsExport
fun jsApplyReplacementsToOriginal(content: String, replacements: dynamic) =
    applyReplacementsToOriginal(content, spans(replacements))

@JsExport
fun jsGenerateEditDiff(
    path: String, base: String, changed: String, replacements: dynamic, contextLines: Int = 4
): dynamic {
    val result = generateEditDiff(path, base, changed, spans(replacements), contextLines)
    return json("diff" to result.diff, "patch" to result.patch, "firstChangedLine" to (result.firstChangedLine ?: undefined))
}

@JsExport
fun jsGenerateDiffString(base: String, changed: String, contextLines: Int = 4): dynamic {
    val result = generateEditDiff("", base, changed, contextLines = contextLines)
    return json("diff" to result.diff, "firstChangedLine" to (result.firstChangedLine ?: undefined))
}

@JsExport
fun jsGenerateUnifiedPatch(path: String, base: String, changed: String, contextLines: Int = 4) =
    generateEditDiff(path, base, changed, contextLines = contextLines).patch
