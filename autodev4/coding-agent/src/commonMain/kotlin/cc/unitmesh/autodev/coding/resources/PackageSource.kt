package cc.unitmesh.autodev.coding.resources

import cc.unitmesh.autodev.coding.paths.isLocalPath

/** Host-injected npm version checks. Range matching stays outside this parser. */
fun interface NpmExactVersion {
    fun canonical(version: String): String?
}

fun interface NpmVersionRange {
    fun canonical(range: String): String?
}

data class NpmSemver(
    val exact: NpmExactVersion = NpmExactVersion(::defaultExactNpmVersion),
    val range: NpmVersionRange = NpmVersionRange(::defaultNpmVersionRange),
)

sealed class ParsedPackageSource {
    abstract val type: String
}

data class NpmPackageSource(
    val spec: String,
    val name: String,
    val version: String? = null,
    val range: String? = null,
    val pinned: Boolean = false,
) : ParsedPackageSource() {
    override val type: String get() = "npm"
}

data class GitPackageSource(
    val repo: String,
    val host: String,
    val path: String,
    val ref: String? = null,
    val pinned: Boolean = false,
) : ParsedPackageSource() {
    override val type: String get() = "git"
}

data class LocalPackageSource(
    val path: String,
) : ParsedPackageSource() {
    override val type: String get() = "local"
}

private data class SplitGitRef(val repo: String, val ref: String? = null)

private data class ParsedUrl(
    val protocol: String,
    val username: String,
    val hostname: String,
    val port: String,
    val pathname: String,
    val search: String,
    val hash: String,
) {
    fun href(): String {
        val auth = buildString {
            if (username.isNotEmpty()) {
                append(username)
                append('@')
            }
            append(hostname)
            if (port.isNotEmpty()) {
                append(':')
                append(port)
            }
        }
        return "$protocol//$auth$pathname$search$hash"
    }

    fun withPathname(pathname: String): ParsedUrl = copy(pathname = pathname)
}

private data class HostedGit(
    val domain: String,
    val user: String,
    val project: String,
    val committish: String? = null,
)

private val npmSpec = Regex("""^(@?[^@]+(?:/[^@]+)?)(?:@(.+))?$""")
private val protocolUrl = Regex("^(https?|ssh|git)://", RegexOption.IGNORE_CASE)
private val scpLike = Regex("""^git@([^:]+):(.+)$""")
private val exactSemver = Regex(
    """^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)(?:-((?:0|[1-9]\d*|\d*[A-Za-z-][0-9A-Za-z-]*)(?:\.(?:0|[1-9]\d*|\d*[A-Za-z-][0-9A-Za-z-]*))*))?(?:\+([0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*))?$""",
)
private val hostedDomains = setOf("github.com", "gist.github.com", "gitlab.com", "bitbucket.org")

fun parsePackageSource(source: String, semver: NpmSemver = NpmSemver()): ParsedPackageSource {
    if (source.startsWith("npm:")) {
        val spec = source.substring(4).trim()
        val parsed = parseNpmSpec(spec)
        val version = parsed.second
        return NpmPackageSource(
            spec = spec,
            name = parsed.first,
            version = version,
            range = version?.let { semver.range.canonical(it) },
            pinned = version != null && semver.exact.canonical(version) != null,
        )
    }
    if (isLocalPath(source)) return LocalPackageSource(source)
    return parseGitUrl(source) ?: LocalPackageSource(source)
}

fun packageSourceIdentity(
    source: String,
    localKey: (String) -> String = { it },
    semver: NpmSemver = NpmSemver(),
): String = when (val parsed = parsePackageSource(source, semver)) {
    is NpmPackageSource -> "npm:${parsed.name}"
    is GitPackageSource -> "git:${parsed.host}/${parsed.path}"
    is LocalPackageSource -> "local:${localKey(parsed.path)}"
}

fun parseGitUrl(source: String): GitPackageSource? {
    val trimmed = source.trim()
    val hasGitPrefix = trimmed.startsWith("git:")
    val url = if (hasGitPrefix) trimmed.substring(4).trim() else trimmed
    if (!hasGitPrefix && !protocolUrl.containsMatchIn(url)) return null

    val split = splitRef(url)
    val hostedCandidates = listOfNotNull(split.ref?.let { "${split.repo}#$it" }, url)
    for (candidate in hostedCandidates) {
        val info = hostedGitInfo(candidate) ?: continue
        if (split.ref != null && info.project.contains('@')) continue
        val useHttpsPrefix = listOf("http://", "https://", "ssh://", "git://", "git@").none { split.repo.startsWith(it) }
        return buildGitSource(
            repo = if (useHttpsPrefix) "https://${split.repo}" else split.repo,
            host = info.domain,
            path = "${info.user}/${info.project}",
            ref = info.committish ?: split.ref,
        )
    }

    val httpsCandidates = listOfNotNull(split.ref?.let { "https://${split.repo}#$it" }, "https://$url")
    for (candidate in httpsCandidates) {
        val info = hostedGitInfo(candidate) ?: continue
        if (split.ref != null && info.project.contains('@')) continue
        return buildGitSource(
            repo = "https://${split.repo}",
            host = info.domain,
            path = "${info.user}/${info.project}",
            ref = info.committish ?: split.ref,
        )
    }
    return parseGenericGitUrl(url)
}

private fun parseNpmSpec(spec: String): Pair<String, String?> {
    val match = npmSpec.matchEntire(spec) ?: return spec to null
    return (match.groupValues[1].ifEmpty { spec }) to match.groupValues[2].ifEmpty { null }
}

private fun splitRef(url: String): SplitGitRef {
    val scp = scpLike.matchEntire(url)
    if (scp != null) {
        val pathWithMaybeRef = scp.groupValues[2]
        val refSeparator = pathWithMaybeRef.indexOf('@')
        if (refSeparator < 0) return SplitGitRef(url)
        val repoPath = pathWithMaybeRef.substring(0, refSeparator)
        val ref = pathWithMaybeRef.substring(refSeparator + 1)
        if (repoPath.isEmpty() || ref.isEmpty()) return SplitGitRef(url)
        return SplitGitRef("git@${scp.groupValues[1]}:$repoPath", ref)
    }
    if (url.contains("://")) {
        val parsed = parseUrl(url) ?: return SplitGitRef(url)
        val pathWithMaybeRef = parsed.pathname.trimStart('/')
        val refSeparator = pathWithMaybeRef.indexOf('@')
        if (refSeparator < 0) return SplitGitRef(url)
        val repoPath = pathWithMaybeRef.substring(0, refSeparator)
        val ref = pathWithMaybeRef.substring(refSeparator + 1)
        if (repoPath.isEmpty() || ref.isEmpty()) return SplitGitRef(url)
        return SplitGitRef(parsed.withPathname("/$repoPath").href().trimEnd('/'), ref)
    }
    val slashIndex = url.indexOf('/')
    if (slashIndex < 0) return SplitGitRef(url)
    val host = url.substring(0, slashIndex)
    val pathWithMaybeRef = url.substring(slashIndex + 1)
    val refSeparator = pathWithMaybeRef.indexOf('@')
    if (refSeparator < 0) return SplitGitRef(url)
    val repoPath = pathWithMaybeRef.substring(0, refSeparator)
    val ref = pathWithMaybeRef.substring(refSeparator + 1)
    if (repoPath.isEmpty() || ref.isEmpty()) return SplitGitRef(url)
    return SplitGitRef("$host/$repoPath", ref)
}

private fun parseGenericGitUrl(url: String): GitPackageSource? {
    val split = splitRef(url)
    val repoWithoutRef = split.repo
    var repo = repoWithoutRef
    var host = ""
    var path = ""
    val scp = scpLike.matchEntire(repoWithoutRef)
    when {
        scp != null -> {
            host = scp.groupValues[1]
            path = scp.groupValues[2]
        }
        repoWithoutRef.startsWith("https://") ||
            repoWithoutRef.startsWith("http://") ||
            repoWithoutRef.startsWith("ssh://") ||
            repoWithoutRef.startsWith("git://") -> {
            val parsed = parseUrl(repoWithoutRef) ?: return null
            host = parsed.hostname
            path = parsed.pathname.trimStart('/')
        }
        else -> {
            val slashIndex = repoWithoutRef.indexOf('/')
            if (slashIndex < 0) return null
            host = repoWithoutRef.substring(0, slashIndex)
            path = repoWithoutRef.substring(slashIndex + 1)
            if (!host.contains('.') && host != "localhost") return null
            repo = "https://$repoWithoutRef"
        }
    }
    return buildGitSource(repo, host, path, split.ref)
}

private fun buildGitSource(repo: String, host: String, path: String, ref: String?): GitPackageSource? {
    if (path.startsWith("/")) return null
    val normalizedPath = path.removeSuffix(".git").trimStart('/')
    if (host.isEmpty() || normalizedPath.isEmpty() || normalizedPath.split('/').size < 2) return null
    if (hasUnsafeGitInstallPart(host, false) || hasUnsafeGitInstallPart(normalizedPath, true)) return null
    return GitPackageSource(repo = repo, host = host, path = normalizedPath, ref = ref, pinned = !ref.isNullOrEmpty())
}

private fun hasUnsafeGitInstallPart(value: String, allowSlash: Boolean): Boolean {
    val decoded = decodeUriComponent(value) ?: return true
    for (candidate in listOf(value, decoded)) {
        if ('\u0000' in candidate || '\\' in candidate || candidate.startsWith("/")) return true
        if (!allowSlash && '/' in candidate) return true
        if (candidate.split('/').contains("..")) return true
    }
    return false
}

private fun hostedGitInfo(url: String): HostedGit? {
    val shortcut = Regex("^(github|gitlab|bitbucket|gist):(.+)$", RegexOption.IGNORE_CASE).matchEntire(url)
    if (shortcut != null) {
        val domain = when (shortcut.groupValues[1].lowercase()) {
            "github" -> "github.com"
            "gist" -> "gist.github.com"
            "gitlab" -> "gitlab.com"
            else -> "bitbucket.org"
        }
        return hostedFromPath(domain, shortcut.groupValues[2], null)
    }

    val hashIndex = url.indexOf('#')
    val withoutHash = if (hashIndex >= 0) url.substring(0, hashIndex) else url
    val committish = if (hashIndex >= 0) url.substring(hashIndex + 1).ifEmpty { null } else null
    val scp = scpLike.matchEntire(withoutHash)
    if (scp != null) return hostedFromPath(scp.groupValues[1].lowercase(), scp.groupValues[2], committish)
    if (withoutHash.contains("://")) {
        val parsed = parseUrl(withoutHash) ?: return null
        return hostedFromPath(parsed.hostname, parsed.pathname.trimStart('/'), committish ?: parsed.hash.removePrefix("#").ifEmpty { null })
    }
    val slashIndex = withoutHash.indexOf('/')
    if (slashIndex < 0) return null
    return hostedFromPath(withoutHash.substring(0, slashIndex).lowercase(), withoutHash.substring(slashIndex + 1), committish)
}

private fun hostedFromPath(domain: String, rawPath: String, committish: String?): HostedGit? {
    if (domain !in hostedDomains) return null
    val path = rawPath.removeSuffix(".git").trimStart('/')
    val parts = path.split('/').filter { it.isNotEmpty() }
    if (parts.size != 2) return null
    val user = parts[0]
    val project = parts[1]
    if (user.isEmpty() || project.isEmpty()) return null
    return HostedGit(domain, user, project, committish)
}

private fun parseUrl(value: String): ParsedUrl? {
    val schemeSep = value.indexOf("://")
    if (schemeSep <= 0) return null
    val protocol = value.substring(0, schemeSep + 1).lowercase()
    if (protocol.length < 2) return null
    var rest = value.substring(schemeSep + 3)
    var hash = ""
    val hashIndex = rest.indexOf('#')
    if (hashIndex >= 0) {
        hash = rest.substring(hashIndex)
        rest = rest.substring(0, hashIndex)
    }
    var search = ""
    val searchIndex = rest.indexOf('?')
    if (searchIndex >= 0) {
        search = rest.substring(searchIndex)
        rest = rest.substring(0, searchIndex)
    }
    val slash = rest.indexOf('/')
    val authority = if (slash >= 0) rest.substring(0, slash) else rest
    val pathname = if (slash >= 0) rest.substring(slash) else ""
    if (authority.isEmpty()) return null
    val at = authority.lastIndexOf('@')
    val username = if (at >= 0) authority.substring(0, at) else ""
    val hostPort = if (at >= 0) authority.substring(at + 1) else authority
    if (hostPort.isEmpty() || hostPort.startsWith("[")) return null
    val colon = hostPort.lastIndexOf(':')
    val hostname: String
    val port: String
    if (colon >= 0 && hostPort.substring(colon + 1).all { it.isDigit() } && colon < hostPort.length - 1) {
        hostname = hostPort.substring(0, colon).lowercase()
        port = hostPort.substring(colon + 1)
    } else {
        hostname = hostPort.lowercase()
        port = ""
    }
    if (hostname.isEmpty()) return null
    return ParsedUrl(protocol, username, hostname, port, pathname.ifEmpty { "" }, search, hash)
}

private fun decodeUriComponent(value: String): String? {
    val out = StringBuilder(value.length)
    val pending = ArrayList<Int>()
    fun flush(): Boolean {
        if (pending.isEmpty()) return true
        val decoded = decodeUtf8(pending) ?: return false
        out.append(decoded)
        pending.clear()
        return true
    }
    var i = 0
    while (i < value.length) {
        val c = value[i]
        if (c == '%') {
            if (i + 2 >= value.length) return null
            val hi = hexValue(value[i + 1]) ?: return null
            val lo = hexValue(value[i + 2]) ?: return null
            pending.add((hi shl 4) + lo)
            i += 3
        } else {
            if (!flush()) return null
            out.append(c)
            i += 1
        }
    }
    return if (flush()) out.toString() else null
}

private fun decodeUtf8(bytes: List<Int>): String? {
    val chars = StringBuilder()
    var i = 0
    while (i < bytes.size) {
        val b0 = bytes[i]
        val code: Int
        val size: Int
        when {
            b0 and 0x80 == 0 -> {
                code = b0
                size = 1
            }
            b0 and 0xE0 == 0xC0 -> {
                code = b0 and 0x1F
                size = 2
            }
            b0 and 0xF0 == 0xE0 -> {
                code = b0 and 0x0F
                size = 3
            }
            b0 and 0xF8 == 0xF0 -> {
                code = b0 and 0x07
                size = 4
            }
            else -> return null
        }
        if (i + size > bytes.size) return null
        var value = code
        for (offset in 1 until size) {
            val next = bytes[i + offset]
            if (next and 0xC0 != 0x80) return null
            value = (value shl 6) or (next and 0x3F)
        }
        val min = when (size) {
            2 -> 0x80
            3 -> 0x800
            4 -> 0x10000
            else -> 0
        }
        if (value < min || value in 0xD800..0xDFFF || value > 0x10FFFF) return null
        if (value <= 0xFFFF) {
            chars.append(value.toChar())
        } else {
            val cp = value - 0x10000
            chars.append(((cp shr 10) + 0xD800).toChar())
            chars.append(((cp and 0x3FF) + 0xDC00).toChar())
        }
        i += size
    }
    return chars.toString()
}

private fun hexValue(c: Char): Int? = when (c) {
    in '0'..'9' -> c - '0'
    in 'a'..'f' -> c - 'a' + 10
    in 'A'..'F' -> c - 'A' + 10
    else -> null
}

internal fun defaultExactNpmVersion(version: String): String? =
    exactSemver.matchEntire(version.trim())?.value

internal fun defaultNpmVersionRange(range: String): String? {
    val trimmed = range.trim()
    if (trimmed.isEmpty()) return null
    if (defaultExactNpmVersion(trimmed) != null) return trimmed
    if (trimmed == "*" || trimmed.equals("x", ignoreCase = true)) return trimmed
    val tokens = trimmed.split(Regex("""\s*\|\|\s*"""))
    if (tokens.any { it.isEmpty() }) return null
    return if (tokens.all(::isNpmRangeToken)) trimmed else null
}

private fun isNpmRangeToken(token: String): Boolean {
    val hyphen = token.split(Regex("""\s+-\s+"""))
    if (hyphen.size == 2) return hyphen.all { isNpmPartialVersion(it.trim()) }
    val parts = token.trim().split(Regex("""\s+""")).filter { it.isNotEmpty() }
    return parts.isNotEmpty() && parts.all(::isNpmComparator)
}

private fun isNpmComparator(part: String): Boolean {
    val raw = when {
        part.startsWith(">=") || part.startsWith("<=") -> part.substring(2)
        part.startsWith(">") || part.startsWith("<") || part.startsWith("=") ||
            part.startsWith("^") || part.startsWith("~") -> part.substring(1)
        else -> part
    }
    return isNpmPartialVersion(raw)
}

private fun isNpmPartialVersion(value: String): Boolean {
    if (value.isEmpty()) return false
    if (value == "*" || value.equals("x", ignoreCase = true)) return true
    val core = value.removePrefix("v").removePrefix("V")
    val pieces = core.split('.')
    if (pieces.isEmpty() || pieces.size > 3) return false
    return pieces.all { piece ->
        piece == "*" || piece.equals("x", ignoreCase = true) || piece.all { it.isDigit() }
    }
}
