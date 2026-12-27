@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding

import kotlin.js.Promise
import kotlin.js.json
import kotlin.math.min
import kotlin.math.round
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.await
import kotlinx.coroutines.launch

private const val AUTH_FILE_MODE = 0x180
private const val AUTH_DIR_MODE = 0x1C0
private const val LOCK_STALE_MS = 30_000
private const val LOCK_MAX_DELAY_MS = 2_000
private const val MAX_EPERM_RETRIES = 5
private const val SYNC_LOCK_ATTEMPTS = 10
private const val SYNC_LOCK_DELAY_MS = 20

internal class AuthPathChanged : IllegalStateException("authPath identity changed")
private class RawAuthFailure(val value: dynamic) : Exception()

private fun missing(value: dynamic): Boolean = value == null || jsTypeOf(value) == "undefined"

private fun present(value: dynamic): Boolean = !missing(value)

private fun throwRaw(error: dynamic): Nothing = throw RawAuthFailure(error)

private fun jsThrow(error: dynamic): Nothing {
    js("throw error")
    throw IllegalStateException("JS throw failed")
}

private fun capture(value: dynamic): Promise<dynamic> = js(
    "Promise.resolve(value).then(function (result) { return { failed: false, value: result }; }, function (error) { return { failed: true, error: error }; })",
)

private suspend fun awaitRaw(value: dynamic): dynamic {
    if (missing(value) || jsTypeOf(value.then) != "function") return value
    val box = capture(value).await()
    if (box.failed == true) throwRaw(box.error)
    return box.value
}

private fun abortIfNeeded(signal: dynamic) {
    if (missing(signal) || signal.aborted != true) return
    try {
        signal.throwIfAborted()
    } catch (failure: RawAuthFailure) {
        throw failure
    } catch (failure: Throwable) {
        throwRaw(failure)
    } catch (failure: dynamic) {
        throwRaw(failure)
    }
}

private fun nowMs(): Double = js("Date.now()") as Double

private fun randomUnit(): Double = js("Math.random()") as Double

/**
 * JS file backend matching Pi FileAuthStorageBackend.
 * The caller supplies an authorized absolute auth.json path and host ports.
 */
@JsExport
class JsFileAuthBackend(authPath: String, private val host: dynamic) {
    private val fs: dynamic
    private val paths: dynamic
    private val lockfile: dynamic
    private val requestedPath: String
    private val authPath: String
    private var boundDirectory: String
    private var directoryKey: String

    init {
        require(present(host)) { "Host is required" }
        fs = host.fs
        paths = host.path
        lockfile = host.lockfile
        require(present(fs) && jsTypeOf(fs.existsSync) == "function") { "Host.fs.existsSync is required" }
        require(jsTypeOf(fs.mkdirSync) == "function") { "Host.fs.mkdirSync is required" }
        require(jsTypeOf(fs.readFileSync) == "function") { "Host.fs.readFileSync is required" }
        require(jsTypeOf(fs.writeFileSync) == "function") { "Host.fs.writeFileSync is required" }
        require(jsTypeOf(fs.lstatSync) == "function") { "Host.fs.lstatSync is required" }
        require(jsTypeOf(fs.realpathSync) == "function") { "Host.fs.realpathSync is required" }
        require(jsTypeOf(fs.statSync) == "function") { "Host.fs.statSync is required" }
        require(present(paths) && jsTypeOf(paths.isAbsolute) == "function") { "Host.path.isAbsolute is required" }
        require(jsTypeOf(paths.dirname) == "function") { "Host.path.dirname is required" }
        require(jsTypeOf(paths.basename) == "function") { "Host.path.basename is required" }
        require(present(lockfile) && jsTypeOf(lockfile.lockSync) == "function") { "Host.lockfile.lockSync is required" }
        require(jsTypeOf(lockfile.lock) == "function") { "Host.lockfile.lock is required" }
        require(jsTypeOf(host.platform) == "function") { "Host.platform is required" }
        requestedPath = checkedPath(authPath)
        require(jsTypeOf(paths.join) == "function") { "Host.path.join is required" }
        this.authPath = resolvePath(allowMissing = true)
        boundDirectory = paths.dirname(this.authPath) as String
        while (fs.existsSync(boundDirectory) != true) {
            val next = paths.dirname(boundDirectory) as String
            require(next != boundDirectory) { "authPath has no existing parent" }
            boundDirectory = next
        }
        directoryKey = identity(boundDirectory)
    }

    fun withLock(fn: dynamic): dynamic {
        require(jsTypeOf(fn) == "function") { "withLock callback is required" }
        var release: dynamic = undefined
        try {
            val expected = prepareBoundFile()
            release = acquireLockSyncWithRetry()
            confirmBoundPath(expected)
            val current = readCurrent()
            val outcome = fn(current)
            confirmBoundPath(expected)
            commit(current, outcome)
            return outcome.result
        } catch (failure: RawAuthFailure) {
            jsThrow(failure.value)
        } catch (failure: Throwable) {
            throw failure
        } catch (failure: dynamic) {
            jsThrow(failure)
        } finally {
            releaseSync(release)
        }
    }

    fun withLockAsync(fn: dynamic, options: dynamic = undefined): Promise<dynamic> =
        Promise { resolve, reject ->
            CoroutineScope(Dispatchers.Unconfined).launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    resolve(runWithLockAsync(fn, options))
                } catch (failure: RawAuthFailure) {
                    reject(failure.value)
                } catch (failure: Throwable) {
                    reject(failure)
                } catch (failure: dynamic) {
                    reject(failure)
                }
            }
        }

    private suspend fun runWithLockAsync(fn: dynamic, options: dynamic): dynamic {
        require(jsTypeOf(fn) == "function") { "withLockAsync callback is required" }
        val signal = if (missing(options)) undefined else options.signal
        abortIfNeeded(signal)
        val expected = prepareBoundFile()
        var release: dynamic = undefined
        val compromised: dynamic = json("flag" to false, "error" to undefined)
        try {
            release = acquireLockAsync(signal) { error ->
                compromised.flag = true
                compromised.error = error
            }
            throwIfCompromised(compromised)
            abortIfNeeded(signal)
            confirmBoundPath(expected)
            val current = readCurrent()
            val outcome = awaitRaw(fn(current))
            throwIfCompromised(compromised)
            abortIfNeeded(signal)
            confirmBoundPath(expected)
            commit(current, outcome)
            throwIfCompromised(compromised)
            return outcome.result
        } finally {
            releaseAsync(release)
        }
    }

    private fun checkedPath(value: String): String {
        require(value.isNotEmpty()) { "authPath must be an absolute JSON file" }
        require('\u0000' !in value) { "authPath must be an absolute JSON file" }
        require(paths.isAbsolute(value) == true) { "authPath must be an absolute JSON file" }
        val parts = value.split('/', '\\')
        require(".." !in parts) { "authPath must not contain path traversal" }
        require(isJsonFileName(value)) { "authPath must be an absolute JSON file" }
        return value
    }

    private fun isJsonFileName(value: String): Boolean {
        val name = paths.basename(value) as String
        val windows = platform() == "win32"
        return name.length > 5 && name.endsWith(".json", ignoreCase = windows)
    }

    private fun platform(): String = host.platform() as String

    private fun retryableLockCode(error: dynamic): String? {
        val code = error?.code as? String ?: return null
        if (code == "ELOCKED") return code
        if (code == "EPERM" && platform() == "win32") return code
        return null
    }

    // Resolve existing aliases and any existing ancestor before file creation.
    // Never let a second operation retarget the first one's pending lock or write.
    private fun resolvePath(allowMissing: Boolean): String {
        var existing = requestedPath
        val suffix = mutableListOf<String>()
        val options = json("throwIfNoEntry" to false)
        while (missing(fs.lstatSync(existing, options))) {
            require(allowMissing) { "authPath must resolve to an existing JSON file" }
            val parent = paths.dirname(existing) as String
            require(parent != existing) { "authPath has no existing parent" }
            suffix.add(paths.basename(existing) as String)
            existing = parent
        }
        var resolved = fs.realpathSync(existing) as String
        val target = fs.statSync(resolved)
        if (suffix.isEmpty()) {
            require(target.isFile() == true) { "authPath must resolve to a regular JSON file" }
        } else {
            require(target.isDirectory() == true) { "Invalid authPath parent" }
            for (part in suffix.asReversed()) resolved = paths.join(resolved, part) as String
        }
        require(isJsonFileName(resolved)) { "authPath must resolve to an absolute JSON file" }
        return resolved
    }

    private fun identity(path: String): String {
        val stat = fs.statSync(path, json("bigint" to true))
        return "${stat.dev}:${stat.ino}"
    }

    // Bind the nearest existing parent lazily. Atomic key rotation between complete
    // operations is allowed. One in-flight lock must only ever act on its original file.
    private fun confirmBoundPath(expected: String? = null) {
        try {
            if (resolvePath(allowMissing = expected == null) != authPath ||
                identity(boundDirectory) != directoryKey ||
                (expected != null && identity(authPath) != expected)
            ) throw AuthPathChanged()
        } catch (_: dynamic) {
            throw AuthPathChanged()
        }
    }

    private fun prepareBoundFile(): String {
        confirmBoundPath()
        ensureParentDir()
        confirmBoundPath()
        val parent = paths.dirname(authPath) as String
        if (boundDirectory != parent) {
            directoryKey = identity(parent)
            boundDirectory = parent
        }
        ensureFileExists()
        return identity(authPath).also { confirmBoundPath(it) }
    }

    private fun ensureParentDir() {
        val dir = paths.dirname(authPath) as String
        if (fs.existsSync(dir) != true) {
            fs.mkdirSync(dir, json("recursive" to true, "mode" to AUTH_DIR_MODE))
        }
    }

    private fun ensureFileExists() {
        if (fs.existsSync(authPath) == true) return
        try {
            fs.writeFileSync(authPath, "{}", json("encoding" to "utf-8", "mode" to AUTH_FILE_MODE, "flag" to "wx"))
        } catch (e: dynamic) {
            if (e?.code != "EEXIST") jsThrow(e)
        }
    }

    internal var readRevision: String? = null
        private set

    internal fun revision(): String? = try {
        confirmBoundPath()
        val stat = fs.statSync(authPath, json("bigint" to true))
        "${stat.dev}:${stat.ino}:${stat.size}:${stat.mtimeNs}:${stat.ctimeNs}"
    } catch (changed: AuthPathChanged) {
        throw changed
    } catch (_: dynamic) {
        null
    }

    private fun readCurrent(): dynamic {
        val before = revision()
        val text = if (fs.existsSync(authPath) == true) fs.readFileSync(authPath, "utf-8") else undefined
        readRevision = before?.takeIf { it == revision() }
        return text
    }

    private fun acquireLockSyncWithRetry(): dynamic {
        var attempt = 1
        while (true) {
            try {
                return lockfile.lockSync(authPath)
            } catch (failure: Throwable) {
                retrySyncLock(failure, attempt)
            } catch (failure: dynamic) {
                retrySyncLock(failure, attempt)
            }
            attempt++
        }
    }

    private fun retrySyncLock(failure: dynamic, attempt: Int) {
        if (retryableLockCode(failure) == null || attempt == SYNC_LOCK_ATTEMPTS) {
            if (failure is RawAuthFailure) throw failure
            throwRaw(failure)
        }
        val start = nowMs()
        while (nowMs() - start < SYNC_LOCK_DELAY_MS) {
            // Busy wait keeps withLock synchronous.
        }
    }

    private suspend fun acquireLockAsync(signal: dynamic, onCompromised: (dynamic) -> Unit): dynamic {
        val deadline = nowMs() + LOCK_STALE_MS
        var retry = 0
        var epermRetries = 0
        while (true) {
            abortIfNeeded(signal)
            var release: dynamic = undefined
            try {
                val lockOptions: dynamic = json("retries" to 0, "stale" to LOCK_STALE_MS)
                lockOptions.onCompromised = onCompromised
                release = awaitRaw(lockfile.lock(authPath, lockOptions))
            } catch (failure: RawAuthFailure) {
                retryAsyncLock(failure.value, signal, deadline, retry, epermRetries).also {
                    retry = it.first
                    epermRetries = it.second
                }
                continue
            } catch (failure: Throwable) {
                retryAsyncLock(failure, signal, deadline, retry, epermRetries).also {
                    retry = it.first
                    epermRetries = it.second
                }
                continue
            } catch (failure: dynamic) {
                retryAsyncLock(failure, signal, deadline, retry, epermRetries).also {
                    retry = it.first
                    epermRetries = it.second
                }
                continue
            }
            if (present(signal) && signal.aborted == true) {
                releaseAsync(release)
                abortIfNeeded(signal)
            }
            return release
        }
    }

    private suspend fun retryAsyncLock(
        error: dynamic,
        signal: dynamic,
        deadline: Double,
        retry: Int,
        epermRetries: Int,
    ): Pair<Int, Int> {
        abortIfNeeded(signal)
        val code = retryableLockCode(error)
        val remaining = deadline - nowMs()
        if (code == null || remaining <= 0) throwRaw(error)
        var nextEperm = epermRetries
        if (code == "EPERM" && ++nextEperm > MAX_EPERM_RETRIES) throwRaw(error)
        val shift = if (retry >= 30) 30 else retry
        val base = min(10.0 * (1 shl shift), LOCK_MAX_DELAY_MS / 2.0)
        val delayMs = min(round(base * (1.0 + randomUnit())), remaining).toInt()
        sleep(delayMs, signal)
        return (retry + 1) to nextEperm
    }

    private suspend fun sleep(delayMs: Int, signal: dynamic) {
        if (delayMs <= 0) {
            abortIfNeeded(signal)
            return
        }
        awaitRaw(
            Promise<dynamic> { resolve, reject ->
                var settled = false
                var timer: dynamic = undefined
                val onAbort: () -> Unit = {
                    if (!settled) {
                        settled = true
                        js("clearTimeout")(timer)
                        try {
                            abortIfNeeded(signal)
                        } catch (failure: RawAuthFailure) {
                            reject(failure.value)
                        }
                    }
                }
                timer = js("setTimeout")({
                    if (!settled) {
                        settled = true
                        if (present(signal)) signal.removeEventListener("abort", onAbort)
                        resolve(undefined)
                    }
                }, delayMs)
                if (present(signal)) {
                    signal.addEventListener("abort", onAbort, json("once" to true))
                    if (signal.aborted == true) onAbort()
                }
            },
        )
    }

    private fun throwIfCompromised(compromised: dynamic) {
        if (compromised.flag != true) return
        if (present(compromised.error)) throwRaw(compromised.error)
        throwRaw(js("new Error('Auth storage lock was compromised')"))
    }

    private fun commit(current: dynamic, outcome: dynamic) {
        require(present(outcome)) { "Lock callback must return { result, next }" }
        val next = outcome.next
        if (jsTypeOf(next) == "undefined") return
        refuseMalformedOverwrite(current)
        fs.writeFileSync(authPath, next, json("encoding" to "utf-8", "mode" to AUTH_FILE_MODE))
    }

    private fun refuseMalformedOverwrite(current: dynamic) {
        if (missing(current)) return
        val text = current as? String ?: return
        if (text.isEmpty()) return
        val body = if (text[0] == '\uFEFF') text.substring(1) else text
        try {
            js("JSON").parse(body)
        } catch (failure: Throwable) {
            throwRaw(failure)
        } catch (failure: dynamic) {
            throwRaw(failure)
        }
    }

    private fun releaseSync(release: dynamic) {
        if (jsTypeOf(release) == "function") release()
    }

    private suspend fun releaseAsync(release: dynamic) {
        if (jsTypeOf(release) != "function") return
        try {
            awaitRaw(release())
        } catch (_: RawAuthFailure) {
            // Ignore unlock errors when the lock is compromised.
        } catch (_: Throwable) {
        } catch (_: dynamic) {
        }
    }
}
