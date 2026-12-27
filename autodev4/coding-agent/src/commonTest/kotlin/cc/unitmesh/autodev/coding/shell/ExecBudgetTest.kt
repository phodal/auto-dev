package cc.unitmesh.autodev.coding.shell

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ExecBudgetTest {
    @Test fun capAppliesAcrossBothStreams() {
        val budget = ExecBudget(7)
        assertEquals(4, budget.take(4))
        assertEquals(3, budget.take(5))
        assertTrue(budget.truncated)
        assertEquals(0, budget.take(2))
    }

    @Test fun exactFitAndEmptyChunksNeverTriggerTermination() {
        val budget = ExecBudget(Int.MAX_VALUE)
        assertEquals(Int.MAX_VALUE, budget.take(Int.MAX_VALUE))
        assertEquals(0, budget.take(0))
        assertFalse(budget.truncated)
        assertEquals(0, budget.take(1))
        assertTrue(budget.truncated)
        assertFailsWith<IllegalArgumentException> { ExecBudget(-1) }
        assertFailsWith<IllegalArgumentException> { ExecOptions(maxBuffer = -1) }
        assertFailsWith<IllegalArgumentException> { budget.take(-1) }
    }
}
