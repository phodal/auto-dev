package cc.unitmesh.autodev.cli

import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CheckArgumentsTest {
    @Test
    fun `parses run with the required authorization`() {
        val arguments = CheckArguments(
            listOf(
                "checks", "run", "--allow-shell", "--session", "S1", "--request-id", "R1", "--file", "checks/demo.mjs",
            )
        )
        assertTrue(arguments.run)
        assertFalse(arguments.json)
        assertEquals("S1", arguments.session)
        assertEquals("R1", arguments.requestId)
        assertEquals("checks/demo.mjs", arguments.file)
        assertEquals(Path.of("."), arguments.workspace)
        assertEquals(Path.of(System.getProperty("user.home"), ".autodev3", "sessions"), arguments.home)
    }

    @Test
    fun `parses json and relative paths without resolving them`() {
        val arguments = CheckArguments(
            listOf(
                "checks", "run", "--allow-shell", "--session", "S1", "--request-id", "R1", "--file", "checks/demo.mjs",
                "--workspace", "work/demo", "--state-dir", "state/sessions", "--json",
            )
        )
        assertTrue(arguments.json)
        assertEquals(Path.of("work/demo"), arguments.workspace)
        assertEquals(Path.of("state/sessions"), arguments.home)
        assertEquals("checks/demo.mjs", arguments.file)
    }

    @Test
    fun `checks show and evidence show are aliases`() {
        val checks = CheckArguments(listOf("checks", "show", "--session", "S1", "--json"))
        val evidence = CheckArguments(listOf("evidence", "show", "--session", "S1", "--json"))
        for (arguments in listOf(checks, evidence)) {
            assertFalse(arguments.run)
            assertTrue(arguments.json)
            assertEquals("S1", arguments.session)
            assertNull(arguments.requestId)
            assertNull(arguments.file)
            assertEquals(Path.of("."), arguments.workspace)
        }
    }

    @Test
    fun `rejects run without the shell authorization`() {
        assertInvalid("checks", "run", "--session", "S1", "--request-id", "R1", "--file", "checks/demo.mjs")
    }

    @Test
    fun `rejects run without the required values`() {
        assertInvalid("checks", "run", "--allow-shell", "--request-id", "R1", "--file", "checks/demo.mjs")
        assertInvalid("checks", "run", "--allow-shell", "--session", "S1", "--file", "checks/demo.mjs")
        assertInvalid("checks", "run", "--allow-shell", "--session", "S1", "--request-id", "R1")
        assertInvalid("checks", "run", "--allow-shell", "--session", "S1", "--request-id", "R1", "--file", "")
    }

    @Test
    fun `rejects show with run only options`() {
        assertInvalid("checks", "show", "--session", "S1", "--request-id", "R1")
        assertInvalid("checks", "show", "--session", "S1", "--file", "checks/demo.mjs")
        assertInvalid("checks", "show", "--session", "S1", "--allow-shell")
        assertInvalid("evidence", "show", "--session", "S1", "--allow-shell")
    }

    @Test
    fun `rejects show without a session`() {
        assertInvalid("checks", "show", "--json")
        assertInvalid("evidence", "show", "--workspace", "work/demo")
    }

    @Test
    fun `rejects repeated options`() {
        assertInvalid(
            "checks", "run", "--allow-shell", "--allow-shell", "--session", "S1", "--request-id", "R1",
            "--file", "checks/demo.mjs",
        )
        assertInvalid(
            "checks", "run", "--allow-shell", "--session", "S1", "--session", "S2", "--request-id", "R1",
            "--file", "checks/demo.mjs",
        )
        assertInvalid(
            "checks", "run", "--allow-shell", "--session", "S1", "--request-id", "R1", "--file", "a.mjs",
            "--file", "b.mjs",
        )
        assertInvalid("checks", "show", "--session", "S1", "--json", "--json")
        assertInvalid("checks", "show", "--session", "S1", "--workspace", "a", "--workspace", "b")
    }

    @Test
    fun `rejects empty values`() {
        assertInvalid("checks", "show", "--session", "")
        assertInvalid("checks", "show", "--session", " ")
        assertInvalid("checks", "show", "--session", "S1", "--workspace", "")
        assertInvalid("checks", "show", "--session", "S1", "--state-dir", "")
        assertInvalid("checks", "show", "--session")
    }

    @Test
    fun `rejects unknown options positional arguments and other commands`() {
        assertInvalid("checks", "show", "--session", "S1", "extra")
        assertInvalid("checks", "show", "--session", "S1", "--env-file", "config.toml")
        assertInvalid("checks", "--session", "S1")
        assertInvalid("show", "--session", "S1")
        assertInvalid("checks", "list", "--session", "S1")
        assertInvalid("checks")
        assertInvalid()
    }

    private fun assertInvalid(vararg args: String) {
        assertFailsWith<IllegalArgumentException> { CheckArguments(args.toList()) }
    }
}
