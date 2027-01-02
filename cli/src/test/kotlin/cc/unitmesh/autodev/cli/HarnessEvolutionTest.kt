package cc.unitmesh.autodev.cli

import cc.unitmesh.autodev.ai.*
import cc.unitmesh.autodev.host.jvm.loadExecutionHarness
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class HarnessEvolutionTest {
    private val config = mapOf("AUTODEV3_MODEL" to "simulated", "AUTODEV3_BASE_URL" to "http://localhost:1")
    private val sample = """{"name":"first","domain":"math","prompt":"调整函数","source":{"src/value.kt":"val value = 0"}}"""

    private fun withFolder(test: suspend (Path) -> Unit) = runBlocking {
        val root = Files.createTempDirectory("test-harness-flow").toRealPath()
        try {
            test(root)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun rejectsHiddenInputsAndUnauthorizedEffectsBeforeModelCalls() = withFolder { root ->
        val tasks = root.resolve("input.json")
        for (bad in listOf(".env", "../secret", "src/../escape", "a/.git/config", "/etc/file", "C:/file")) {
            Files.writeString(tasks, "[" + sample.replace("src/value.kt", bad) + "]")
            assertFailsWith<IllegalArgumentException> { readEvolutionTasks(tasks) }
        }
        Files.writeString(tasks, "[${sample.dropLast(1)},\"score\":1}]")
        assertFailsWith<IllegalArgumentException> { readEvolutionTasks(tasks) }
        Files.writeString(tasks, "[$sample,$sample]")
        assertFailsWith<IllegalArgumentException> { readEvolutionTasks(tasks) }
        for (args in listOf(listOf("--allow-shell"), listOf("--k", "6"), listOf("--mode", "unsafe"))) {
            assertFailsWith<IllegalArgumentException> {
                runEvolutionCommand(args, config, System.out, CliShutdown())
            }
        }
    }

    @Test
    fun freshAgentsReadOnlyTheirOwnTreeAndEditorsSeePriorDomainAfterDelivery() = withFolder { root ->
        val tasks = root.resolve("input.json")
        val library = root.resolve("library")
        var calls = 0
        for ((index, name) in listOf("first", "second", "third").withIndex()) {
            val output = root.resolve("out-$index")
            val task = sample.replace("first", name).replace("math", if (index == 2) "other" else "math")
            Files.writeString(tasks, "[$task]")
            val home = output.resolve("tasks/$name")
            var editors = 0
            val stream = ModelStream { request, _ ->
                val system = Transcript.systemPrompt(request.messages)
                fun answer(text: String) = Message.assistant(request.model, listOf(textBlock(text)))
                if (Transcript.tools(request.messages).isEmpty()) {
                    val data = Json.parseToJsonElement(request.messages.last().text).jsonObject
                    assertEquals(index == 1, data.getValue("library").jsonArray.isNotEmpty())
                    assertTrue("base1:L1" in data.toString())
                    val edit = """{"patch":{"addendum.md":"SECOND_PASS"},"reason":"更改过程","evidence":["base1:L1"]}"""
                    when (++editors) {
                        1, 2 -> answer(edit)
                        3 -> answer(edit.replace("\"base1:L1\"", "\"base1:L1\",\"inv1:L1\""))
                        4 -> {
                            assertTrue(Files.isRegularFile(home.resolve("delivery.json")))
                            answer("""{"cue":"TRANSFER","lesson":"核对变更","evidence":["base1:L1","inv1:L1","agg1:L1"]}""")
                        }
                        else -> error("Unexpected extra stage")
                    }
                } else {
                    assertFalse("TRANSFER" in request.messages.toString())
                    assertFalse("bash" in Transcript.tools(request.messages))
                    if (request.messages.last().role == "toolResult") answer("变更已保存")
                    else {
                        val changed = "SECOND_PASS" in system
                        assertEquals(calls++ % 4 != 0, changed)
                        val write = ToolCall("call", "write", buildJsonObject {
                            put("path", "src/value.kt")
                            put("content", if (changed) "val value = 2" else "val value = 1")
                        })
                        Message.assistant(request.model, listOf(write.fields), StopReason.TOOL_USE)
                    }
                }
            }
            val status = runEvolutionCommand(
                listOf("--tasks", tasks.toString(), "--output", output.toString(), "--library", library.toString()),
                config, utf8Console(ByteArrayOutputStream()), CliShutdown(), stream,
            )
            assertEquals(0, status)
            assertEquals(4, editors)
            assertEquals("val value = 0", Files.readString(home.resolve("source/src/value.kt")))
            assertEquals("val value = 2", Files.readString(home.resolve("agg1/workspace/src/value.kt")))
            assertEquals("val value = 1", Files.readString(home.resolve("base1/workspace/src/value.kt")))
            val entry = library.resolve(if (index == 2) "other/$name" else "math/$name")
            assertEquals("SECOND_PASS", loadExecutionHarness(entry.resolve("harness")).addendum)
            assertContains(Files.readString(entry.resolve("EXPERIENCE.md")), "TRANSFER")
        }
        assertEquals(12, calls)
    }

    @Test
    fun rechecksTheSelectedWorkspaceBeforePublishingAnExperience() = withFolder { root ->
        val tasks = Files.writeString(root.resolve("input.json"), "[$sample]")
        val output = root.resolve("out")
        val selected = output.resolve("tasks/first/agg1/workspace/src/value.kt")
        val stream = ModelStream { request, _ ->
            fun answer(text: String) = Message.assistant(request.model, listOf(textBlock(text)))
            when {
                Transcript.tools(request.messages).isEmpty() -> {
                    val data = Json.parseToJsonElement(request.messages.last().text).jsonObject
                    if ("chosen" in data) {
                        Files.writeString(selected, "changed after adoption")
                        answer("{}")
                    } else answer("""{"patch":{},"reason":"保留","evidence":[]}""")
                }
                request.messages.last().role == "toolResult" -> answer("saved")
                else -> {
                    val call = ToolCall("change", "write", buildJsonObject {
                        put("path", "src/value.kt")
                        put("content", "val value = 1")
                    })
                    Message.assistant(request.model, listOf(call.fields), StopReason.TOOL_USE)
                }
            }
        }
        val failure = assertFailsWith<IllegalStateException> {
            runEvolutionCommand(
                listOf("--tasks", tasks.toString(), "--output", output.toString()),
                config, utf8Console(ByteArrayOutputStream()), CliShutdown(), stream,
            )
        }
        assertContains(failure.message.orEmpty(), "反思期间交付发生变化")
        assertFalse(Files.exists(output.resolve("library/math/first")))
    }

    @Test
    fun turnLimitLeavesAnUndeliveredRecordWithoutReflection() = withFolder { root ->
        val tasks = Files.writeString(root.resolve("input.json"), "[$sample]")
        val output = root.resolve("out")
        var calls = 0
        val stream = ModelStream { request, _ ->
            calls++
            if (Transcript.tools(request.messages).isEmpty()) {
                Message.assistant(request.model, listOf(textBlock("""{"patch":{},"reason":"保留","evidence":[]}""")))
            } else {
                val call = ToolCall("call", "ls", buildJsonObject { put("path", ".") })
                Message.assistant(request.model, listOf(call.fields), StopReason.TOOL_USE)
            }
        }
        val status = runEvolutionCommand(
            listOf("--tasks", tasks.toString(), "--output", output.toString(), "--max-turns", "1"),
            config, utf8Console(ByteArrayOutputStream()), CliShutdown(), stream,
        )
        assertEquals(1, status)
        assertEquals(7, calls)
        assertContains(Files.readString(output.resolve("tasks/first/delivery.json")), "\"delivered\":false")
        assertFalse(Files.exists(output.resolve("library/math/first")))
    }
}
