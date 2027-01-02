package cc.unitmesh.autodev.platform

import cc.unitmesh.autodev.host.EnvironmentCapabilities
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal val nextTurnModes = setOf("next_turn", "priority", "steer", "steering")
internal val busyInputModes = nextTurnModes + setOf("follow_up", "follow-up", "cancel", "enqueue", "queued")

/**
 * `next_turn` / `priority` mean next-turn priority delivery after the current turn ends.
 * They are not in-turn interruption. Legacy `steer` / `steering` parse to the same mode.
 */
internal fun normalizeBusyMode(raw: String): String = when (raw.lowercase()) {
    "next_turn", "priority", "steer", "steering" -> "next_turn"
    "follow_up", "follow-up", "followup" -> "follow_up"
    "cancel" -> "cancel"
    "enqueue", "queued" -> "enqueue"
    else -> throw PlatformException(400, "Unknown delivery_mode $raw")
}

internal fun isNextTurnMode(mode: String?): Boolean = mode != null && mode.lowercase() in nextTurnModes

internal fun EnvironmentCapabilities.toJson() = buildJsonObject {
    put("history_recovery", historyRecovery)
    put("logical_recovery", logicalRecovery)
    put("live_recovery", liveRecovery)
    put("side_effect_safe_recovery", sideEffectSafeRecovery)
    put("credential_egress", credentialEgress)
    put("network_isolation", networkIsolation)
}

internal fun parseRequiredCapabilities(source: JsonObject?): EnvironmentCapabilities {
    if (source == null) {
        return EnvironmentCapabilities(
            historyRecovery = false,
            logicalRecovery = false,
            liveRecovery = "none",
            sideEffectSafeRecovery = false,
        )
    }
    return EnvironmentCapabilities(
        historyRecovery = requiredBool(source, "history_recovery"),
        logicalRecovery = requiredBool(source, "logical_recovery"),
        liveRecovery = requiredLiveRecovery(source),
        sideEffectSafeRecovery = requiredBool(source, "side_effect_safe_recovery"),
        credentialEgress = requiredBool(source, "credential_egress"),
        networkIsolation = requiredBool(source, "network_isolation"),
    )
}

private fun requiredBool(source: JsonObject, key: String): Boolean {
    if (key !in source) return false
    val value = source[key] as? JsonPrimitive
        ?: throw PlatformException(400, "$key must be a boolean")
    if (value.isString) throw PlatformException(400, "$key must be a boolean")
    return value.booleanOrNull ?: throw PlatformException(400, "$key must be a boolean")
}

private fun requiredLiveRecovery(source: JsonObject): String {
    if ("live_recovery" !in source) return "none"
    val raw = source["live_recovery"] as? JsonPrimitive
        ?: throw PlatformException(400, "live_recovery must be a string")
    if (!raw.isString) throw PlatformException(400, "live_recovery must be a string")
    val mode = raw.content
    if (mode !in setOf("native_session", "semantic_continuation", "none")) {
        throw PlatformException(400, "Unsupported live_recovery $mode")
    }
    return mode
}

internal fun capabilitiesOf(machine: Record): EnvironmentCapabilities = when (machine.data.str("source_kind")) {
    "byo" -> EnvironmentCapabilities.remote
    "container" -> EnvironmentCapabilities(
        liveRecovery = "none",
        credentialEgress = machine.data.bool("credential_egress") == true,
        networkIsolation = machine.data.str("network") != "egress",
    )
    else -> EnvironmentCapabilities.local
}
