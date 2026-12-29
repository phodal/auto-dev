package cc.unitmesh.autodev.cli

import java.nio.file.Path

/** Offline check commands never read the model configuration or prompt stream. */
internal class CheckArguments(args: List<String>) {
    private val flags = mutableSetOf<String>()
    private val values = mutableMapOf<String, String>()
    val run: Boolean
    val json get() = "--json" in flags
    val session: String
    val workspace: Path get() = Path.of(values["--workspace"] ?: ".")
    val home: Path get() = values["--state-dir"]?.let { Path.of(it) }
        ?: Path.of(System.getProperty("user.home"), ".autodev3", "sessions")
    val requestId: String? get() = values["--request-id"]
    val file: String? get() = values["--file"]

    init {
        run = when (args.take(2)) {
            listOf("checks", "run") -> true
            listOf("checks", "show"), listOf("evidence", "show") -> false
            else -> throw IllegalArgumentException(label("invalidOption"))
        }
        val rest = args.drop(2)
        var index = 0
        while (index < rest.size) {
            val key = rest[index++]
            when (key) {
                "--session", "--request-id", "--file", "--workspace", "--state-dir" -> {
                    val value = rest.getOrNull(index++)
                    require(!value.isNullOrBlank() && !value.startsWith("--")) { label("invalidOption") }
                    require(key !in values) { label("invalidOption") }
                    values[key] = value
                }
                "--allow-shell", "--json" -> require(flags.add(key)) { label("invalidOption") }
                else -> throw IllegalArgumentException(label("invalidOption"))
            }
        }
        require("--session" in values) { label("invalidOption") }
        require(run == ("--allow-shell" in flags) && run == (file != null) && run == (requestId != null)) {
            label("checkUsage")
        }
        session = values.getValue("--session")
    }
}
