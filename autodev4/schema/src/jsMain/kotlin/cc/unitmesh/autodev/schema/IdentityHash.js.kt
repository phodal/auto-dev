package cc.unitmesh.autodev.schema

private val identityIds = js("new WeakMap()")
private var nextIdentityId = 1

internal actual fun identityHash(value: Any): Int {
    val key = value.asDynamic()
    if (identityIds.has(key) as Boolean) return identityIds.get(key) as Int
    val id = nextIdentityId++
    identityIds.set(key, id)
    return id
}
