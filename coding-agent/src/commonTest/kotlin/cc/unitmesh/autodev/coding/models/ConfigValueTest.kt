package cc.unitmesh.autodev.coding.models

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConfigValueTest {
    @Test
    fun literalsTemplatesAndEscapesResolveFromInjectedEnvironment() {
        val env = mutableMapOf("TEST_CONFIG_LEFT" to "left", "TEST_CONFIG_RIGHT" to "right")
        val resolver = ConfigValueResolver(environment = { env[it] })
        assertEquals("literal-key", resolver.resolveConfigValue("literal-key"))
        assertEquals("left", resolver.resolveConfigValue("\$TEST_CONFIG_LEFT"))
        assertEquals("left_right", resolver.resolveConfigValue("\${TEST_CONFIG_LEFT}_\$TEST_CONFIG_RIGHT"))
        assertEquals("\$TEST_CONFIG_LEFT", resolver.resolveConfigValue("\$\$TEST_CONFIG_LEFT"))
        assertEquals("!literal-right", resolver.resolveConfigValue("\$!literal-\$TEST_CONFIG_RIGHT"))
        assertEquals("TEST_CONFIG_LEFT", resolver.resolveConfigValue("TEST_CONFIG_LEFT"))
        assertEquals("", resolver.resolveConfigValue(""))
        assertEquals("\$\$", resolver.resolveConfigValue("\$\$\$\$"))
        assertEquals("left-right", resolver.resolveConfigValue("\$TEST_CONFIG_LEFT-\$TEST_CONFIG_RIGHT"))
        assertEquals("left_right", resolver.resolveConfigValue("\${TEST_CONFIG_LEFT}_\${TEST_CONFIG_RIGHT}"))
        val extra = ConfigValueResolver(environment = { name ->
            when (name) {
                "_UNDER" -> "_ok"
                "A1B" -> "A1"
                else -> env[name]
            }
        })
        assertEquals("_ok", extra.resolveConfigValue("\${_UNDER}"))
        assertEquals("A1", extra.resolveConfigValue("\$A1B"))
        assertEquals("A1x", extra.resolveConfigValue("\${A1B}x"))
    }

    @Test
    fun scopedEnvironmentWinsOverHostFallbackAndEmptyValuesFallThrough() {
        val resolver = ConfigValueResolver(environment = { name ->
            if (name == "TEST_CONFIG_SCOPED") "process" else null
        })
        assertEquals(
            "credential",
            resolver.resolveConfigValue("\$TEST_CONFIG_SCOPED", mapOf("TEST_CONFIG_SCOPED" to "credential")),
        )
        assertEquals(
            "process",
            resolver.resolveConfigValue("\$TEST_CONFIG_SCOPED", mapOf("TEST_CONFIG_SCOPED" to "")),
        )
        assertEquals("process", resolver.resolveConfigValue("\$TEST_CONFIG_SCOPED"))
        assertEquals(
            "process",
            resolver.resolveConfigValue("\$TEST_CONFIG_SCOPED", mapOf("OTHER" to "credential")),
        )
    }

    @Test
    fun missingEnvironmentMakesTheWholeTemplateUnresolved() {
        val resolver = ConfigValueResolver(environment = { name ->
            if (name == "PRESENT") "ok" else null
        })
        assertNull(resolver.resolveConfigValue("\$MISSING"))
        assertNull(resolver.resolveConfigValue("\$PRESENT-\$MISSING"))
        assertEquals(listOf("MISSING"), resolver.getMissingConfigValueEnvVarNames("\$PRESENT-\$MISSING"))
        assertFalse(resolver.isConfigValueConfigured("\$MISSING"))
        assertTrue(resolver.isConfigValueConfigured("\$PRESENT"))
        assertTrue(resolver.isConfigValueConfigured("literal-key"))
        assertEquals("PRESENT", resolver.getConfigValueEnvVarName("\$PRESENT"))
        assertEquals("PRESENT", resolver.getConfigValueEnvVarName("\${PRESENT}"))
        assertNull(resolver.getConfigValueEnvVarName("prefix-\$PRESENT"))
        assertNull(resolver.getConfigValueEnvVarName("!echo PRESENT"))
        assertEquals(listOf("PRESENT", "OTHER"), resolver.getConfigValueEnvVarNames("\$PRESENT-\$OTHER-\$PRESENT"))
        assertEquals(
            listOf("MISSING"),
            resolver.getMissingConfigValueEnvVarNames("\$MISSING", mapOf("MISSING" to "")),
        )
    }

    @Test
    fun invalidOrUnclosedTemplatesStayLiteral() {
        val resolver = ConfigValueResolver()
        assertEquals("\${FOO-BAR}", resolver.resolveConfigValue("\${FOO-BAR}"))
        assertEquals("\${FOO", resolver.resolveConfigValue("\${FOO"))
        assertEquals("\$1FOO", resolver.resolveConfigValue("\$1FOO"))
        assertEquals("cost\$", resolver.resolveConfigValue("cost\$"))
        assertEquals("\${}", resolver.resolveConfigValue("\${}"))
        assertEquals("\${1FOO}", resolver.resolveConfigValue("\${1FOO}"))
        assertEquals("\${FOO BAR}", resolver.resolveConfigValue("\${FOO BAR}"))
        assertEquals("\${FOO\$BAR}", resolver.resolveConfigValue("\${FOO\$BAR}"))
        assertEquals("\${", resolver.resolveConfigValue("\${"))
        assertEquals("\$", resolver.resolveConfigValue("\$"))
        assertEquals("!echo FOO", resolver.resolveConfigValue("\$!echo FOO"))
        assertTrue(resolver.getConfigValueEnvVarNames("\${FOO-BAR}").isEmpty())
        assertTrue(resolver.getConfigValueEnvVarNames("\${FOO\$BAR}").isEmpty())
        assertTrue(resolver.getConfigValueEnvVarNames("\${FOO").isEmpty())
        assertEquals(listOf("BAR"), resolver.getConfigValueEnvVarNames("\${FOO-BAR}-\$BAR"))
    }

    @Test
    fun environmentValuesAreNotCached() {
        val env = mutableMapOf("TEST_CONFIG_DYNAMIC" to "first")
        val resolver = ConfigValueResolver(environment = { env[it] })
        assertEquals("first", resolver.resolveConfigValue("\$TEST_CONFIG_DYNAMIC"))
        env["TEST_CONFIG_DYNAMIC"] = "second"
        assertEquals("second", resolver.resolveConfigValue("\$TEST_CONFIG_DYNAMIC"))
    }

    @Test
    fun commandsUseExplicitExecuteTrimStdoutAndKeepInnerNewlines() {
        val seen = mutableListOf<String>()
        val resolver = ConfigValueResolver(execute = { command ->
            seen.add(command)
            when (command) {
                "echo '  spaced-key  '" -> "  spaced-key  \n"
                "printf 'line1\\nline2'" -> "line1\nline2\n"
                "echo 'hello world' | tr ' ' '-'" -> "hello-world\n"
                else -> null
            }
        })
        assertTrue(resolver.allowsCommands)
        assertTrue(resolver.isCommandConfigValue("!echo '  spaced-key  '"))
        assertEquals("spaced-key", resolver.resolveConfigValue("!echo '  spaced-key  '"))
        assertEquals("line1\nline2", resolver.resolveConfigValue("!printf 'line1\\nline2'"))
        assertEquals("hello-world", resolver.resolveConfigValue("!echo 'hello world' | tr ' ' '-'"))
        assertEquals(
            listOf("echo '  spaced-key  '", "printf 'line1\\nline2'", "echo 'hello world' | tr ' ' '-'"),
            seen,
        )
        assertTrue(resolver.getConfigValueEnvVarNames("!echo \$TEST_CONFIG_LEFT").isEmpty())
        assertTrue(resolver.isConfigValueConfigured("!echo key"))
        assertTrue(resolver.isConfigValueConfigured("!xxx"))
    }

    @Test
    fun failedEmptyOrThrowingCommandsResolveToUndefined() {
        val resolver = ConfigValueResolver(execute = { command ->
            when (command) {
                "exit 1" -> null
                "echo hidden-token" -> null
                "nonexistent-command-12345" -> throw IllegalStateException("missing")
                "printf ''" -> "   \n"
                else -> "ok"
            }
        })
        assertNull(resolver.resolveConfigValue("!exit 1"))
        assertNull(resolver.resolveConfigValue("!nonexistent-command-12345"))
        assertNull(resolver.resolveConfigValue("!printf ''"))
        val error = assertFailsWith<IllegalStateException> {
            resolver.resolveConfigValueOrThrow("!echo hidden-token", "API key")
        }
        assertEquals("Failed to resolve API key from shell command", error.message)
        assertFalse(error.message!!.contains("echo hidden-token"))
        val headerError = assertFailsWith<IllegalStateException> {
            resolver.resolveHeadersOrThrow(mapOf("X-Cmd" to "!exit 1"), "provider \"demo\"")
        }
        assertEquals(
            "Failed to resolve provider \"demo\" header \"X-Cmd\" from shell command",
            headerError.message,
        )
    }

    @Test
    fun commandsStayDisabledUntilExecuteIsProvided() {
        val resolver = ConfigValueResolver()
        assertFalse(resolver.allowsCommands)
        assertNull(resolver.resolveConfigValue("!echo key"))
        assertFalse(resolver.isConfigValueConfigured("!xxx"))
        assertFalse(resolver.isConfigValueConfigured("!echo key"))
        val error = assertFailsWith<IllegalStateException> {
            resolver.resolveConfigValueOrThrow("!echo key", "API key")
        }
        assertEquals("Failed to resolve API key from shell command", error.message)
        assertFalse(error.message!!.contains("echo key"))
        val authorized = ConfigValueResolver(execute = { "ok" })
        assertTrue(authorized.isConfigValueConfigured("!xxx"))
        assertTrue(authorized.isConfigValueConfigured("!echo key"))
        assertFalse(resolver.isConfigValueConfigured("!xxx"))
    }

    @Test
    fun successfulAndFailedCommandsCacheUntilClearedOnTheSameInstance() {
        var runs = 0
        val resolver = ConfigValueResolver(execute = { command ->
            runs++
            if (command.startsWith("fail")) null else "value-$runs"
        })
        val other = ConfigValueResolver(execute = { "other" })
        assertEquals("value-1", resolver.resolveConfigValue("!ok"))
        assertEquals("value-1", resolver.resolveConfigValue("!ok"))
        assertEquals(1, runs)
        assertEquals("other", other.resolveConfigValue("!ok"))
        resolver.clearConfigValueCache()
        assertEquals("value-2", resolver.resolveConfigValue("!ok"))
        assertEquals(2, runs)
        assertNull(resolver.resolveConfigValue("!fail"))
        assertNull(resolver.resolveConfigValue("!fail"))
        assertEquals(3, runs)
        resolver.clearConfigValueCacheEntry("!fail")
        assertNull(resolver.resolveConfigValue("!fail"))
        assertEquals(4, runs)
    }

    @Test
    fun uncachedResolutionRunsTheCommandOnEveryCall() {
        var runs = 0
        val resolver = ConfigValueResolver(execute = {
            runs++
            "value"
        })
        assertEquals("value", resolver.resolveConfigValueUncached("!cmd"))
        assertEquals("value", resolver.resolveConfigValueUncached("!cmd"))
        assertEquals(2, runs)
        assertEquals("value", resolver.resolveConfigValue("!cmd"))
        assertEquals("value", resolver.resolveConfigValue("!cmd"))
        assertEquals(3, runs)
    }

    @Test
    fun orThrowReportsMissingEnvironmentAndHeadersFollowTheSameRules() {
        val resolver = ConfigValueResolver(
            environment = { name -> if (name == "TOKEN") "secret" else null },
            execute = { command -> if (command == "echo header") "  hdr  " else null },
        )
        assertEquals("secret", resolver.resolveConfigValueOrThrow("\$TOKEN", "API key"))
        val missing = assertFailsWith<IllegalStateException> {
            resolver.resolveConfigValueOrThrow("\$ABSENT", "API key")
        }
        assertEquals("Failed to resolve API key from environment variable: ABSENT", missing.message)
        val both = assertFailsWith<IllegalStateException> {
            resolver.resolveConfigValueOrThrow("\$ABSENT-\$GONE", "API key")
        }
        assertEquals("Failed to resolve API key from environment variables: ABSENT, GONE", both.message)
        val unresolvedLiteral = assertFailsWith<IllegalStateException> {
            ConfigValueResolver(environment = { "" }).resolveConfigValueOrThrow("\$EMPTY", "API key")
        }
        assertEquals("Failed to resolve API key from environment variable: EMPTY", unresolvedLiteral.message)
        assertEquals(
            mapOf("X-Token" to "secret", "X-Cmd" to "hdr"),
            resolver.resolveHeaders(mapOf("X-Token" to "\$TOKEN", "X-Cmd" to "!echo header", "X-Skip" to "\$ABSENT")),
        )
        val headerError = assertFailsWith<IllegalStateException> {
            resolver.resolveHeadersOrThrow(mapOf("X-Skip" to "\$ABSENT"), "provider \"demo\"")
        }
        assertEquals(
            "Failed to resolve provider \"demo\" header \"X-Skip\" from environment variable: ABSENT",
            headerError.message,
        )
        assertNull(resolver.resolveHeaders(null))
        assertNull(resolver.resolveHeaders(emptyMap()))
        assertNull(resolver.resolveHeaders(mapOf("X-Skip" to "\$ABSENT")))
    }

    @Test
    fun longTemplatesResolveWithoutQuadraticBraceOrEscapeWork() {
        val resolver = ConfigValueResolver(environment = { name ->
            if (name.startsWith("LONG_ENV_")) "v${name.removePrefix("LONG_ENV_")}" else null
        })
        val escaped = "\$\$".repeat(20_000)
        assertEquals("\$".repeat(20_000), resolver.resolveConfigValue(escaped))
        val unclosed = "\${UNCLOSED".repeat(8_000)
        assertEquals(unclosed, resolver.resolveConfigValue(unclosed))
        assertTrue(resolver.getConfigValueEnvVarNames(unclosed).isEmpty())
        val mixedUnclosed = "prefix-" + "\${NO_END".repeat(4_000) + "-\$LONG_ENV_1"
        assertEquals("prefix-" + "\${NO_END".repeat(4_000) + "-v1", resolver.resolveConfigValue(mixedUnclosed))
        val names = (0 until 3_000).map { "LONG_ENV_$it" }
        val template = names.joinToString(separator = "-") { "\$$it" }
        val expected = (0 until 3_000).joinToString(separator = "-") { "v$it" }
        assertEquals(expected, resolver.resolveConfigValue(template))
        assertEquals(names, resolver.getConfigValueEnvVarNames(template + "-\$LONG_ENV_0"))
        val braced = names.joinToString(separator = "") { "\${$it}" }
        assertEquals((0 until 3_000).joinToString(separator = "") { "v$it" }, resolver.resolveConfigValue(braced))
        val closedThenLiteral = "\${LONG_ENV_1}" + "\${STILL_OPEN".repeat(2_000)
        assertEquals("v1" + "\${STILL_OPEN".repeat(2_000), resolver.resolveConfigValue(closedThenLiteral))
    }
}
