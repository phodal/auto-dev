package cc.unitmesh.autodev.platform

import cc.unitmesh.autodev.host.EnvironmentCapabilities
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal val busyInputModes = setOf("steer", "steering", "follow_up", "follow-up", "cancel", "enqueue", "queued")

internal fun normalizeBusyMode(raw: String): String = when (raw.lowercase()) {
    "steer", "steering" -> "steer"
    "follow_up", "follow-up", "followup" -> "follow_up"
    "cancel" -> "cancel"
    "enqueue", "queued" -> "enqueue"
    else -> throw PlatformException(400, "Unknown delivery_mode $raw")
}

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
        historyRecovery = source.bool("history_recovery") == true,
        logicalRecovery = source.bool("logical_recovery") == true,
        liveRecovery = source.str("live_recovery")?.also { mode ->
            if (mode !in setOf("native_session", "semantic_continuation", "none")) {
                throw PlatformException(400, "Unsupported live_recovery $mode")
            }
        } ?: "none",
        sideEffectSafeRecovery = source.bool("side_effect_safe_recovery") == true,
        credentialEgress = source.bool("credential_egress") == true,
        networkIsolation = source.bool("network_isolation") == true,
    )
}

internal fun capabilitiesOf(machine: Record): EnvironmentCapabilities =
    if (machine.data.str("source_kind") == "byo") EnvironmentCapabilities.remote else EnvironmentCapabilities.local
