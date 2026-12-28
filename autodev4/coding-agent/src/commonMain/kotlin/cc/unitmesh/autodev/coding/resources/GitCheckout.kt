package cc.unitmesh.autodev.coding.resources

internal fun gitCheckoutMatches(requestedRef: String?, read: (String) -> String?): Boolean =
    gitCheckoutMatches(requestedRef, read) { null }

/**
 * Match a checkout against a pin using only local Git metadata.
 * The host bounds [read] to the Git directory and returns null for a missing file.
 * [readObject] returns verified loose object bytes as a Latin-1 string (one char per byte).
 */
internal fun gitCheckoutMatches(
    requestedRef: String?,
    read: (String) -> String?,
    readObject: (String) -> String?,
): Boolean {
    val ref = requestedRef?.takeIf { it.isNotEmpty() } ?: return true
    if (!safeGitName(ref)) return false
    val head = gitFile(read, "HEAD") ?: return false
    val headSha = if (head.startsWith("ref:")) {
        val target = head.substring(4).trim()
        if (!target.startsWith("refs/")) return false
        val resolved = resolveGitRef(read, target) ?: return false
        if (!gitCommitHash(ref) && gitRefEquals(target, ref)) return true
        // A symbolic HEAD may name a loose annotated tag rather than its target commit.
        if (target.startsWith("refs/tags/")) peelTag(resolved, readObject) ?: resolved else resolved
    } else gitSha(head) ?: return false
    if (gitCommitHash(ref)) return headSha.startsWith(ref, ignoreCase = true)
    val name = if (ref.startsWith("refs/")) ref else "refs/tags/$ref"
    val target = resolveGitRef(read, name)
        ?: return !ref.startsWith("refs/") && headSha.equals(resolveGitRef(read, "refs/heads/$ref"), ignoreCase = true)
    if (headSha.equals(target, ignoreCase = true)) return true
    // Only a mismatched tag might need object IO. Packed peeled refs and
    // lightweight tags already name the commit directly.
    return name.startsWith("refs/tags/") && headSha.equals(peelTag(target, readObject), ignoreCase = true)
}

private fun peelTag(tag: String, readObject: (String) -> String?): String? {
    var id = tag.lowercase()
    repeat(8) {
        val raw = readObject(id) ?: return null
        if (raw.length > 65536) return null
        val headerEnd = raw.indexOf('\u0000')
        if (headerEnd < 0 || raw.substring(0, headerEnd) != "tag ${raw.length - headerEnd - 1}") return null
        val headers = raw.substring(headerEnd + 1).lineSequence().iterator()
        val target = headers.next()
        if (!target.startsWith("object ")) return null
        val next = gitSha(target.removePrefix("object ")) ?: return null
        if (next.length != id.length || !headers.hasNext()) return null
        val type = headers.next()
        if (!headers.hasNext() || !headers.next().startsWith("tag ")) return null
        when (type) {
            "type commit" -> return next
            "type tag" -> id = next.lowercase()
            else -> return null
        }
    }
    return null
}

private fun resolveGitRef(read: (String) -> String?, name: String, depth: Int = 0): String? {
    if (depth > 5 || !name.startsWith("refs/") || !safeGitName(name)) return null
    val loose = gitFile(read, name)
    if (loose != null) {
        if (loose.startsWith("ref:")) return resolveGitRef(read, loose.substring(4).trim(), depth + 1)
        return gitSha(loose)
    }
    return packedGitRef(read, name)
}

private fun packedGitRef(read: (String) -> String?, name: String): String? {
    val text = gitFile(read, "packed-refs") ?: return null
    val lines = text.lineSequence().iterator()
    while (lines.hasNext()) {
        val line = lines.next().trim()
        if (line.startsWith('#') || line.substringAfter(' ', "") != name) continue
        val objectId = gitSha(line.substringBefore(' ')) ?: return null
        // The line immediately after an annotated tag can hold its peeled commit.
        if (!lines.hasNext()) return objectId
        val next = lines.next().trim()
        return if (next.startsWith('^')) gitSha(next.drop(1)) else objectId
    }
    return null
}

private fun gitFile(read: (String) -> String?, relative: String): String? =
    read(relative)?.trim()?.takeIf { it.isNotEmpty() }

private fun gitRefEquals(headRef: String, requested: String): Boolean =
    headRef == requested || headRef == "refs/heads/$requested" ||
        headRef == "refs/tags/$requested" || headRef == "refs/remotes/origin/$requested"

private fun safeGitName(value: String): Boolean {
    if (value.isEmpty() || value.startsWith("/") || '\\' in value || '\u0000' in value) return false
    return value.split('/').none { it.isEmpty() || it == "." || it == ".." }
}

private fun gitCommitHash(value: String): Boolean =
    value.length in 7..64 && value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

private fun gitSha(value: String): String? =
    value.takeIf { (it.length == 40 || it.length == 64) && gitCommitHash(it) }
