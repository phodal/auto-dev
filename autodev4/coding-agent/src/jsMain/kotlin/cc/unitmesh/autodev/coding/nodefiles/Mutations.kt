package cc.unitmesh.autodev.coding.nodefiles

import cc.unitmesh.autodev.coding.tools.*
import kotlin.js.json

internal suspend fun Workspace.readOriginal(
    file: Candidate, signal: dynamic, mutation: Boolean = true
): String {
    checkAbort(signal)
    val target = checked(file, mutation = mutation)
    regular(target)
    val bytes = awaitNode(if (ops == null) fs.promises.readFile(target) else ops.readFile(target))
    checkAbort(signal)
    val text: String = node.host.decoder(true).decode(bytes)
    require('\u0000' !in text) { "Cannot edit binary file: " + file.shown }
    return text
}

private suspend fun Workspace.recheck(file: Candidate, expected: String?, signal: dynamic): String {
    checkAbort(signal)
    if (expected != null) {
        check(readOriginal(file, signal) == expected) { "File changed while editing: " + file.shown }
    }
    return checked(file, mutation = true)
}

private fun Workspace.regular(target: String): dynamic {
    val info = fs.lstatSync(target, json("throwIfNoEntry" to false))
    require(info == null || (info.isFile() == true && info.nlink == 1)) {
        "Expected a regular file with a single link: $target"
    }
    return info
}

// Keep the destination intact on preparation, verification or I/O failure.
// Use the open descriptor for I/O, and verify its directory entry before rename.
private suspend fun Workspace.replaceLocal(file: Candidate, content: String, expected: String?, signal: dynamic) {
    val target = checked(file, mutation = true)
    val before = regular(target)
    if (before != null) fs.accessSync(target, fs.constants.W_OK)
    val dir: String = path.dirname(target)
    val temp: String = path.join(dir, ".autodev-" + node.host.randomUUID())
    // Start private for replacements, then restore the original permission bits.
    val fd = fs.openSync(temp, "wx", if (before == null) undefined else 0x180)
    val staged = fs.fstatSync(fd)
    fun stillStaged(): Boolean {
        if (node.canonical(dir) != dir) return false
        val info = fs.lstatSync(temp, json("throwIfNoEntry" to false))
        return info != null && info.dev == staged.dev && info.ino == staged.ino && info.nlink == 1
    }
    var committed = false
    try {
        awaitNode(node.host.writeFile(fd, content))
        check(recheck(file, expected, signal) == target)
        val current = regular(target)
        check(before?.dev == current?.dev && before?.ino == current?.ino &&
            before?.ctimeMs == current?.ctimeMs && before?.size == current?.size) {
            "File changed before replacement: " + file.shown
        }
        check(stillStaged()) { "Staged file changed before replacement" }
        if (before != null) fs.fchmodSync(fd, (before.mode as Int) and 0x1ff)
        fs.renameSync(temp, target)
        committed = true
    } finally {
        fs.closeSync(fd)
        if (!committed && stillStaged()) fs.unlinkSync(temp)
    }
}

private suspend fun Workspace.commit(file: Candidate, content: String, expected: String?, signal: dynamic) {
    checkAbort(signal)
    if (expected == null) {
        val dir = path.dirname(checked(file, mutation = true))
        if (ops == null) fs.mkdirSync(dir, json("recursive" to true)) else awaitNode(ops.mkdir(dir))
        checkAbort(signal)
    }
    if (ops == null) {
        replaceLocal(file, content, expected, signal)
    } else {
        val target = recheck(file, expected, signal)
        regular(target)
        awaitNode(ops.writeFile(target, content))
    }
    // Do not release the reservation from an abort listener during a pending write.
    checkAbort(signal)
}

internal suspend fun Workspace.write(files: List<Candidate>, input: dynamic, signal: dynamic): dynamic {
    val file = files.single()
    val content = requireNotNull(input.content as? String) { "Expected string 'content'" }
    commit(file, content, null, signal)
    return fileResult("Successfully wrote to " + file.shown)
}

internal suspend fun Workspace.edit(files: List<Candidate>, input: dynamic, signal: dynamic): dynamic {
    val edits = input.edits
    require(js("Array").isArray(edits) == true && (edits.length as Int) > 0) {
        "Edit tool input is invalid. edits must contain at least one replacement."
    }
    for (i in 0 until (edits.length as Int)) {
        require(edits[i]?.oldText is String && edits[i]?.newText is String) { "Invalid replacement at edits[$i]" }
    }
    val file = lookup(files, signal, edit = true)
    val raw = readOriginal(file, signal)
    val (bom, original) = splitBom(raw)
    val applied = jsApplyEditsToNormalizedContent(normalizeToLF(original), edits, file.shown)
    val base: String = applied.baseContent
    val changed: String = applied.newContent
    val diff = node.host.generateEditDiff(file.shown, base, changed, applied.replacements)
    val content = if (original == base) changed else jsApplyReplacementsToOriginal(original, applied.replacements)
    commit(file, bom + content, raw, signal)
    return fileResult("Successfully replaced " + edits.length + " block(s) in " + file.shown + ".", diff)
}
