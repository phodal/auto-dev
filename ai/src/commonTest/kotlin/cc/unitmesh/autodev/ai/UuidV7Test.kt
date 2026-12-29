package cc.unitmesh.autodev.ai

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class UuidV7Test {
    @Test
    fun ordinaryIdsStayOrderedAcrossRollbackAndFollowers() {
        val generator = UuidV7Generator()
        fun next(now: Long, follower: Long? = null) = generator.generate(follower, now, ByteArray(16))

        val first = next(100)
        val follower = next(100, 200)
        val ordinary = listOf(first, next(100), next(99), next(101))
        assertEquals(ordinary.sorted(), ordinary)
        assertEquals(ordinary.size, ordinary.toSet().size)
        assertEquals(listOf(100L, 100L, 100L, 101L), ordinary.map(::timestamp))
        assertEquals(200L, timestamp(follower))
        assertTrue(next(101, 200) > follower)

        val pattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
        assertTrue((ordinary + follower).all(pattern::matches))
    }

    @Test
    fun followerBoundsAndFreshTail() {
        val generator = UuidV7Generator()
        val first = generator.generate(0, 100, ByteArray(16) { 1 })
        val second = generator.generate(MAX_UUID_V7_TIMESTAMP, 100, ByteArray(16) { 2 })
        assertEquals(0L, timestamp(first))
        assertEquals(MAX_UUID_V7_TIMESTAMP, timestamp(second))
        assertEquals("01010101", first.takeLast(8))
        assertEquals("02020202", second.takeLast(8))
        assertFailsWith<IllegalArgumentException> { uuidv7(-1) }
        assertFailsWith<IllegalArgumentException> { uuidv7(MAX_UUID_V7_TIMESTAMP + 1) }
    }

    private fun timestamp(id: String): Long = id.replace("-", "").take(12).toLong(16)
}
