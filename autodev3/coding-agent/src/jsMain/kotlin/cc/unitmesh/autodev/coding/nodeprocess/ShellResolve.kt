package cc.unitmesh.autodev.coding.nodeprocess

import kotlin.js.json

internal const val SHELL_COMMAND_ENV_VAR = "PI_BASH_COMMAND"

internal class ShellLaunch(val shell: String, val args: Array<String>, val transport: String)

private const val WINDOWS_ENV_COMMAND_RUNNER =
    ": \"\${PI_BASH_COMMAND?the command was not passed in PI_BASH_COMMAND}\"; eval -- \"unset PI_BASH_COMMAND; \$PI_BASH_COMMAND\""

internal fun pathExists(host: dynamic, path: String): Boolean = try {
    host.fs.accessSync(path, host.fs.constants.F_OK)
    true
} catch (_: dynamic) {
    false
}

internal fun readShellConfig(value: dynamic): ShellLaunch {
    val shell = value?.shell as? String
    val raw = value?.args
    require(shell != null && raw != null) { "Invalid shell config" }
    val args = Array(raw.length as Int) { raw[it] as String }
    val transport = (value.commandTransport as? String) ?: "argv"
    require(transport == "argv" || transport == "stdin" || transport == "env") { "Invalid shell config" }
    return ShellLaunch(shell, args, transport)
}

internal fun shellConfigJson(launch: ShellLaunch): dynamic {
    val value: dynamic = json("shell" to launch.shell, "args" to launch.args)
    if (launch.transport != "argv") value.commandTransport = launch.transport
    return value
}

internal fun lookupShellConfig(host: dynamic, customShellPath: String?): dynamic =
    shellConfigJson(localShellLaunch(host, customShellPath))

internal fun cachedShellLookup(host: dynamic, resolve: (String?) -> dynamic): (String?) -> dynamic {
    if (host.process?.platform != "win32") return resolve
    var cached: dynamic = null
    return { custom ->
        val shell = cached?.shell as? String
        if (cached == null || shell == null || !pathExists(host, shell)) cached = resolve(custom)
        cached
    }
}

internal fun copyEnv(env: dynamic): dynamic = js("Object.assign({}, env)")

private fun localShellLaunch(host: dynamic, customShellPath: String?): ShellLaunch {
    if (!customShellPath.isNullOrEmpty()) {
        if (pathExists(host, customShellPath)) return bashShellLaunch(host, customShellPath)
        error("Custom shell path not found: $customShellPath (ENOENT)")
    }
    if (host.process?.platform == "win32") return windowsShellLaunch(host)
    if (pathExists(host, "/bin/bash")) return bashShellLaunch(host, "/bin/bash")
    val bashOnPath = findExecutableOnPath(host, "bash")
    if (bashOnPath != null) return bashShellLaunch(host, bashOnPath)
    return ShellLaunch("sh", arrayOf("-c"), "argv")
}

private fun bashShellLaunch(host: dynamic, shell: String): ShellLaunch {
    if (isLegacyWslBashPath(host, shell)) return ShellLaunch(shell, arrayOf("-s"), "stdin")
    if (host.process?.platform == "win32" && isWindowsBashPath(host, shell)) {
        return ShellLaunch(shell, arrayOf("-c", WINDOWS_ENV_COMMAND_RUNNER), "env")
    }
    return ShellLaunch(shell, arrayOf("-c"), "argv")
}

private fun windowsShellLaunch(host: dynamic): ShellLaunch {
    val paths = mutableListOf<String>()
    val env = host.process?.env
    val programFiles = env?.ProgramFiles as? String
    if (!programFiles.isNullOrEmpty()) paths.add("$programFiles\\Git\\bin\\bash.exe")
    val programFilesX86 = env["ProgramFiles(x86)"] as? String
    if (!programFilesX86.isNullOrEmpty()) paths.add("$programFilesX86\\Git\\bin\\bash.exe")
    for (path in paths) {
        if (pathExists(host, path)) return bashShellLaunch(host, path)
    }
    val gitBash = findGitBashOfGitOnPath(host)
    if (gitBash != null) return bashShellLaunch(host, gitBash)
    val bashOnPath = findExecutableOnPath(host, "bash.exe")
    if (bashOnPath != null) return bashShellLaunch(host, bashOnPath)
    error(
        "No bash shell found. Options:\n" +
            "  1. Install Git for Windows: https://git-scm.com/download/win\n" +
            "  2. Add your bash to PATH (Cygwin, MSYS2, etc.)\n" +
            "  3. Set shellPath in settings.json\n\n" +
            "Searched Git Bash in:\n${paths.joinToString("\n") { "  $it" }}\n" +
            "  the Git for Windows installation of git.exe on PATH"
    )
}

private fun isLegacyWslBashPath(host: dynamic, path: String): Boolean {
    val win32 = host.path.win32
    val normalized = (win32.normalize(path) as String).lowercase()
    val systemRoot = host.process?.env?.SystemRoot as? String
    if (!systemRoot.isNullOrEmpty()) {
        if (!systemRoot.matches(Regex("^[a-z]:[\\\\/]", RegexOption.IGNORE_CASE))) return false
        return listOf("System32", "Sysnative").any { directory ->
            normalized == (win32.join(systemRoot, directory, "bash.exe") as String).lowercase()
        }
    }
    return Regex("^[a-z]:\\\\windows\\\\(?:system32|sysnative)\\\\bash\\.exe$").matches(normalized)
}

private fun isWindowsBashPath(host: dynamic, path: String): Boolean {
    val win32 = host.path.win32
    val segments = (win32.normalize(path) as String).lowercase().split("\\").toMutableList()
    val name = segments.removeLast()
    return (name == "bash.exe" || name == "bash") && "windowsapps" !in segments
}

private fun findExecutableOnPath(host: dynamic, executable: String): String? {
    val spawnSync = host.spawnSync ?: return null
    return try {
        val windows = host.process?.platform == "win32"
        val result = if (windows) {
            spawnSync("where", arrayOf(executable), json("encoding" to "utf-8", "timeout" to 5000, "windowsHide" to true))
        } else {
            spawnSync("which", arrayOf(executable), json("encoding" to "utf-8", "timeout" to 5000))
        }
        if (result?.status != 0) return null
        val stdout = result.stdout as? String ?: return null
        val first = stdout.trim().split(Regex("\\r?\\n")).firstOrNull().orEmpty()
        if (first.isEmpty()) null
        else if (!windows || pathExists(host, first)) first
        else null
    } catch (_: dynamic) {
        null
    }
}

private fun findGitBashOfGitOnPath(host: dynamic): String? {
    val git = findExecutableOnPath(host, "git.exe") ?: return null
    val spawnSync = host.spawnSync ?: return null
    return try {
        val result = spawnSync(git, arrayOf("var", "GIT_SHELL_PATH"), json("encoding" to "utf-8", "timeout" to 5000, "windowsHide" to true))
        if (result?.status != 0) return null
        val win32 = host.path.win32
        val gitShell = win32.normalize((result.stdout as String).trim()) as String
        val suffix = win32.join("usr", "bin", "sh.exe") as String
        if (!gitShell.lowercase().endsWith("\\" + suffix.lowercase())) return null
        val bash = win32.join(gitShell.dropLast(suffix.length), "bin", "bash.exe") as String
        if (pathExists(host, bash)) bash else null
    } catch (_: dynamic) {
        null
    }
}

internal fun localShellEnvironment(host: dynamic): dynamic {
    val env: dynamic = json()
    for (name in listOf("PATH", "LANG", "LC_ALL", "LC_CTYPE", "TMPDIR", "TZ")) {
        val value = host.process.env[name]
        if (value != null) env[name] = value
    }
    return env
}
