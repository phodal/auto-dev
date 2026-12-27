package cc.unitmesh.autodev.codemode

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

class CodeModeToolTest {
    @Test fun formatKeepsMessageAlongsideDistinctStack() {
        val text = formatCodeModeResult(
            CodeModeResult(
                ok = false,
                output = emptyList(),
                error = CodeModeError("script", "boom", "Error: boom\n    at guest.js:1")
            )
        )
        assertContains(text, "boom")
        assertContains(text, "at guest.js:1")
    }

    @Test fun formatDoesNotDuplicateMessageAlreadyInStack() {
        val text = formatCodeModeResult(
            CodeModeResult(
                ok = false,
                output = emptyList(),
                error = CodeModeError("script", "boom", "boom\n    at guest.js:1")
            )
        )
        assertEquals("boom\n    at guest.js:1", text)
    }
}
