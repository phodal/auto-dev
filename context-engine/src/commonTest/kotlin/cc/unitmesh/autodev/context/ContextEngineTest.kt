package cc.unitmesh.autodev.context

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ContextEngineTest {
    private val files = listOf(
        SourceFile("pay.rs", "pub fn retry_payment() -> u8 { 2 }"),
        SourceFile("charge.rs", "pub fn charge() -> u8 { retry_payment() }"),
        SourceFile("tests/pay.rs", "fn test_retry_payment() { assert_eq!(retry_payment(), 2); }"),
        SourceFile("README.md", "# Payment guide\nAlways call retry_payment.\n" + "padding\n".repeat(50) + "quorum_recovery lives here\n"),
        SourceFile("limit.go", "if len(token) > 32<<10 { return errTooLarge }"),
    )

    private fun engine(
        memory: MemoryStore = InMemoryMemoryStore(),
        history: GitHistory = GitHistory { emptyList() },
    ) = ContextEngine(
        workspace = object : ContextWorkspace {
            override fun files() = files
            override fun head() = "abc123"
        },
        history = history,
        memory = memory,
        workspaceName = "pay",
    )

    @Test
    fun memoraQueryKeepsHanUnigramsAndPorterStems() {
        val query = memoraQuery("浏览器里查看 installed executables")
        assertTrue("浏" in query, query.toString())
        assertTrue("浏览" in query, query.toString())
        assertTrue("览" !in query, query.toString())
        assertEquals(listOf("整", "整理", "理项", "项目"), memoraTokens("整理项目"))
        assertTrue("execut" in query, query.toString())
        assertTrue("的" !in query, query.toString())
        assertEquals("assembl", porter("assembled"))
        assertEquals("discov", porter("discovering"))
    }

    @Test
    fun javascriptClassAndMethodAreIndexed() {
        val symbols = extractSymbols(
            "pay.js",
            listOf(
                "class PaymentProcessor {",
                "  process() {",
                "    return 1;",
                "  }",
                "}",
            ),
        )
        assertTrue(symbols.any { it.name == "PaymentProcessor" && it.kind == "type" }, symbols.toString())
        assertTrue(symbols.any { it.name == "PaymentProcessor::process" }, symbols.toString())
        val split = extractSymbols(
            "pay.js",
            listOf("class PaymentProcessor", "{", "  static create() {", "    return 1;", "  }", "}"),
        )
        assertTrue(split.any { it.name == "PaymentProcessor::create" }, split.toString())
        val arrows = extractSymbols(
            "pay.js",
            listOf("const identity = x => x", "function unrelated() {", "  return 1;", "}"),
        )
        assertEquals(1, arrows.single { it.name == "identity" }.end)
        val nested = extractSymbols(
            "pay.js",
            listOf(
                "function welcome() {",
                "  button.onclick = async (e) => {",
                "    return 1;",
                "  };",
                "}",
                "home.onclick = () => welcome();",
                "home.onclick = back.onclick = () => welcome();",
            ),
        )
        assertTrue(nested.any { it.name == "welcome" }, nested.toString())
        assertTrue(nested.any { it.name == "onclick" && it.start == 6 }, nested.toString())
        assertTrue(nested.none { it.name == "onclick" && it.start == 2 }, nested.toString())
        assertTrue(nested.none { it.name == "onclick" && it.start == 7 }, nested.toString())
        val table = extractSymbols(
            "schema.sql",
            listOf("CREATE TABLE t (", "  marker TEXT DEFAULT ';',", "  value INTEGER", ");"),
        )
        assertEquals(4, table.single { it.name == "t" }.end)
    }

    @Test
    fun documentOnlySearchDoesNotReturnDocuments() {
        val engine = ContextEngine(
            workspace = object : ContextWorkspace {
                override fun files() = listOf(SourceFile("README.md", "# Payment guide\nAlways call retry_payment.\n"))
                override fun head() = "abc123"
            },
        )
        assertTrue(engine.search("retry_payment", 8).hits.isEmpty())
    }

    @Test
    fun searchReadsUndecoratedBlockCommentText() {
        val engine = ContextEngine(
            workspace = object : ContextWorkspace {
                override fun files() = listOf(
                    SourceFile(
                        "repair.kt",
                        """
                        /**
                        quorum_recovery
                        */
                        fun repair() {}
                        fun unrelated() {}
                        """.trimIndent(),
                    ),
                )
                override fun head() = "abc123"
            },
        )
        val hits = engine.search("quorum_recovery", 4).hits
        assertEquals("repair", hits.first().symbol, hits.toString())
    }

    @Test
    fun searchFollowsSelfAndThisCalls() {
        val engine = ContextEngine(
            workspace = object : ContextWorkspace {
                override fun files() = listOf(
                    SourceFile(
                        "lib.rs",
                        """
                        pub fn helper() -> u8 { 1 }
                        pub fn entry_point() -> u8 { self::helper() }
                        pub struct Foo;
                        impl Foo {
                            pub fn helper(&self) -> u8 { 2 }
                            pub fn run(&self) -> u8 { Self::helper(self) }
                        }
                        """.trimIndent(),
                    ),
                    SourceFile(
                        "studio.rs",
                        """
                        impl Studio {
                            pub fn load_recent(&mut self) {}
                            pub fn welcome(&mut self) { this.load_recent(); }
                        }
                        """.trimIndent(),
                    ),
                )
                override fun head() = "abc123"
            },
        )
        val rust = engine.search("entry_point", 8).hits
        assertTrue(rust.any { it.symbol == "helper" || it.symbol?.endsWith("::helper") == true }, rust.toString())
        val method = engine.search("welcome", 8).hits
        assertTrue(method.any { it.symbol == "Studio::load_recent" }, method.toString())
    }

    @Test
    fun searchFindsDefinitionCallAndTest() {
        val hits = engine().search("retry_payment", 8).hits
        val paths = hits.map { it.path }.toSet()
        assertTrue("pay.rs" in paths, paths.toString())
        assertTrue("tests/pay.rs" in paths, paths.toString())
        assertTrue(hits.any { it.path == "charge.rs" }, paths.toString())
        assertEquals("pay.rs", hits.first().path)
    }

    @Test
    fun documentHitsIncludeMatchesPastTheFirstWindow() {
        val packed = engine().assemble(TaskContextRequest("quorum_recovery", budgetBytes = 8192))
        assertTrue(
            packed.evidence.any { it.path == "README.md" && it.excerpt.orEmpty().contains("quorum_recovery") },
            packed.evidence.toString(),
        )
    }

    @Test
    fun assembleKeepsEvidenceInsideTheByteBudget() {
        val packed = engine().assemble(TaskContextRequest("retry_payment", budgetBytes = 4096))
        assertEquals("what", packed.intent)
        assertEquals("abc123", packed.head)
        assertTrue(packed.untrusted)
        assertEquals("evidence", packed.coverage)
        val wire = encodeTaskContext(packed)
        assertEquals(packed.usedBytes, utf8Bytes(wire))
        assertTrue(packed.usedBytes <= 4096, packed.usedBytes.toString())
        assertTrue(packed.evidence.any { it.path == "pay.rs" })
        assertTrue(packed.evidence.any { it.source == "test" || it.path == "tests/pay.rs" })
    }

    @Test
    fun autoIntentSeparatesHistoryAndRules() {
        assertEquals("why", resolveIntent("auto", "为什么修改 retry_payment").mode())
        assertEquals("should", resolveIntent("auto", "retry_payment 应该遵循哪些约定").mode())
        assertEquals("what", resolveIntent("auto", "retry_payment").mode())
        assertEquals("why", resolveIntent("why", "retry_payment").mode())
        assertFailsWith<ContextEngineException> { resolveIntent("later", "retry_payment") }
    }

    @Test
    fun quantityQueryFindsShiftExpression() {
        val hits = engine().search("Where is the 32 KiB size limit enforced?", 8).hits
        assertTrue(hits.any { it.path == "limit.go" && it.excerpt.contains("32<<10") }, hits.toString())
    }

    @Test
    fun pendingMemoryIsHiddenUntilApprovalAndTrialDoesNotChangeRecall() {
        val memory = InMemoryMemoryStore()
        val first = memory.store("src/mcp.rs validates Recall before use", MemoryKind.PROCEDURAL)
        val second = memory.store("src/web.rs validates RecallPreview", MemoryKind.PROCEDURAL)
        val pending = memory.store("src/mcp.rs pending suggestion", MemoryKind.PROCEDURAL)
        memory.review(first.id, true)
        memory.review(second.id, true)
        val engine = engine(memory)
        val empty = engine.recall(MemoryRecallRequest("修改逻辑", files = listOf("src/other.rs")))
        assertTrue(empty.selected.isEmpty())
        val hinted = engine.recall(MemoryRecallRequest("修改逻辑", symbols = listOf("Recall")))
        assertEquals(listOf(first.id), hinted.selected)
        val inspection = engine.simulate(
            MemoryRecallRequest("修改逻辑", files = listOf("src/mcp.rs")),
            listOf(pending.id),
        )
        assertEquals(listOf(first.id), inspection.actual.selected)
        assertTrue(pending.id in inspection.preview.selected)
        assertEquals(inspection.actual.text, engine.recall(MemoryRecallRequest("修改逻辑", files = listOf("src/mcp.rs"))).text)
        val tiny = engine.recall(MemoryRecallRequest("validates", budget = 1, limit = 1))
        assertEquals(listOf(first.id, second.id), tiny.overBudget)
        memory.review(first.id, false)
        val after = engine.recall(MemoryRecallRequest("validates", budget = 1))
        assertEquals(listOf(second.id), after.overBudget)
    }

    @Test
    fun whyIntentPrefersHistoryWhenCommitsMatch() {
        val history = GitHistory {
            listOf(
                CommitRecord(
                    sha = "def456",
                    parent = "abc123",
                    time = "2026-12-01T00:00:00Z",
                    subject = "Change payment retry",
                    body = "避免重复支付 during timeout",
                    files = listOf("pay.rs"),
                ),
            )
        }
        val packed = engine(history = history).assemble(
            TaskContextRequest("为什么修改 retry_payment", intent = "auto", budgetBytes = 8192),
        )
        assertEquals("why", packed.intent)
        assertEquals("commit", packed.evidence.first().source)
        assertEquals("def456", packed.evidence.first().sha)
    }

    @Test
    fun illegalBudgetIsRejectedAndMinimumBudgetStaysBounded() {
        assertFailsWith<ContextEngineException> {
            engine().assemble(TaskContextRequest("retry_payment", budgetBytes = 100))
        }
        val packed = engine().assemble(TaskContextRequest("retry_payment", budgetBytes = 1024))
        assertTrue(packed.usedBytes <= 1024)
        assertEquals(packed.usedBytes, utf8Bytes(encodeTaskContext(packed)))
    }

    @Test
    fun sensitiveQueriesAreRejected() {
        assertFailsWith<ContextEngineException> { engine().search("api_key=super-secret") }
        assertFalse(sensitive("retry_payment"))
    }
}
