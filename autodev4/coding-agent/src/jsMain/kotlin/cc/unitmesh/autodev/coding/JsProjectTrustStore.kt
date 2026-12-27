@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.coding.resources.ProjectTrust
import cc.unitmesh.autodev.coding.resources.ProjectTrustOption
import cc.unitmesh.autodev.coding.resources.ProjectTrustStore
import cc.unitmesh.autodev.coding.resources.ProjectTrustStoreEntry
import cc.unitmesh.autodev.coding.resources.ProjectTrustUpdate
import kotlin.js.json

private const val TRUST_LOCK_ATTEMPTS = 10
private const val TRUST_LOCK_DELAY_MS = 20

private const val TRUST_STORE_MAX_BYTES = 1024 * 1024

private fun present(value: dynamic): Boolean = value != null

private fun requiredHost(host: dynamic) {
    check(present(host) && jsTypeOf(host) == "object") { "Project trust host is required" }
    check(present(host.fs) && jsTypeOf(host.fs) == "object") { "Project trust host.fs is required" }
    check(present(host.path) && jsTypeOf(host.path) == "object") { "Project trust host.path is required" }
    for (name in listOf("existsSync", "readFileSync", "realpathSync", "statSync", "lstatSync")) {
        check(jsTypeOf(host.fs[name]) == "function") { "Project trust host.fs.$name is required" }
    }
    for (name in listOf("isAbsolute", "join", "dirname", "basename", "resolve")) {
        check(jsTypeOf(host.path[name]) == "function") { "Project trust host.path.$name is required" }
    }
}

private fun platformOf(host: dynamic): String {
    val value = host.platform
    val platform = (if (jsTypeOf(value) == "function") value() else value) as? String
    check(!platform.isNullOrEmpty()) { "Project trust host.platform is required" }
    return platform
}

private fun homeDirOf(options: dynamic, host: dynamic): String? {
    val fromOptions = options?.homeDir
    val fromHost = host?.homeDir
    val value = fromOptions as? String ?: fromHost as? String
    return value?.takeIf { it.isNotEmpty() }
}

private fun configDirOf(options: dynamic, host: dynamic): String {
    val name = options?.configDirName as? String ?: host?.configDirName as? String ?: ".pi"
    require(name.isNotEmpty() && name != "." && name != ".." && name.none { it in "/\\\u0000" }) {
        "configDirName must be one path component"
    }
    return name
}

private fun projectTrust(host: dynamic, options: dynamic = undefined): ProjectTrust {
    requiredHost(host)
    return ProjectTrust(
        NodeProjectFs(host.fs),
        NodeProjectPaths(host.path, platformOf(host)),
        homeDirOf(options, host),
        configDirOf(options, host),
    )
}

private fun requiredCwd(cwd: dynamic): String {
    val name = cwd as? String
    require(!name.isNullOrEmpty() && '\u0000' !in name) { "cwd is required" }
    return name
}

private fun decisionOf(value: dynamic): Boolean? {
    if (value === null) return null
    return value as? Boolean ?: throw IllegalArgumentException("Trust decision must be true, false, or null")
}

private fun entryToJs(entry: ProjectTrustStoreEntry?): dynamic =
    if (entry == null) null else json("path" to entry.path, "decision" to entry.decision)

private fun optionToJs(option: ProjectTrustOption): dynamic = json(
    "label" to option.label,
    "trusted" to option.trusted,
    "updates" to option.updates.map { json("path" to it.path, "decision" to it.decision) }.toTypedArray(),
    "savedPath" to (option.savedPath ?: undefined),
)

private fun updatesOf(decisions: dynamic): List<ProjectTrustUpdate> {
    require(js("Array.isArray(decisions)") as Boolean) { "Trust updates are required" }
    return List(decisions.length as Int) { index ->
        val item = decisions[index]
        ProjectTrustUpdate(requiredCwd(item?.path), decisionOf(item.decision))
    }
}

/**
 * File-backed project trust store matching Pi trust-manager.ts.
 * The host must supply agentDir, filesystem ports, and lockfile.lockSync.
 * Missing trust.json reads as null. Writable files are created only by set.
 */
@JsExport
class JsProjectTrustStore(agentDir: String, private val host: dynamic) {
    private val fs: dynamic
    private val paths: dynamic
    private val lockfile: dynamic
    private val trustDir: String
    private val trustPath: String

    init {
        requiredHost(host)
        check(jsTypeOf(host.fs.mkdirSync) == "function") { "Project trust host.fs.mkdirSync is required" }
        for (name in listOf("openSync", "closeSync", "fstatSync", "writeFileSync", "renameSync", "unlinkSync")) {
            check(jsTypeOf(host.fs[name]) == "function") { "Project trust host.fs.$name is required" }
        }
        lockfile = host.lockfile
        check(present(lockfile) && jsTypeOf(lockfile.lockSync) == "function") {
            "Project trust host.lockfile.lockSync is required"
        }
        check(agentDir.isNotEmpty()) { "agentDir is required" }
        check('\u0000' !in agentDir) { "agentDir is required" }
        fs = host.fs
        paths = host.path
        trustDir = paths.resolve(agentDir) as String
        trustPath = paths.join(trustDir, "trust.json") as String
    }

    fun get(cwd: String): Boolean? = getEntryValue(cwd)?.decision

    fun getEntry(cwd: String): dynamic = entryToJs(getEntryValue(cwd))

    fun set(cwd: String, decision: dynamic) {
        setMany(arrayOf(json("path" to requiredCwd(cwd), "decision" to decision)))
    }

    fun setMany(decisions: dynamic) {
        val updates = updatesOf(decisions)
        if (updates.isEmpty()) return
        fs.mkdirSync(trustDir, json("recursive" to true, "mode" to 448))
        withTrustLock {
            val store = loadStore()
            store.setMany(updates)
            writeStore(store)
        }
    }

    private fun getEntryValue(cwd: String): ProjectTrustStoreEntry? {
        requiredCwd(cwd)
        if (fs.existsSync(trustDir) != true) return null
        return withTrustLock { loadStore().getEntry(cwd) }
    }

    private fun loadStore(): ProjectTrustStore {
        val store = ProjectTrustStore(projectTrust(host, host))
        store.load(readRaw(), trustPath)
        return store
    }

    private fun readRaw(): String? {
        val before = fs.lstatSync(trustPath, json("throwIfNoEntry" to false)) ?: return null
        require(before.isFile() == true) { "Trust store must be a regular file" }
        val flags = (fs.constants?.O_NOFOLLOW as? Int ?: 0) or (fs.constants?.O_NONBLOCK as? Int ?: 0)
        val fd = fs.openSync(trustPath, flags)
        try {
            val opened = fs.fstatSync(fd)
            require(opened.isFile() == true && opened.dev == before.dev && opened.ino == before.ino) {
                "Trust store changed while reading"
            }
            require(opened.size <= TRUST_STORE_MAX_BYTES) { "Trust store exceeds the configured limit" }
            val raw = fs.readFileSync(fd)
            require(raw.length == opened.size) { "Trust store changed while reading" }
            return js("new TextDecoder('utf-8', {fatal:true})").decode(raw) as String
        } finally {
            fs.closeSync(fd)
        }
    }

    private fun writeStore(store: ProjectTrustStore) {
        val data = store.encode()
        require(data.encodeToByteArray().size <= TRUST_STORE_MAX_BYTES) { "Trust store exceeds the configured limit" }
        val temp = "$trustPath.${js("crypto.randomUUID()")}.part"
        val fd = fs.openSync(temp, "wx", 384)
        var committed = false
        try {
            try {
                fs.writeFileSync(fd, data, "utf-8")
            } finally {
                fs.closeSync(fd)
            }
            fs.renameSync(temp, trustPath)
            committed = true
        } finally {
            if (!committed) fs.unlinkSync(temp)
        }
    }

    private fun <T> withTrustLock(action: () -> T): T {
        val release = acquireLock()
        try {
            return action()
        } finally {
            releaseLock(release)
        }
    }

    private fun acquireLock(): dynamic {
        var attempt = 1
        while (true) {
            try {
                val release = lockfile.lockSync(
                    trustDir,
                    json("realpath" to false, "lockfilePath" to "$trustPath.lock"),
                )
                check(jsTypeOf(release) == "function") { "Project trust lockfile.lockSync must return a release function" }
                return release
            } catch (failure: dynamic) {
                if (failure?.code != "ELOCKED" || attempt++ >= TRUST_LOCK_ATTEMPTS) throw failure
                waitForLock(TRUST_LOCK_DELAY_MS)
            }
        }
    }

    private fun waitForLock(delay: Int) {
        js("Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, delay)")
    }

    private fun releaseLock(release: dynamic) {
        if (jsTypeOf(release) == "function") release()
    }
}

@JsExport
fun jsHasTrustRequiringProjectResources(cwd: String, options: dynamic, host: dynamic): Boolean {
    val homeDir = homeDirOf(options, host)
    check(homeDir != null) { "Project trust homeDir is required" }
    return projectTrust(host, options).hasTrustRequiringProjectResources(requiredCwd(cwd))
}

@JsExport
fun jsGetProjectTrustOptions(cwd: String, options: dynamic, host: dynamic): Array<dynamic> {
    val includeSessionOnly = options?.includeSessionOnly == true
    return projectTrust(host, options)
        .getProjectTrustOptions(requiredCwd(cwd), includeSessionOnly)
        .map(::optionToJs)
        .toTypedArray()
}

@JsExport
fun jsGetProjectTrustParentPath(cwd: String, host: dynamic): String? =
    projectTrust(host).getProjectTrustParentPath(requiredCwd(cwd))
