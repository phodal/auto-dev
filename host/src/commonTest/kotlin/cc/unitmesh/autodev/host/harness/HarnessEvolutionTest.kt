package cc.unitmesh.autodev.host.harness

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val JUDGE = "HIDDEN_JUDGE_SCORE_DO_NOT_LEAK"
private const val SKILL = "---\nname: alpha\ndescription: demo skill\n---\nbody\n"
private val BASE = mapOf(
    "manifest.json" to """{"name":"demo"}""",
    "preamble.md" to "preamble",
    "addendum.md" to "addendum",
    "guardrails.md" to "guardrails",
    "memory.md" to "memory",
    "tools/read.md" to "read tool",
    "skills/alpha/SKILL.md" to SKILL,
)

private class FakeHarness(
    private val empty: Set<String> = emptySet(),
    private val same: Boolean = false,
) {
    val executeCalls = mutableListOf<Pair<String, Map<String, String>>>()
    val improveCalls = mutableListOf<Triple<String, JsonObject, Int>>()

    suspend fun execute(label: String, tree: Map<String, String>): HarnessRecord {
        executeCalls += label to tree.toMap()
        val mutated = tree.toMutableMap()
        mutated["addendum.md"] = "mutated"
        if (label in empty) return HarnessRecord("event $label", "")
        if (same) return HarnessRecord("same-trace", "same-diff\nsame-answer")
        return HarnessRecord(
            "event $label\nfiles ${tree.keys.sorted()}",
            "diff $label\nanswer ${tree["addendum.md"].orEmpty()}|${tree["memory.md"].orEmpty()}",
        )
    }

    suspend fun improve(stage: String, context: JsonObject): JsonObject {
        improveCalls += Triple(stage, context, executeCalls.size)
        if (JUDGE in context.toString()) error("judge leaked")
        if (stage == "select") {
            check(context.keys == setOf("task", "deliverables")) { context.keys }
            val first = context.getValue("deliverables").jsonObject.keys.first()
            return buildJsonObject { put("choice", first) }
        }
        if (stage == "reflect") {
            val records = context.getValue("records").jsonObject
            val evidence = records.mapNotNull { (label, rec) ->
                val line = rec.jsonObject.getValue("trajectory").jsonPrimitive.content.lineSequence().firstOrNull()
                if (!line.isNullOrBlank()) "$label:L1" else null
            }.toMutableList()
            val chosen = context.getValue("chosen").jsonPrimitive.content
            if (records.getValue(chosen).jsonObject.getValue("deliverable").jsonPrimitive.content.isNotBlank()) {
                evidence += "$chosen:D1"
            }
            return buildJsonObject {
                put("cue", "diverged traces")
                put("lesson", "keep contrasted change")
                put("evidence", kotlinx.serialization.json.buildJsonArray {
                    evidence.forEach { add(JsonPrimitive(it)) }
                })
            }
        }
        val records = context.getValue("records").jsonObject
        if (stage.startsWith("agg") || (stage.startsWith("c") && stage.drop(1).all { it.isDigit() })) {
            return buildJsonObject {
                put("patch", buildJsonObject {
                    put("addendum.md", context.getValue("harness").jsonObject["addendum.md"]!!.jsonPrimitive.content + "\ncomposed")
                })
                put("reason", "compose")
                put("evidence", kotlinx.serialization.json.buildJsonArray {
                    records.keys.forEach { add(JsonPrimitive("$it:L1")) }
                })
            }
        }
        val ref = records.keys.first()
        val target = if (stage.startsWith("inv")) "addendum.md" else "memory.md"
        return buildJsonObject {
            put("patch", buildJsonObject {
                put(target, context.getValue("harness").jsonObject[target]!!.jsonPrimitive.content + "\n$stage")
            })
            put("reason", "$stage edit")
            put("evidence", kotlinx.serialization.json.buildJsonArray { add(JsonPrimitive("$ref:L1")) })
        }
    }
}

class HarnessEvolutionTest {
    @Test
    fun adoptionPrecedesReflectionAndExcludesUnrelatedProbes() = runTest {
        val harness = FakeHarness()
        val order = mutableListOf<String>()
        val result = runHarnessTask(
            "sample", "x", BASE, emptyList(), harness::execute,
            improve = { stage, ctx ->
                order += stage
                if (stage == "reflect") {
                    buildJsonObject {
                        put("cue", "when")
                        put("lesson", "why")
                        put("evidence", kotlinx.serialization.json.buildJsonArray {
                            add(JsonPrimitive("base1:L1"))
                            add(JsonPrimitive("dom1:L1"))
                            add(JsonPrimitive("agg1:L1"))
                        })
                    }
                } else harness.improve(stage, ctx)
            },
            adopt = { order += it },
        )
        assertEquals(listOf("agg1", "reflect"), order.takeLast(2))
        assertNull(result.entry)
        assertEquals("NO_ENTRY", result.decisions.getValue("reflect").jsonObject.getValue("status").jsonPrimitive.content)

        val failed = FakeHarness(empty = setOf("agg1", "agg2"))
        val none = runHarnessTask("sample", "x", BASE, emptyList(), failed::execute, failed::improve, k = 2)
        assertEquals("null", none.decisions.getValue("selection").jsonObject.getValue("chosen").toString())
        assertEquals(JsonPrimitive(true), none.decisions["missing_deliverable"])
        assertTrue(failed.improveCalls.none { it.first in setOf("reflect", "select") })
    }

    @Test
    fun skillValidationIsBoundedAndRetriable() {
        val key = "skills/alpha/SKILL.md"
        for (text in listOf(
            "name: alpha",
            "description: !no",
            "description: true",
            "description: a: b",
            "description: 'broken",
            "description: missing\nextra: data",
            "description: []",
        )) {
            assertFailsWith<IllegalArgumentException> {
                validateHarnessPatch(mapOf(key to "---\nname: alpha\n$text\n---\nbody"), BASE)
            }
        }
        validateHarnessPatch(mapOf(key to SKILL.replace("demo skill", "\"review: summary\"")), BASE)
        assertFailsWith<IllegalArgumentException> {
            validateHarnessPatch(mapOf("manifest.json" to "x"), BASE)
        }
        assertFailsWith<IllegalArgumentException> {
            validateHarnessPatch(mapOf("../secret.md" to "no"), BASE)
        }
    }

    @Test
    fun budgetLabelsAndK1ModesMatch() = runTest {
        val parallel = FakeHarness()
        val sequential = FakeHarness()
        val p = runHarnessTask("k1", "task", BASE, emptyList(), parallel::execute, parallel::improve)
        val s = runHarnessTask("k1", "task", BASE, emptyList(), sequential::execute, sequential::improve, mode = "sequential")
        assertEquals(listOf("base1", "inv1", "dom1", "agg1"), parallel.executeCalls.map { it.first })
        assertEquals(listOf("base1", "inv1", "dom1", "c1"), sequential.executeCalls.map { it.first })
        assertEquals(listOf("inv1", "dom1", "agg1", "reflect"), parallel.improveCalls.map { it.first })
        assertEquals(listOf("inv1", "dom1", "c1", "reflect"), sequential.improveCalls.map { it.first })
        assertEquals(4, parallel.executeCalls.size)
        assertEquals(3, parallel.improveCalls.count { it.first != "reflect" })
        assertEquals("agg1", p.chosen)
        assertEquals("c1", s.chosen)
        assertEquals(p.decisions, Json.parseToJsonElement(p.decisions.toString()).jsonObject)

        val wide = FakeHarness()
        runHarnessTask("k2", "task", BASE, emptyList(), wide::execute, wide::improve, k = 2)
        assertEquals(
            listOf("base1", "base2", "inv1", "inv2", "dom1", "dom2", "agg1", "agg2"),
            wide.executeCalls.map { it.first },
        )
        assertEquals(8, wide.executeCalls.size)
        assertEquals(
            listOf("inv1", "inv2", "dom1", "dom2", "agg1", "agg2"),
            wide.improveCalls.map { it.first }.filter { it !in setOf("select", "reflect") },
        )
    }

    @Test
    fun visibilityBudgetAndNoScore() = runTest {
        val harness = FakeHarness()
        runHarnessTask("vis", "plain", BASE, emptyList(), harness::execute, harness::improve, k = 2)
        val inv1 = harness.improveCalls.first { it.first == "inv1" }.second
        val inv2 = harness.improveCalls.first { it.first == "inv2" }
        val dom1 = harness.improveCalls.first { it.first == "dom1" }.second
        val agg1 = harness.improveCalls.first { it.first == "agg1" }
        assertEquals(setOf("base1", "base2"), inv1.getValue("records").jsonObject.keys)
        assertEquals(inv1["records"], harness.improveCalls.first { it.first == "inv2" }.second["records"])
        assertEquals(setOf("base1", "base2"), dom1.getValue("records").jsonObject.keys)
        assertFalse("candidates" in inv1)
        assertEquals(2, inv2.third)
        assertEquals(6, agg1.third)
        assertEquals(
            setOf("base1", "base2", "inv1", "inv2", "dom1", "dom2"),
            agg1.second.getValue("records").jsonObject.keys,
        )
        assertEquals(setOf("inv1", "inv2", "dom1", "dom2"), agg1.second.getValue("candidates").jsonObject.keys)
        assertFalse("agg2" in agg1.second.getValue("records").jsonObject)
        val blob = harness.improveCalls.joinToString { it.second.toString() }
        assertFalse(JUDGE in blob)
        assertFalse("pass_rate" in blob)

        val seq = FakeHarness()
        val result = runHarnessTask("depth", "plain", BASE, emptyList(), seq::execute, seq::improve, k = 2, mode = "sequential")
        assertEquals(
            listOf("base1", "base2", "inv1", "dom1", "c1", "inv2", "dom2", "c2"),
            seq.executeCalls.map { it.first },
        )
        assertEquals(8, seq.executeCalls.map { it.first }.toSet().size)
        val inv2s = seq.improveCalls.first { it.first == "inv2" }.second
        assertEquals(setOf("base1", "base2", "inv1", "dom1", "c1"), inv2s.getValue("records").jsonObject.keys)
        assertEquals("c1", inv2s.getValue("prior").jsonObject.getValue("label").jsonPrimitive.content)
        assertEquals(
            result.trees.getValue("c1").getValue("addendum.md"),
            inv2s.getValue("harness").jsonObject.getValue("addendum.md").jsonPrimitive.content,
        )
    }

    @Test
    fun selectLibraryReplayAndErrors() = runTest {
        val first = FakeHarness()
        val library = mutableListOf<HarnessEntry>()
        val r1 = runHarnessTask("task-1", "one", BASE, library, first::execute, first::improve)
        assertTrue(first.improveCalls.filter { it.first != "select" }.all { it.second.getValue("library").jsonArray.isEmpty() })
        assertNotNull(r1.entry)
        library += r1.entry
        val second = FakeHarness()
        runHarnessTask("task-2", "two", BASE, library, second::execute, second::improve)
        assertEquals("task-1", second.improveCalls[0].second.getValue("library").jsonArray[0].jsonObject.getValue("task_id").jsonPrimitive.content)
        assertEquals(BASE.getValue("addendum.md"), second.executeCalls[0].second.getValue("addendum.md"))

        val a = FakeHarness()
        val b = FakeHarness()
        val ra = runHarnessTask("replay", "same", BASE, emptyList(), a::execute, a::improve, k = 2)
        val rb = runHarnessTask("replay", "same", BASE, emptyList(), b::execute, b::improve, k = 2)
        assertEquals(ra.chosen, rb.chosen)
        assertEquals(ra.entry, rb.entry)
        assertEquals(ra.decisions, rb.decisions)
        val select = a.improveCalls.first { it.first == "select" }.second
        assertEquals(setOf("task", "deliverables"), select.keys)
        assertTrue(ra.chosen in setOf("agg1", "agg2"))

        val empty = FakeHarness(empty = setOf("agg2"))
        val picked = runHarnessTask("pool", "same", BASE, emptyList(), empty::execute, empty::improve, k = 2)
        val selectEmpty = empty.improveCalls.first { it.first == "select" }.second
        assertEquals(1, selectEmpty.getValue("deliverables").jsonObject.size)
        assertEquals("agg1", picked.chosen)

        val bad = FakeHarness()
        assertFailsWith<IllegalArgumentException> {
            runHarnessTask("badsel", "same", BASE, emptyList(), bad::execute, k = 2, improve = { stage, context ->
                if (stage == "select") buildJsonObject { put("choice", "Z") } else bad.improve(stage, context)
            })
        }

        val boom = FakeHarness()
        assertFailsWith<IllegalStateException> {
            runHarnessTask("boom", "x", BASE, emptyList(), execute = { label, tree ->
                boom.execute(label, tree)
                if (label == "inv1") error("host timeout")
                HarnessRecord("event", "diff\nanswer")
            }, improve = boom::improve)
        }
        assertEquals(listOf("base1", "inv1"), boom.executeCalls.map { it.first })

        val editor = FakeHarness()
        assertFailsWith<IllegalStateException> {
            runHarnessTask("down", "x", BASE, emptyList(), editor::execute, improve = { stage, context ->
                if (stage == "inv1") error("editor down")
                editor.improve(stage, context)
            })
        }
    }

    @Test
    fun validationRetryFallbackAndReflectGates() = runTest {
        val harness = FakeHarness()
        var attempts = 0
        val result = runHarnessTask("retry", "x", BASE, emptyList(), harness::execute, improve = { stage, context ->
            if (stage == "inv1") {
                attempts++
                if (attempts == 1) {
                    buildJsonObject {
                        put("patch", buildJsonObject { put("manifest.json", "x") })
                        put("reason", "bad")
                        put("evidence", kotlinx.serialization.json.buildJsonArray { add(JsonPrimitive("base1:L1")) })
                    }
                } else {
                    buildJsonObject {
                        put("patch", buildJsonObject { put("addendum.md", "fixed") })
                        put("reason", "retry")
                        put("evidence", kotlinx.serialization.json.buildJsonArray { add(JsonPrimitive("base1:L1")) })
                    }
                }
            } else harness.improve(stage, context)
        })
        assertEquals(2, attempts)
        assertEquals("fixed", result.trees.getValue("inv1").getValue("addendum.md"))

        val bad = FakeHarness()
        val fallen = runHarnessTask("ghost", "x", BASE, emptyList(), bad::execute, improve = { stage, context ->
            if (stage == "inv1") {
                buildJsonObject {
                    put("patch", buildJsonObject { put("addendum.md", "y") })
                    put("reason", "ghost")
                    put("evidence", kotlinx.serialization.json.buildJsonArray { add(JsonPrimitive("dom1:L1")) })
                }
            } else bad.improve(stage, context)
        })
        assertEquals(JsonPrimitive(true), fallen.decisions.getValue("stages").jsonObject.getValue("inv1").jsonObject["fallback"])
        assertEquals(BASE.getValue("addendum.md"), fallen.trees.getValue("inv1").getValue("addendum.md"))

        val weak = FakeHarness(same = true)
        val none = runHarnessTask("weak", "x", BASE, emptyList(), weak::execute, weak::improve)
        assertNull(none.entry)
        assertEquals("NO_ENTRY", none.decisions.getValue("reflect").jsonObject.getValue("status").jsonPrimitive.content)

        val skill = FakeHarness()
        val skilled = runHarnessTask("skill", "x", BASE, emptyList(), skill::execute, improve = { stage, context ->
            val body = "---\nname: beta\ndescription: extra\n---\nuse beta\n"
            when (stage) {
                "dom1" -> buildJsonObject {
                    put("patch", buildJsonObject { put("skills/beta/SKILL.md", body) })
                    put("reason", "add")
                    put("evidence", kotlinx.serialization.json.buildJsonArray { add(JsonPrimitive("base1:L1")) })
                }
                "inv1" -> buildJsonObject {
                    put("patch", buildJsonObject {
                        put("skills/Bad_Name/SKILL.md", "---\nname: Bad_Name\ndescription: extra\n---\nuse bad\n")
                    })
                    put("reason", "bad")
                    put("evidence", kotlinx.serialization.json.buildJsonArray { add(JsonPrimitive("base1:L1")) })
                }
                else -> skill.improve(stage, context)
            }
        })
        assertEquals(JsonPrimitive(true), skilled.decisions.getValue("stages").jsonObject.getValue("inv1").jsonObject["fallback"])
        assertTrue("skills/beta/SKILL.md" in skilled.trees.getValue("dom1"))

        val missing = FakeHarness(empty = setOf("agg1"))
        val kept = runHarnessTask("empty", "x", BASE, emptyList(), missing::execute, missing::improve)
        assertEquals("agg1", kept.chosen)
        assertEquals(JsonPrimitive(true), kept.decisions["missing_deliverable"])
        assertNull(kept.entry)
    }

    @Test
    fun frozenLibraryEvidenceAndInjectedCheck() = runTest {
        val records = mapOf(
            "base1" to HarnessRecord("keep\n\nskip", "done"),
        )
        assertEquals("keep", resolveHarnessEvidence(records, "base1:L1"))
        assertFailsWith<IllegalArgumentException> { resolveHarnessEvidence(records, "base1:L2") }
        assertFailsWith<IllegalArgumentException> { resolveHarnessEvidence(records, "inv1:L1") }

        val seen = mutableListOf<Map<String, String>>()
        val harness = FakeHarness()
        val frozen = listOf(
            HarnessEntry("prior", BASE, "cue", "lesson", listOf("base1:L1")),
        )
        runHarnessTask(
            "freeze", "x", BASE, frozen, harness::execute, harness::improve,
            checkTree = { tree -> seen += tree.toMap() },
        )
        assertTrue(seen.isNotEmpty())
        assertTrue(harness.improveCalls.filter { it.first != "select" }.all {
            it.second.getValue("library").jsonArray.single().jsonObject.getValue("task_id").jsonPrimitive.content == "prior"
        })
        assertEquals("preamble", frozen[0].harness.getValue("preamble.md"))
    }
}
