@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding.paths

import kotlin.js.Promise
import kotlin.js.json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.await
import kotlinx.coroutines.promise

private class JsPathDialect(private val api: dynamic) : PathDialect {
    override val separator: Char get() = (api.sep as String).single()
    override fun isAbsolute(path: String): Boolean = api.isAbsolute(path) as Boolean
    override fun join(base: String, path: String): String = api.join(base, path) as String
    override fun resolve(base: String, path: String): String =
        if (base.isEmpty()) api.resolve(path) as String else api.resolve(base, path) as String

    override fun relative(from: String, to: String): String = api.relative(from, to) as String
}

private fun inputOptions(options: dynamic) = PathInputOptions(
    trim = (options?.trim as? Boolean) ?: false,
    expandTilde = (options?.expandTilde as? Boolean) ?: true,
    homeDir = options?.homeDir as? String,
)

private fun PathCandidate.toJs(): dynamic = json("spelling" to spelling, "absolutePath" to absolutePath)

private fun candidate(value: dynamic) =
    PathCandidate(value.spelling as String, value.absolutePath as String)

private fun decodeUri(name: String): String = js("decodeURIComponent")(name) as String

private fun encodeUri(name: String): String =
    (js("encodeURIComponent")(name) as String).replace("%3A", ":", ignoreCase = true)

private fun jsUrl(href: String): dynamic {
    val make: dynamic = js("(function(value) { return new URL(value); })")
    return make(href)
}

// Decode each URL segment, then write variants back encoded so '%', tab, '#', and '\' stay in the name.
internal fun parseJsFileUrl(href: String): FileUrlNames? = try {
    val url = jsUrl(href)
    val names = (url.pathname as String).split("/").map(::decodeUri)
    FileUrlNames(names) { next ->
        val copy = jsUrl(href)
        copy.pathname = next.joinToString("/") { encodeUri(it) }
        copy.href as String
    }
} catch (_: dynamic) {
    null
}

@JsExport
fun jsIsLocalPath(value: String): Boolean = isLocalPath(value)

@JsExport
fun jsNormalizeWindowsShellPath(path: String): String = normalizeWindowsShellPath(path)

@JsExport
class JsPaths(private val host: dynamic) {
    private fun paths(): Paths {
        val windows = host.platform() == "win32"
        return Paths(
            JsPathDialect(host.path),
            JsPathDialect(if (windows) host.path.win32 else host.path.posix),
            windows,
            { host.cwd() as String },
            { host.home() as String },
            { host.fromFileUrl(it) as String },
        )
    }

    fun canonicalizePath(path: String): String = host.realpathOrOriginal(path) as String
    fun getFileRevision(path: String): dynamic = host.fileRevision(path)
    fun getPathComparisonKey(path: String): String = paths().comparisonKey(path)
    fun pathsEqual(left: String, right: String): Boolean = paths().equal(left, right)
    fun isPathWithin(parent: String, child: String): Boolean = paths().within(parent, child)
    fun shortenHomePath(path: String, home: String): String = paths().shortenHome(path, home)
    fun normalizePath(path: String, options: dynamic): String = paths().normalize(path, inputOptions(options))
    fun resolvePath(path: String, base: String, options: dynamic): String =
        paths().resolve(path, base, inputOptions(options))

    fun getCwdRelativePath(path: String, cwd: String): dynamic = paths().cwdRelative(path, cwd) ?: undefined
    fun formatPathRelativeToCwdOrAbsolute(path: String, cwd: String): String = paths().format(path, cwd)
    fun resolveLinkUrl(href: String, cwd: String): dynamic = paths().linkUrl(
        href, cwd, { host.exists(it) as Boolean }, { host.toFileUrl(it) as String },
    ) ?: undefined

    private fun candidates(path: String, cwd: String): List<PathCandidate> {
        val paths = paths()
        return readCandidates(path, { paths.resolve(it, cwd) }, { host.decompose(it) as String }, ::parseJsFileUrl)
    }

    fun readCandidates(path: String, cwd: String): Array<dynamic> =
        candidates(path, cwd).map { it.toJs() }.toTypedArray()

    fun resolveReadPath(path: String, cwd: String, probe: (String) -> Boolean): String =
        resolveReadPath(candidates(path, cwd), probe)

    fun findExisting(candidates: Array<dynamic>, probe: (String) -> Promise<dynamic>, signal: dynamic): Promise<dynamic> =
        CoroutineScope(Dispatchers.Default).promise {
            val lookup = lookup(candidates, probe, signal)
            val result = json("candidate" to lookup.candidate.toJs()).asDynamic()
            when (val outcome = lookup.result) {
                null -> result.kind = "unchecked"
                is PathProbeResult.Found -> {
                    result.kind = "found"
                    result.answer = outcome.answer
                }
                is PathProbeResult.Missing -> {
                    result.kind = "missing"
                    if (outcome.absence != null) result.absence = outcome.absence
                }
                is PathProbeResult.Failed -> {
                    result.kind = "failed"
                    result.error = outcome.error
                }
            }
            result
        }

    fun findFile(
        candidates: Array<dynamic>,
        probe: (String) -> Promise<dynamic>,
        access: (String) -> Promise<dynamic>,
        custom: Boolean,
        signal: dynamic,
    ): Promise<dynamic> = CoroutineScope(Dispatchers.Default).promise {
        val lookup = lookup(candidates, probe, signal)
        checkAbort(signal)
        val chosen = lookup.candidate.toJs()
        when (val outcome = lookup.result) {
            is PathProbeResult.Failed -> json("kind" to "failed", "candidate" to chosen, "error" to outcome.error)
            is PathProbeResult.Missing -> json(
                "kind" to "failed", "candidate" to chosen, "error" to (outcome.absence ?: undefined),
            )
            else -> {
                val checked = if (custom && outcome is PathProbeResult.Found) null
                    else access(lookup.candidate.absolutePath).await()
                if (checked != null && checked.ok != true) {
                    json("kind" to "failed", "candidate" to chosen, "error" to checked.error)
                } else {
                    json("kind" to "ok", "candidate" to chosen)
                }
            }
        }
    }

    private suspend fun lookup(
        candidates: Array<dynamic>,
        probe: (String) -> Promise<dynamic>,
        signal: dynamic,
    ): PathLookup<dynamic, dynamic> = findExisting(candidates.map(::candidate), { checkAbort(signal) }) { path ->
        val response = probe(path).await()
        when {
            response.ok == true && response.present == true -> PathProbeResult.Found(response.answer)
            response.ok == true -> PathProbeResult.Missing()
            response.absent == true -> PathProbeResult.Missing(response.error)
            else -> PathProbeResult.Failed(response.error)
        }
    }

    private fun checkAbort(signal: dynamic) {
        if (signal?.aborted == true) error("Operation aborted")
    }
}
