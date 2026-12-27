@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.coding.resources.ProjectTrust
import cc.unitmesh.autodev.coding.resources.ProjectTrustOption
import cc.unitmesh.autodev.coding.resources.ProjectTrustStage
import cc.unitmesh.autodev.coding.resources.ProjectTrustStore
import cc.unitmesh.autodev.coding.resources.ProjectTrustStoreEntry
import cc.unitmesh.autodev.coding.resources.ProjectTrustUpdate
import kotlin.js.json

private const val TRUST_LOCK_ATTEMPTS = 10
private const val TRUST_LOCK_DELAY_MS = 20
// Real cross-process locks share the JVM wait budget, including a cold JVM start.
private const val DIRECTORY_LOCK_ATTEMPTS = 1 + 1_000 / TRUST_LOCK_DELAY_MS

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

private class TrustLease {
    var owner: dynamic = null
    var observed: dynamic = null
    var adopting = false
    var stage: String? = null
    var stageIdentity: dynamic = null
    var committed = false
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
    private val lockPath: String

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
        lockPath = "$trustPath.lock"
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
        withTrustLock { writeStore(it, updates) }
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

    // Stage inside the lock directory. A taken-over lease already owns that
    // generation file; opening it must not recreate a lost stage.
    private fun writeStore(lease: TrustLease, updates: List<ProjectTrustUpdate>) {
        val taken = lease.stage
        val name = taken ?: ProjectTrustStage.createName()
        val temp = paths.join(if (present(lease.owner)) lockPath else trustDir, name) as String
        val fd = if (taken != null) fs.openSync(temp, existingStageFlags()) else fs.openSync(temp, "wx", 384)
        try {
            try {
                if (present(lease.owner)) {
                    val opened = fs.fstatSync(fd)
                    if (taken == null) {
                        lease.stage = name
                        lease.stageIdentity = opened
                    }
                    check(sameFile(lease.stageIdentity, opened) && opened.size == 0) { "Trust store stage was replaced" }
                }
                ensureOwned(lease)
                if (taken == null && present(lease.owner)) {
                    val entries = fs.readdirSync(lockPath)
                    check(entries.length == 1 && entries[0] == name) { "Trust store lock was replaced" }
                }
                val store = loadStore()
                store.setMany(updates)
                val data = store.encode()
                require(data.encodeToByteArray().size <= TRUST_STORE_MAX_BYTES) { "Trust store exceeds the configured limit" }
                fs.writeFileSync(fd, data, "utf-8")
                if (jsTypeOf(fs.fsyncSync) == "function") fs.fsyncSync(fd)
            } finally {
                fs.closeSync(fd)
            }
            ensureOwned(lease)
            fs.renameSync(temp, trustPath)
            lease.committed = true
        } finally {
            if (!lease.committed && lease.owner == null) unlinkOwned(temp)
        }
    }

    private fun <T> withTrustLock(action: (TrustLease) -> T): T {
        var attempt = 1
        while (true) {
            val lease = TrustLease()
            val release = try {
                lockfile.lockSync(trustDir, lockOptions(lease))
            } catch (failure: dynamic) {
                val attempts = if (lease.observed != null) DIRECTORY_LOCK_ATTEMPTS else TRUST_LOCK_ATTEMPTS
                if (failure?.code != "ELOCKED" || attempt++ >= attempts) throw failure
                waitForLock(TRUST_LOCK_DELAY_MS)
                continue
            }
            check(jsTypeOf(release) == "function") { "Project trust lockfile.lockSync must return a release function" }
            try {
                // Injected in-memory locks have no directory. A real directory must
                // belong to the mkdir observed by this acquisition.
                if (lease.owner == null) {
                    check(lockStat() == null) { "Unrecognized trust store lock" }
                } else ensureOwned(lease)
                val result = action(lease)
                if (!lease.committed) ensureOwned(lease)
                return result
            } finally {
                try {
                    release()
                } catch (failure: dynamic) {
                    // The rename is the commit point. Do not invite a retry after it succeeded.
                    if (!lease.committed) throw failure
                }
            }
        }
    }

    private fun lockOptions(lease: TrustLease): dynamic {
        val options = json("realpath" to false, "lockfilePath" to lockPath)
        if (jsTypeOf(fs.rmdirSync) != "function" || jsTypeOf(fs.readdirSync) != "function") return options
        // proper-lockfile uses this port for stale takeover, failed acquisition and release.
        val wrapped = js("Object.assign")(js("Object.create(null)"), fs)
        wrapped.mkdirSync = { target: String ->
            if (lease.adopting && target == lockPath) takeOverStale(lease)
            else {
                fs.mkdirSync(target)
                val info = lockStat()
                check(info != null && info.isDirectory() == true) { "Trust store lock was replaced" }
                lease.owner = info
            }
        }
        wrapped.statSync = { target: String ->
            val info = fs.lstatSync(target, json("throwIfNoEntry" to false))
            if (info == null) {
                // proper-lockfile retries mkdir when the previous owner has just released.
                val gone = js("new Error('Trust store lock disappeared')")
                gone.code = "ENOENT"
                throw gone
            }
            check(info.isDirectory() == true) { "Trust store lock must be a directory" }
            if (lease.owner == null) lease.observed = info
            info
        }
        wrapped.utimesSync = { target: String, atime: dynamic, mtime: dynamic ->
            check(target == lockPath && lease.owner != null && sameDirectory(lease.owner)) {
                "Trust store lock was replaced"
            }
            fs.utimesSync(target, atime, mtime)
        }
        wrapped.rmdirSync = { target: String ->
            if (target == lockPath) {
                if (present(lease.owner)) releaseOwned(lease) else lease.adopting = true
            }
        }
        options["fs"] = wrapped
        return options
    }

    // proper-lockfile invokes rmdir then mkdir when a directory is stale.
    // Do not remove the observed directory. Adopt it on that second mkdir.
    private fun takeOverStale(lease: TrustLease) {
        val before = lease.observed ?: busyLock()
        if (!sameGeneration(before)) busyLock()
        val previous = try {
            eligibleResidue()
        } catch (failure: dynamic) {
            if (failure?.code == "ENOENT" || !sameGeneration(before)) busyLock()
            throw failure
        }
        if (!sameGeneration(before)) busyLock()
        try {
            if (previous != null) {
                // Elect one revoker even when concurrent unlinks can all succeed.
                val revoked = paths.join(lockPath, ProjectTrustStage.createName()) as String
                val path = paths.join(lockPath, previous.name)
                val current = fs.lstatSync(path, json("throwIfNoEntry" to false))
                if (!sameFile(previous.identity, current) || current.size != previous.identity.size) busyLock()
                try {
                    fs.renameSync(path, revoked)
                } catch (failure: dynamic) {
                    if (!sameGeneration(before)) busyLock()
                    throw failure
                }
                val moved = fs.lstatSync(revoked, json("throwIfNoEntry" to false))
                if (!sameDirectory(before) || moved == null || moved.isFile() != true) busyLock()
                if (!sameFile(previous.identity, moved) || moved.size != previous.identity.size) {
                    // A contender can replace a stale claim between lstat and rename.
                    if (previous.name != ProjectTrustStage.RESERVATION || moved.size != 0) busyLock()
                }
                fs.unlinkSync(revoked)
            }
            repeat(ProjectTrustStage.RESERVATION_ATTEMPTS) {
                if (!sameDirectory(before)) busyLock()
                if (reserveGeneration(lease, before)) return
                // The winner may have committed and stopped retrying rmdir while
                // our claim was present. Reuse only the same, now empty directory.
                if (!sameDirectory(before) || fs.readdirSync(lockPath).length != 0) busyLock()
            }
            busyLock()
        } catch (failure: dynamic) {
            if (failure?.code == "ENOENT") busyLock()
            throw failure
        }
    }

    private fun reserveGeneration(lease: TrustLease, before: dynamic): Boolean {
        val claim = paths.join(lockPath, ProjectTrustStage.RESERVATION) as String
        val fd = fs.openSync(claim, "wx", 384)
        val created = try {
            fs.fstatSync(fd)
        } finally {
            fs.closeSync(fd)
        }
        val stage = ProjectTrustStage.createName()
        val stagePath = paths.join(lockPath, stage) as String
        var transferred = false
        try {
            val entries = fs.readdirSync(lockPath)
            if (!sameDirectory(before) || entries.length != 1 || entries[0] != ProjectTrustStage.RESERVATION) return false
            val current = fs.lstatSync(claim, json("throwIfNoEntry" to false))
            if (!sameFile(created, current) || current.size != 0) return false
            fs.renameSync(claim, stagePath)
            transferred = true
        } catch (failure: dynamic) {
            if (failure?.code == "ENOENT" || failure?.code == "EINVAL" &&
                fs.lstatSync(claim, json("throwIfNoEntry" to false)) == null) return false
            throw failure
        } finally {
            if (!transferred) discardEmpty(claim, created)
        }
        val moved = fs.lstatSync(stagePath, json("throwIfNoEntry" to false))
        if (!sameDirectory(before)) return false
        if (!sameFile(created, moved) || moved.size != 0) {
            // Only the empty inode actually transferred to our unique name can be discarded.
            if (moved != null && moved.isFile() == true && moved.size == 0) discardEmpty(stagePath, moved)
            return false
        }
        // A losing contender can briefly place another reservation next to
        // our unique stage. Only the stage proves ownership after this rename.
        lease.owner = before
        lease.stage = stage
        lease.stageIdentity = moved
        lease.adopting = false
        return true
    }

    private fun discardEmpty(path: String, expected: dynamic) {
        val current = fs.lstatSync(path, json("throwIfNoEntry" to false))
        if (sameFile(expected, current) && current.size == 0 && lockStat()?.isDirectory() == true) {
            unlinkOwned(path)
        }
    }

    // Empty, one regular UUID stage, or one zero-byte crash reservation.
    private class Residue(val name: String, val identity: dynamic)

    private fun eligibleResidue(): Residue? {
        val entries = fs.readdirSync(lockPath)
        val count = entries.length as Int
        if (count == 0) return null
        check(count == 1) { "Unrecognized trust store lock contents" }
        val item = entries[0] as String
        val info = fs.lstatSync(paths.join(lockPath, item) as String, json("throwIfNoEntry" to false))
        if (info == null) busyLock()
        check(info.isFile() == true) { "Invalid trust store staging file" }
        check(ProjectTrustStage.canReclaim(item, (info.size as Number).toLong())) {
            "Unrecognized trust store lock contents"
        }
        return Residue(item, info)
    }

    private fun releaseOwned(lease: TrustLease) {
        if (lockStat()?.isDirectory() != true) return
        val stage = lease.stage
        if (stage != null) {
            val stagePath = paths.join(lockPath, stage) as String
            val info = fs.lstatSync(stagePath, json("throwIfNoEntry" to false))
            if (info == null) {
                if (!lease.committed) return
            } else {
                // A delayed exclusive open can land in a replacement directory.
                // Remove only the inode opened by this lease, never a successor.
                if (!sameFile(lease.stageIdentity, info)) return
                unlinkOwned(stagePath)
            }
        }
        // A losing contender may still be removing its own reservation.
        // Only retry rmdir on the same directory and never remove its contents.
        repeat(ProjectTrustStage.RELEASE_ATTEMPTS) { attempt ->
            if (!sameDirectory(lease.owner)) return
            try {
                fs.rmdirSync(lockPath)
                return
            } catch (failure: dynamic) {
                if (failure?.code == "ENOENT") return
                if (failure?.code != "ENOTEMPTY" && failure?.code != "EEXIST") throw failure
                if (attempt + 1 == ProjectTrustStage.RELEASE_ATTEMPTS) return
                waitForLock(ProjectTrustStage.RELEASE_DELAY_MS)
            }
        }
    }

    private fun lockStat(): dynamic = fs.lstatSync(lockPath, json("throwIfNoEntry" to false))

    private fun sameFile(identity: dynamic, current: dynamic): Boolean =
        identity != null && current != null && current.isFile() == true && current.dev == identity.dev &&
            current.ino == identity.ino && current.birthtimeMs == identity.birthtimeMs

    private fun sameDirectory(identity: dynamic, current: dynamic = lockStat()): Boolean =
        current != null && current.isDirectory() == true && current.dev == identity.dev &&
            current.ino == identity.ino && current.birthtimeMs == identity.birthtimeMs

    private fun sameGeneration(identity: dynamic): Boolean {
        val current = lockStat() ?: return false
        return sameDirectory(identity, current) && current.mtimeMs == identity.mtimeMs
    }

    private fun ensureOwned(lease: TrustLease) {
        if (lease.owner == null) return
        check(sameDirectory(lease.owner)) { "Trust store lock was replaced" }
        val stage = lease.stage
        if (stage != null) {
            val info = fs.lstatSync(paths.join(lockPath, stage) as String, json("throwIfNoEntry" to false))
            check(sameFile(lease.stageIdentity, info)) { "Trust store lock was replaced" }
        } else {
            check((fs.readdirSync(lockPath).length as Int) == 0) { "Trust store lock was replaced" }
        }
    }

    private fun existingStageFlags(): Int {
        val constants = fs.constants
        val write = constants?.O_WRONLY as? Int ?: 1
        val nofollow = constants?.O_NOFOLLOW as? Int ?: 0
        return write or nofollow
    }

    private fun busyLock(): Nothing {
        val busy = js("new Error('Trust store lock is busy')")
        busy.code = "EEXIST"
        throw busy
    }

    private fun unlinkOwned(path: String) {
        try {
            fs.unlinkSync(path)
        } catch (failure: dynamic) {
            if (failure?.code != "ENOENT") throw failure
        }
    }

    private fun waitForLock(delay: Int) {
        js("Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, delay)")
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
