package cc.unitmesh.autodev.ai.provider

import kotlin.js.Json

/** Resolve the legacy opt-in per request. An explicit env, even empty, isolates the caller. */
internal fun Json.applyCacheRetentionDefault(options: dynamic) {
    if (this["cacheRetention"] != null) return
    val env = options?.env
    val value = if (env != null) env.PI_CACHE_RETENTION else js("globalThis.process")?.env?.PI_CACHE_RETENTION
    if (value === "long") this["cacheRetention"] = "long"
}
