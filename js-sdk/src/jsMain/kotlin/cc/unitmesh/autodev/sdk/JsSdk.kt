@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.sdk

/** One link root keeps exported SDK objects on the same Kotlin runtime. */
@JsExport
fun jsSdkVersion(): String = "4.0.0-SNAPSHOT"
