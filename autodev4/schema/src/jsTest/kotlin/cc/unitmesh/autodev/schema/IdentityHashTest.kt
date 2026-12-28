package cc.unitmesh.autodev.schema

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertNotEquals

class IdentityHashTest {
    @Test
    fun equalJsonObjectsUseDifferentIdentityHashes() {
        val first = JsonObject(mapOf("v" to JsonPrimitive(1)))
        val second = JsonObject(mapOf("v" to JsonPrimitive(1)))
        assertNotEquals(identityHash(first), identityHash(second))
    }
}
