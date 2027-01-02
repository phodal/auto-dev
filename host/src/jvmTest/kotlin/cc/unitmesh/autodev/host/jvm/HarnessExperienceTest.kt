package cc.unitmesh.autodev.host.jvm

import cc.unitmesh.autodev.host.harness.HarnessEntry
import cc.unitmesh.autodev.host.harness.HarnessRecord
import cc.unitmesh.autodev.host.harness.runHarnessTask
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HarnessExperienceTest {
    private inline fun workspace(test: (root: Path) -> Unit) {
        val dir = Files.createTempDirectory("autodev-harness-evo-").toRealPath()
        try {
            test(dir)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun validTree(skills: List<String> = listOf("alpha")): Map<String, String> {
        val files = linkedMapOf(
            "manifest.json" to """{"version":1,"mode":"default","skills":[${skills.joinToString(",") { "\"$it\"" }}]}""",
            "preamble.md" to "You are AutoDev.",
            "addendum.md" to "addendum",
            "guardrails.md" to "guardrails",
            "memory.md" to "memory",
            "tools/read.md" to "Use read.\n",
        )
        for (name in skills) {
            files["skills/$name/SKILL.md"] = "---\nname: $name\ndescription: demo skill\n---\nbody\n"
        }
        return files
    }

    @Test
    fun writeCandidateUpdatesManifestAndLoads() = workspace { root ->
        val dest = root.resolve("candidate")
        val tree = validTree() + ("skills/beta/SKILL.md" to "---\nname: beta\ndescription: extra\n---\nuse beta\n")
        val installed = writeHarnessCandidate(dest, tree)
        assertContains(installed.getValue("manifest.json"), "beta")
        val loaded = loadExecutionHarness(dest)
        assertEquals(listOf("alpha", "beta"), loaded.skills.map { it.name })
        assertEquals(installed, readHarnessTree(dest))
        assertFailsWith<IllegalArgumentException> { writeHarnessCandidate(dest, tree) }
    }

    @Test
    fun rejectsTraversalAndSymlinks() = workspace { root ->
        assertFails { writeHarnessCandidate(root.resolve("bad"), validTree() + ("../secret.md" to "no")) }
        assertFails { writeHarnessCandidate(root.resolve("abs"), validTree() + ("/tmp/x.md" to "no")) }
        if (java.io.File.separatorChar == '/') {
            val real = root.resolve("real")
            writeHarnessCandidate(real, validTree())
            val alias = root.resolve("alias")
            Files.createSymbolicLink(alias, real)
            assertFails { readHarnessTree(alias) }
            val linked = root.resolve("linked")
            writeHarnessCandidate(linked, validTree())
            Files.delete(linked.resolve("memory.md"))
            Files.createSymbolicLink(linked.resolve("memory.md"), real.resolve("memory.md"))
            assertFails { loadExecutionHarness(linked) }
            val libRoot = root.resolve("lib-link")
            Files.createSymbolicLink(libRoot, real)
            assertFails { HarnessExperienceLibrary(libRoot) }
        }
    }

    @Test
    fun libraryIsDomainIsolatedAtomicAndEvidenceReadable() = workspace { root ->
        val library = HarnessExperienceLibrary(root.resolve("library"))
        val records = mapOf(
            "base1" to HarnessRecord("event base1\nfiles", "diff base1\nanswer"),
            "inv1" to HarnessRecord("event inv1\nfiles", "diff inv1\nanswer"),
            "agg1" to HarnessRecord("event agg1\nfiles", "diff agg1\nanswer"),
        )
        val entry = HarnessEntry(
            taskId = "task-1",
            harness = validTree(),
            cue = "when traces diverge",
            lesson = "keep the contrasted change",
            evidence = listOf("base1:L1", "inv1:L1", "agg1:D1"),
        )
        library.append("coding", entry, records)
        library.append("search", entry.copy(taskId = "task-2", cue = "other domain"), records)
        assertEquals(listOf("coding", "search"), library.domains())
        assertEquals(listOf("task-1"), library.list("coding"))
        assertEquals(listOf("task-2"), library.list("search"))
        val loaded = library.load("coding").single()
        assertEquals("task-1", loaded.taskId)
        assertEquals(entry.cue, loaded.cue)
        assertContains(library.experience("coding", "task-1"), "when traces diverge")
        assertContains(library.experience("coding", "task-1"), "证据 base1:L1、inv1:L1、agg1:D1")
        assertEquals(listOf("alpha"), loadExecutionHarness(root.resolve("library/coding/task-1/harness")).skills.map { it.name })
        assertEquals("event base1", library.evidenceLine("coding", "task-1", "base1:L1"))
        assertEquals("diff agg1", library.evidenceLine("coding", "task-1", "agg1:D1"))
        assertEquals(entry.evidence, library.evidenceRefs("coding", "task-1"))
        assertFails { library.append("coding", entry, records) }
        assertFails { library.list("../coding") }
        assertFails { library.experience("coding", "../task-1") }
        assertTrue(library.load("missing").isEmpty())
        Files.createDirectory(root.resolve("library/coding/orphan"))
        assertEquals(listOf("task-1"), library.list("coding"))
        assertFalse(library.list("coding").contains("orphan"))
    }

    @Test
    fun concurrentWritersAndInvalidEvidenceCannotLosePublishedEntries() = workspace { root ->
        val library = HarnessExperienceLibrary(root)
        val records = mapOf("base1" to HarnessRecord("event", "output"))
        val entry = HarnessEntry("first", validTree(), "context", "lesson", listOf("base1:L1"))
        assertFails { library.append("demo", entry, emptyMap()) }
        assertTrue(library.list("demo").isEmpty())
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        try {
            (1..8).map { id ->
                pool.submit { HarnessExperienceLibrary(root).append("demo", entry.copy(taskId = "item-$id"), records) }
            }.forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
        assertEquals((1..8).map { "item-$it" }.toSet(), library.load("demo").map { it.taskId }.toSet())
        Files.writeString(root.resolve("demo/item-1/harness/memory.md"), "altered")
        assertFails { library.load("demo") }
    }

    @Test
    fun injectedLoaderCheckAcceptsNewSkillsAndEvolutionCanAdopt() = runTest {
        workspace { root ->
            val base = validTree()
            val check = loadableHarnessCheck()
            check.check(base)
            val added = base + ("skills/beta/SKILL.md" to "---\nname: beta\ndescription: extra\n---\nuse beta\n")
            check.check(added)
            assertFails { check.check(base + ("skills/Bad_Name/SKILL.md" to "---\nname: Bad_Name\ndescription: extra\n---\nno\n")) }

            val executeCalls = mutableListOf<String>()
            val result = runHarnessTask(
                taskId = "adopt-1",
                task = "demo",
                base = base,
                library = emptyList(),
                execute = { label, tree ->
                    executeCalls += label
                    val dest = root.resolve(label)
                    writeHarnessCandidate(dest, tree)
                    loadExecutionHarness(dest)
                    HarnessRecord("event $label\nfiles ${tree.keys.sorted()}", "diff $label\nanswer ${tree["addendum.md"]}")
                },
                improve = { stage, context ->
                    when (stage) {
                        "reflect" -> buildJsonObject {
                            put("cue", "diverged")
                            put("lesson", "keep change")
                            put("evidence", buildJsonArray {
                                add(JsonPrimitive("base1:L1"))
                                add(JsonPrimitive("inv1:L1"))
                                add(JsonPrimitive("agg1:D1"))
                            })
                        }
                        "agg1" -> buildJsonObject {
                            put("patch", buildJsonObject {
                                put("addendum.md", context.getValue("harness").jsonObject.getValue("addendum.md").jsonPrimitive.content + "\ncomposed")
                            })
                            put("reason", "compose")
                            put("evidence", buildJsonArray {
                                context.getValue("records").jsonObject.keys.forEach { add(JsonPrimitive("$it:L1")) }
                            })
                        }
                        else -> {
                            val target = if (stage.startsWith("inv")) "addendum.md" else "memory.md"
                            val ref = context.getValue("records").jsonObject.keys.first()
                            buildJsonObject {
                                put("patch", buildJsonObject {
                                    put(target, context.getValue("harness").jsonObject.getValue(target).jsonPrimitive.content + "\n$stage")
                                })
                                put("reason", "$stage edit")
                                put("evidence", buildJsonArray { add(JsonPrimitive("$ref:L1")) })
                            }
                        }
                    }
                },
                checkTree = check,
            )
            assertEquals(listOf("base1", "inv1", "dom1", "agg1"), executeCalls)
            assertEquals("agg1", result.chosen)
            assertNotNull(result.entry)
            val library = HarnessExperienceLibrary(root.resolve("lib"))
            library.append("coding", result.entry, result.records)
            assertEquals("diff agg1", library.evidenceLine("coding", "adopt-1", "agg1:D1"))
        }
    }
}
