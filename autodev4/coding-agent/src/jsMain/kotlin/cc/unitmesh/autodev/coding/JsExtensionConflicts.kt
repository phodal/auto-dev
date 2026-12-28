package cc.unitmesh.autodev.coding

import kotlin.js.json

private fun items(value: dynamic): List<dynamic> =
    if (value == null || value.length == null) emptyList()
    else List(value.length as Int) { value[it] }

private fun mapKeys(map: dynamic): List<String> {
    if (map == null || jsTypeOf(map.keys) != "function") return emptyList()
    val keys = js("Array").from(map.keys())
    return List(keys.length as Int) { keys[it] as String }
}

private fun registeredNames(extension: dynamic): List<Pair<String, String>> {
    val names = mutableListOf<Pair<String, String>>()
    for (name in mapKeys(extension?.tools)) names.add("tool" to name)
    for (name in mapKeys(extension?.commands)) names.add("command" to name)
    for (name in mapKeys(extension?.flags)) names.add("flag" to name)
    return names
}

private fun omitReplaced(extensions: List<dynamic>): Pair<List<dynamic>, List<dynamic>> {
    val taken = mutableMapOf<String, dynamic>()
    for (extension in extensions) {
        if (extension?.replaceable == true) continue
        for ((kind, name) in registeredNames(extension)) taken["$kind:$name"] = extension
    }
    val kept = mutableListOf<dynamic>()
    val warnings = mutableListOf<dynamic>()
    for (extension in extensions) {
        if (extension?.replaceable != true) {
            kept.add(extension)
            continue
        }
        var hitKind: String? = null
        var hitName: String? = null
        var hitOwner: dynamic = null
        for ((kind, name) in registeredNames(extension)) {
            val owner = taken["$kind:$name"] ?: continue
            hitKind = kind
            hitName = name
            hitOwner = owner
            break
        }
        if (hitKind == null || hitName == null) {
            kept.add(extension)
            continue
        }
        val path = extension.path as? String ?: ""
        if (path.startsWith("builtin:")) {
            val registeredName = when (hitKind) {
                "command" -> "/$hitName"
                "flag" -> "--$hitName"
                else -> hitName
            }
            val builtinName = path.removePrefix("builtin:")
            val ownerPath = hitOwner.path
            warnings.add(json(
                "path" to path,
                "warning" to (
                    "Extension $ownerPath registers $hitKind `$registeredName`, so built-in extension " +
                        "`$builtinName` was not loaded. To use `$builtinName`, run `pi config` and make sure " +
                        "it is enabled under Built-in extensions, then disable or remove the existing extension. " +
                        "We recommend only having one or the other loaded at a time."
                    ),
            ))
        }
    }
    return kept to warnings
}

private fun detectConflicts(extensions: List<dynamic>): List<dynamic> {
    val conflicts = mutableListOf<dynamic>()
    val toolOwners = mutableMapOf<String, String>()
    val flagOwners = mutableMapOf<String, String>()
    for (extension in extensions) {
        val path = extension?.path as? String ?: continue
        for (toolName in mapKeys(extension.tools)) {
            val existing = toolOwners[toolName]
            if (existing != null && existing != path) {
                conflicts.add(json("path" to path, "error" to "Tool \"$toolName\" conflicts with $existing"))
            } else toolOwners[toolName] = path
        }
        for (flagName in mapKeys(extension.flags)) {
            val existing = flagOwners[flagName]
            if (existing != null && existing != path) {
                conflicts.add(json("path" to path, "error" to "Flag \"--$flagName\" conflicts with $existing"))
            } else flagOwners[flagName] = path
        }
    }
    return conflicts
}

private fun mergeWarnings(existing: dynamic, extra: List<dynamic>): dynamic {
    val merged = js("new Map()")
    for (warning in items(existing) + extra) {
        if (warning?.path != null) merged.set(warning.path, warning)
    }
    return js("Array").from(merged.values())
}

/** Omit replaced extensions, then report tool and flag conflicts. Commands may share names. */
internal fun checkExtensionConflicts(result: dynamic): dynamic {
    val omitted = omitReplaced(items(result?.extensions))
    val errors = items(result?.errors).toMutableList()
    errors.addAll(detectConflicts(omitted.first))
    return json(
        "extensions" to omitted.first.toTypedArray(),
        "errors" to errors.toTypedArray(),
        "warnings" to mergeWarnings(result?.warnings, omitted.second),
        "runtime" to result?.runtime,
    )
}
