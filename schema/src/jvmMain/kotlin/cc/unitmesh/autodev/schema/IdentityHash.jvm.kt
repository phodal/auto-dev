package cc.unitmesh.autodev.schema

internal actual fun identityHash(value: Any): Int = System.identityHashCode(value)
