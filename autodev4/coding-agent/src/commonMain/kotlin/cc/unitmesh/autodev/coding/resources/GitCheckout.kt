package cc.unitmesh.autodev.coding.resources

/**
 * Match a checkout against a pin using only local Git metadata.
 * The host bounds [read] to the Git directory and returns null for a missing file.
 */
internal fun gitCheckoutMatches(requestedRef: String?, read: (String) -> String?): Boolean {
    val ref = requestedRef?.takeIf { it.isNotEmpty() } ?: return true
    if (!safeGitName(ref)) return false
    val head = gitFile(read, "HEAD") ?: return false
    if (head.startsWith("ref:")) {
        val target = head.substring(4).trim()
        if (!target.startsWith("refs/")) return false
        val headSha = resolveGitRef(read, target) ?: return false
        if (!gitCommitHash(ref) && gitRefEquals(target, ref)) return true
        return gitCommitMatches(read, headSha, ref)
    }
    val headSha = gitSha(head) ?: return false
    return gitCommitMatches(read, headSha, ref)
}

private fun gitCommitMatches(read: (String) -> String?, headSha: String, ref: String): Boolean {
    if (gitCommitHash(ref)) return headSha.startsWith(ref, ignoreCase = true)
    val target = if (ref.startsWith("refs/")) resolveGitRef(read, ref)
    else resolveGitRef(read, "refs/tags/$ref") ?: resolveGitRef(read, "refs/heads/$ref")
    return headSha.equals(target ?: return false, ignoreCase = true)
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
