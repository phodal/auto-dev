package cc.unitmesh.autodev.platform

data class RetentionPolicy(
    val eventTtlMillis: Long = 30L * 24 * 60 * 60 * 1000,
    val logTtlMillis: Long = 30L * 24 * 60 * 60 * 1000,
    val artifactTtlMillis: Long = 30L * 24 * 60 * 60 * 1000,
    val dryRun: Boolean = false,
    val enabled: Boolean = true,
    val cleanupIntervalMillis: Long = 60_000,
)
