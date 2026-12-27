package cc.unitmesh.autodev.coding

import kotlin.js.json

/** Resolve extension commands the same way Pi's runner assigns invocation names. */
internal class JsExtensionCommands(
    private val extensions: Array<dynamic>,
    private val guard: () -> Unit,
) {

    fun getCommand(name: String): dynamic {
        guard()
        return resolve().firstOrNull { it.invocationName == name } ?: undefined
    }

    fun getRegisteredCommands(): Array<dynamic> {
        guard()
        return resolve()
    }

    fun getCommandDiagnostics(): dynamic {
        guard()
        return js("[]")
    }

    private fun resolve(): Array<dynamic> {
        val commands = mutableListOf<dynamic>()
        val counts = mutableMapOf<String, Int>()
        for (extension in extensions) {
            for (command in commandValues(extension?.commands)) {
                commands.add(command)
                val name = command.name as String
                counts[name] = (counts[name] ?: 0) + 1
            }
        }
        val seen = mutableMapOf<String, Int>()
        val taken = mutableSetOf<String>()
        return commands.map { command ->
            val name = command.name as String
            val occurrence = (seen[name] ?: 0) + 1
            seen[name] = occurrence
            var invocationName = if ((counts[name] ?: 0) > 1) "$name:$occurrence" else name
            // A unique name such as "shared:1" can collide with a generated suffix.
            if (invocationName in taken) {
                var suffix = occurrence
                do {
                    suffix++
                    invocationName = "$name:$suffix"
                } while (invocationName in taken)
            }
            taken.add(invocationName)
            js("Object").assign(json(), command, json("invocationName" to invocationName))
        }.toTypedArray()
    }
}

private fun commandValues(commands: dynamic): Array<dynamic> {
    if (commands == null || jsTypeOf(commands.entries) != "function") return emptyArray()
    return js("Array").from(commands.entries()).unsafeCast<Array<dynamic>>().map { entry ->
        js("Object").assign(json(), entry[1], json("name" to entry[0]))
    }.toTypedArray()
}
