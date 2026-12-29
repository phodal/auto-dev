package cc.unitmesh.autodev.coding.cli

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

data class CliDiagnostic(val type: String, val message: String)

class CliArgs internal constructor(
    val options: JsonObject,
    val messages: List<String>,
    val fileArgs: List<String>,
    val unknownFlags: Map<String, JsonPrimitive>,
    val resumeFlags: List<String>,
    val diagnostics: List<CliDiagnostic>,
)

private val thinkingLevels = listOf("off", "minimal", "low", "medium", "high", "xhigh", "max")

fun isValidThinkingLevel(level: String): Boolean = level in thinkingLevels

fun normalizeSessionName(value: String): String? = value.trim(::isCliWhitespace).takeIf { it.isNotEmpty() }

private fun isCliWhitespace(char: Char): Boolean =
    char in '\u0009'..'\u000D' || char in '\u2000'..'\u200A' ||
        char in " \u00A0\u1680\u2028\u2029\u202F\u205F\u3000\uFEFF"

private val aliases = mapOf(
    "-h" to "--help", "-v" to "--version", "-c" to "--continue", "-r" to "--resume",
    "-n" to "--name", "-nt" to "--no-tools", "-nbt" to "--no-builtin-tools",
    "-t" to "--tools", "-xt" to "--exclude-tools", "-p" to "--print", "-e" to "--extension",
    "-ne" to "--no-extensions", "-ns" to "--no-skills", "-np" to "--no-prompt-templates",
    "-nc" to "--no-context-files", "-a" to "--approve", "-na" to "--no-approve",
)

private val switches = mapOf(
    "--help" to "help", "--version" to "version", "--continue" to "continue",
    "--resume" to "resume", "--no-session" to "noSession", "--no-tools" to "noTools",
    "--no-builtin-tools" to "noBuiltinTools", "--no-extensions" to "noExtensions",
    "--no-mcp" to "noMcp", "--no-skills" to "noSkills", "--no-prompt-templates" to "noPromptTemplates",
    "--no-themes" to "noThemes", "--no-context-files" to "noContextFiles",
    "--verbose" to "verbose", "--offline" to "offline",
)

private val scalarOptions = mapOf(
    "--provider" to "provider", "--model" to "model", "--api-key" to "apiKey",
    "--system-prompt" to "systemPrompt", "--session" to "session", "--session-id" to "sessionId",
    "--fork" to "fork", "--session-dir" to "sessionDir", "--export" to "export",
)

private val repeatedOptions = mapOf(
    "--append-system-prompt" to "appendSystemPrompt", "--extension" to "extensions",
    "--skill" to "skills", "--prompt-template" to "promptTemplates", "--theme" to "themes",
)

private val commaOptions = mapOf("--tools" to "tools", "--exclude-tools" to "excludeTools", "--models" to "models")

private val resumeOptions = repeatedOptions.keys + commaOptions.keys + setOf(
    "--no-tools", "--no-builtin-tools", "--no-extensions", "--no-mcp", "--no-skills",
    "--no-prompt-templates", "--no-themes", "--no-context-files", "--system-prompt", "--approve", "--no-approve",
)

private fun toolListError(tools: List<String>): String? {
    val modifiers = tools.filter { it.startsWith('+') || it.startsWith('-') }
    if (modifiers.isEmpty()) return null
    if (modifiers.size != tools.size) return "tool names cannot be mixed with +name or -name entries"
    return modifiers.firstOrNull { '*' in it }
        ?.let { "+name and -name entries take exact tool names, not patterns: $it" }
}

fun parseArgs(args: List<String>): CliArgs {
    val options = linkedMapOf<String, kotlinx.serialization.json.JsonElement>()
    val repeated = linkedMapOf<String, MutableList<JsonPrimitive>>()
    val messages = mutableListOf<String>()
    val files = mutableListOf<String>()
    val unknown = linkedMapOf<String, JsonPrimitive>()
    val resume = mutableListOf<String>()
    val diagnostics = mutableListOf<CliDiagnostic>()

    fun positional(value: String) {
        if (value.startsWith('@')) files.add(value.drop(1)) else messages.add(value)
    }

    fun error(message: String) {
        diagnostics.add(CliDiagnostic("error", message))
    }

    var index = 0
    while (index < args.size) {
        val start = index
        val arg = args[index++]
        val flag = aliases[arg] ?: arg
        val next = args.getOrNull(index)
        val plainNext = next?.takeUnless { it.startsWith('-') || it.startsWith('@') }
        when {
            arg == "--" -> {
                args.subList(index, args.size).forEach(::positional)
                break
            }
            flag in switches -> options[switches.getValue(flag)] = JsonPrimitive(true)
            flag == "--approve" || flag == "--no-approve" ->
                options["projectTrustOverride"] = JsonPrimitive(flag == "--approve")
            flag == "--mode" || flag == "--tui-mode" -> {
                val isTui = flag == "--tui-mode"
                val choices = if (isTui) listOf("regular", "fullscreen") else listOf("text", "json", "rpc")
                if (next == null || next.startsWith('-')) {
                    error(if (isTui) "--tui-mode requires regular or fullscreen" else "--mode requires text, json, or rpc")
                } else {
                    index++
                    if (next in choices) {
                        options[if (isTui) "tuiMode" else "mode"] = JsonPrimitive(next)
                    } else {
                        val label = if (isTui) "TUI mode" else "mode"
                        error("Invalid $label \"$next\". Valid values: ${choices.joinToString()}")
                    }
                }
            }
            flag == "--name" || flag == "--use-theme" -> {
                val isName = flag == "--name"
                if (next == null || (!isName && next.startsWith('-'))) {
                    error(if (isName) "--name requires a value" else "--use-theme requires a theme name")
                } else {
                    index++
                    options[if (isName) "name" else "useTheme"] = JsonPrimitive(next)
                }
            }
            next != null && flag in scalarOptions -> {
                index++
                options[scalarOptions.getValue(flag)] = JsonPrimitive(next)
            }
            next != null && flag in repeatedOptions -> {
                index++
                repeated.getOrPut(repeatedOptions.getValue(flag)) { mutableListOf() }.add(JsonPrimitive(next))
            }
            next != null && flag in commaOptions -> {
                index++
                val entries = next.split(',').map { it.trim(::isCliWhitespace) }.filter { it.isNotEmpty() }
                val problem = if (flag == "--tools") toolListError(entries) else null
                if (problem != null) error("$arg: $problem")
                else options[commaOptions.getValue(flag)] = JsonArray(entries.map { JsonPrimitive(it) })
            }
            flag == "--thinking" && next != null -> {
                index++
                if (isValidThinkingLevel(next)) {
                    options["thinking"] = JsonPrimitive(next)
                } else {
                    diagnostics.add(CliDiagnostic(
                        "warning", "Invalid thinking level \"$next\". Valid values: ${thinkingLevels.joinToString()}",
                    ))
                }
            }
            flag == "--print" -> {
                options["print"] = JsonPrimitive(true)
                if (plainNext != null || next?.startsWith("---") == true) messages.add(args[index++])
            }
            flag == "--list-models" -> {
                options["listModels"] = if (plainNext == null) JsonPrimitive(true) else JsonPrimitive(args[index++])
            }
            arg.startsWith("--") -> {
                val name = arg.drop(2)
                val equal = name.indexOf('=')
                if (equal >= 0) unknown[name.take(equal)] = JsonPrimitive(name.drop(equal + 1))
                else unknown[name] = if (plainNext == null) JsonPrimitive(true) else JsonPrimitive(args[index++])
            }
            arg.startsWith('-') -> error("Unknown option: $arg")
            else -> positional(arg)
        }
        if (flag in resumeOptions) resume.addAll(args.subList(start, index))
    }
    for ((name, values) in repeated) options[name] = JsonArray(values)
    return CliArgs(JsonObject(options), messages, files, unknown, resume, diagnostics)
}
