@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package cc.unitmesh.autodev.schema

import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.JsName
import kotlin.js.JsNumber
import kotlin.js.toJsNumber
import kotlin.js.toJsReference

@JsName("WeakMap")
private external class IdentityWeakMap<K : JsAny, V : JsAny> : JsAny {
    fun has(key: K): Boolean
    fun get(key: K): V?
    fun set(key: K, value: V): IdentityWeakMap<K, V>
}

private val identityIds = IdentityWeakMap<JsReference<Any>, JsNumber>()
private var nextIdentityId = 1

@OptIn(ExperimentalWasmJsInterop::class)
internal actual fun identityHash(value: Any): Int {
    val key = value.toJsReference()
    if (identityIds.has(key)) return identityIds.get(key)!!.toDouble().toInt()
    val id = nextIdentityId++
    identityIds.set(key, id.toJsNumber())
    return id
}
