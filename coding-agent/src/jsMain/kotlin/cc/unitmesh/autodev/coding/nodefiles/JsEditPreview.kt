@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding.nodefiles

import cc.unitmesh.autodev.coding.tools.Edit
import cc.unitmesh.autodev.coding.tools.applyEditsToNormalizedContent
import cc.unitmesh.autodev.coding.tools.generateEditDiff
import cc.unitmesh.autodev.coding.tools.normalizeToLF
import cc.unitmesh.autodev.coding.tools.splitBom
import kotlin.js.Promise
import kotlin.js.json

private fun nfkc(text: String): String = text.asDynamic().normalize("NFKC")

private fun failureText(failure: dynamic): String = when {
    failure is Throwable -> failure.message ?: failure.toString()
    failure?.message is String -> failure.message as String
    else -> js("String")(failure) as String
}

private fun previewEdits(edits: dynamic): List<Edit> {
    require(js("Array").isArray(edits) == true && (edits.length as Int) > 0) {
        "Edit tool input is invalid. edits must contain at least one replacement."
    }
    return List(edits.length as Int) { i ->
        require(edits[i]?.oldText is String && edits[i]?.newText is String) { "Invalid replacement at edits[$i]" }
        Edit(edits[i].oldText as String, edits[i].newText as String)
    }
}

private suspend fun computePreview(host: dynamic, path: dynamic, edits: dynamic, cwd: dynamic): dynamic {
    val filePath = requireNotNull(path as? String) { "Expected string 'path'" }
    val root = requireNotNull(cwd as? String) { "Expected string 'cwd'" }
    val items = previewEdits(edits)
    val workspace = Workspace(NodeFiles(host), root, ops = null, remoteRead = false)
    // Same lookup as edit, but read-only: R_OK is enough and W_OK is not required.
    val file = workspace.lookup(
        workspace.candidates(filePath, context = undefined, write = false),
        signal = undefined,
        edit = true,
        write = false,
    )
    val original = splitBom(workspace.readOriginal(file, signal = undefined, mutation = false)).text
    val applied = applyEditsToNormalizedContent(normalizeToLF(original), items, file.shown, ::nfkc)
    val diff = generateEditDiff(file.shown, applied.baseContent, applied.newContent, applied.replacements)
    return json("diff" to diff.diff, "firstChangedLine" to (diff.firstChangedLine ?: undefined))
}

internal fun previewComputeEditsDiff(host: dynamic, path: dynamic, edits: dynamic, cwd: dynamic): Promise<dynamic> =
    request {
        try {
            computePreview(host, path, edits, cwd)
        } catch (failure: dynamic) {
            json("error" to failureText(failure))
        }
    }

@JsExport
fun jsComputeEditsDiff(host: dynamic, path: dynamic, edits: dynamic, cwd: dynamic): Promise<dynamic> =
    previewComputeEditsDiff(host, path, edits, cwd)
