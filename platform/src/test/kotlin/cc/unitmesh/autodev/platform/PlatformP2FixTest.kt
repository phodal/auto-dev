package cc.unitmesh.autodev.platform

import cc.unitmesh.autodev.ai.AbortSignal
import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.textBlock
import cc.unitmesh.autodev.coding.tools.OperationContext
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.awaitCancellation
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.ServerSocket
import java.nio.file.Files
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PlatformP2FixTest {
    @Test fun offlineMachineDoesNotBlockOtherDeliveriesOrLaterMaintenance() {
        withRuntime("autodev-p2-offline-loop") { fixture ->
            val machine = fixture.service.createMachine(fixture.owner, "offline-box")
            fixture.service.grant(fixture.owner, "machine", machine.str("id")!!, fixture.project)
            fixture.service.machines.heartbeat(machine.str("id")!!)
            val remoteConfig = fixture.service.createConfig(
                fixture.owner, fixture.project,
                """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"machine_sources":[{"machine_name":"offline-box"}]}""",
                "json",
            )
            val localConfig = fixture.service.createConfig(
                fixture.owner, fixture.project,
                """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""",
                "json",
            )
            val remote = runBlocking { fixture.runtime.launch(fixture.owner, fixture.project, remoteConfig.str("id"), null, "") }
            val local = runBlocking { fixture.runtime.launch(fixture.owner, fixture.project, localConfig.str("id"), null, "") }
            val due = System.currentTimeMillis() + 60_000
            runBlocking {
                fixture.runtime.submit(fixture.owner, fixture.project, remote.str("id")!!, "req-remote", "remote-work", "queued", deliverAt = due)
                fixture.runtime.submit(fixture.owner, fixture.project, local.str("id")!!, "req-local", "local-work", "queued", deliverAt = due)
            }
            fixture.store.put("input", "req-remote", JsonObject(fixture.store.get("input", "req-remote")!!.data + ("deliver_at" to JsonPrimitive(1))), fixture.owner.orgId, fixture.project)
            fixture.store.put("input", "req-local", JsonObject(fixture.store.get("input", "req-local")!!.data + ("deliver_at" to JsonPrimitive(1))), fixture.owner.orgId, fixture.project)
            fixture.service.machines.markOffline(machine.str("id")!!)
            val cron = fixture.service.createCron(fixture.owner, fixture.project, "* * * * *", "UTC", null, local.str("id"), "tick")
            fixture.store.put("cron", cron.str("id")!!, JsonObject(fixture.store.get("cron", cron.str("id")!!)!!.data + ("next_run_at" to JsonPrimitive(1))), fixture.owner.orgId, fixture.project)
            runBlocking { Maintenance(fixture.service, fixture.runtime, HttpFetch(true)).runOnce() }
            assertEquals("queued", fixture.store.get("input", "req-remote")!!.data.str("state"))
            assertEquals("delivered", fixture.store.get("input", "req-local")!!.data.str("state"))
            assertTrue((fixture.store.get("cron", cron.str("id")!!)!!.data.long("next_run_at") ?: 0) > 1)
        }
    }

    @Test fun oneShotScheduleRetriesTransientOfflineAndFailsPermanentlyOnMissingAgent() {
        withRuntime("autodev-p2-schedule") { fixture ->
            val machine = fixture.service.createMachine(fixture.owner, "sched-box")
            fixture.service.grant(fixture.owner, "machine", machine.str("id")!!, fixture.project)
            fixture.service.machines.heartbeat(machine.str("id")!!)
            val config = fixture.service.createConfig(
                fixture.owner, fixture.project,
                """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"machine_sources":[{"machine_name":"sched-box"}]}""",
                "json",
            )
            val agent = runBlocking { fixture.runtime.launch(fixture.owner, fixture.project, config.str("id"), null, "") }
            val record = fixture.store.get("agent", agent.str("id")!!)!!
            fixture.service.machines.markOffline(machine.str("id")!!)
            val scheduleId = fixture.runtime.schedule(record, "later", 0)
            runBlocking { Maintenance(fixture.service, fixture.runtime, HttpFetch(true)).runOnce() }
            val afterTransient = fixture.store.get("schedule", scheduleId)!!.data
            assertEquals("scheduled", afterTransient.str("state"))
            assertTrue(afterTransient.str("last_error").orEmpty().isNotBlank())
            fixture.service.machines.heartbeat(machine.str("id")!!)
            runBlocking { Maintenance(fixture.service, fixture.runtime, HttpFetch(true)).runOnce() }
            assertEquals("delivered", fixture.store.get("schedule", scheduleId)!!.data.str("state"))

            val gone = fixture.runtime.schedule(record, "gone", 0)
            fixture.store.delete("agent", agent.str("id")!!)
            runBlocking { Maintenance(fixture.service, fixture.runtime, HttpFetch(true)).runOnce() }
            assertEquals("failed", fixture.store.get("schedule", gone)!!.data.str("state"))
        }
    }

    @Test fun webhookDeliveryRethrowsCancellation() {
        withRuntime("autodev-p2-webhook-cancel") { fixture ->
            val started = CompletableDeferred<Unit>()
            val closed = CompletableDeferred<Int>()
            val server = ServerSocket(0)
            val worker = thread(isDaemon = true) {
                server.accept().use { socket ->
                    socket.soTimeout = 8_000
                    val input = socket.getInputStream().bufferedReader()
                    while (!input.readLine().isNullOrEmpty()) { /* Consume request headers. */ }
                    repeat(2) { input.read() }
                    started.complete(Unit)
                    closed.completeWith(runCatching { input.read() })
                }
            }
            try {
                val webhook = fixture.service.createWebhook(
                    fixture.owner, fixture.project, "http://127.0.0.1:${server.localPort}/hook", "s", emptyList(),
                )
                fixture.store.put(
                    "webhook_delivery", "dlv-cancel",
                    jsonOf("id" to "dlv-cancel", "webhook_id" to webhook.str("id"), "payload" to "{}", "state" to "pending", "attempts" to 0),
                    fixture.owner.orgId, fixture.project,
                )
                runBlocking {
                    val job = launch { Maintenance(fixture.service, fixture.runtime, HttpFetch(true)).runOnce() }
                    withTimeout(3_000) { started.await() }
                    withTimeout(3_000) {
                        job.cancelAndJoin()
                        assertEquals(-1, closed.await())
                    }
                    assertTrue(job.isCancelled)
                }
                val delivery = fixture.store.get("webhook_delivery", "dlv-cancel")!!.data
                assertEquals("pending", delivery.str("state"))
                assertEquals(0, delivery.int("attempts") ?: 0)
            } finally {
                server.close()
                worker.join(1_000)
            }
        }
    }

    @Test fun chunkedUtf8ResponseKeepsMultibyteCharacters() {
        val payload = "你好世界"
        val bytes = payload.toByteArray(Charsets.UTF_8)
        val first = bytes.copyOfRange(0, 4)
        val second = bytes.copyOfRange(4, bytes.size)
        val server = ServerSocket(0)
        val worker = thread(isDaemon = true) {
            server.accept().use { socket ->
                val input = socket.getInputStream()
                val buffer = ByteArray(1024)
                var seen = ByteArray(0)
                while (!seen.decodeToString().contains("\r\n\r\n")) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    seen += buffer.copyOf(n)
                }
                val out = socket.getOutputStream()
                out.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n".toByteArray())
                out.write("${first.size.toString(16)}\r\n".toByteArray())
                out.write(first)
                out.write("\r\n".toByteArray())
                out.write("${second.size.toString(16)}\r\n".toByteArray())
                out.write(second)
                out.write("\r\n0\r\n\r\n".toByteArray())
                out.flush()
            }
        }
        try {
            val body = runBlocking { HttpFetch(true).get("http://127.0.0.1:${server.localPort}/utf8").second }
            assertEquals(payload, body)
        } finally {
            server.close()
            worker.join(1_000)
        }
    }

    @Test fun remoteProcessCancelIsSentAfterCoroutineCancellation() {
        val hub = MachineHub()
        hub.heartbeat("m-cancel")
        val env = DaemonMachineEnv("machine", "m-cancel", hub, allowShell = true)
        runBlocking {
            val running = launch {
                env.process!!.run("sleep 30", null, OperationContext("call-1", AbortSignal())) { }
            }
            var runJob: cc.unitmesh.autodev.platform.MachineJob? = null
            withTimeout(3_000) {
                while (runJob == null) {
                    runJob = hub.poll("m-cancel")
                    if (runJob == null) delay(10)
                }
            }
            assertEquals("process.run", runJob!!.kind)
            val invocationId = runJob!!.payload.str("invocationId")
            assertTrue(!invocationId.isNullOrBlank())
            assertTrue(invocationId != "call-1")
            running.cancel()
            var cancelJob: MachineJob? = null
            withTimeout(3_000) {
                while (cancelJob == null) {
                    cancelJob = hub.pollCancel("m-cancel") ?: hub.poll("m-cancel")
                    if (cancelJob == null) delay(10)
                }
            }
            assertEquals("process.cancel", cancelJob!!.kind)
            assertEquals(invocationId, cancelJob!!.payload.str("invocationId"))
            hub.complete(cancelJob!!.id, buildJsonObject { put("ok", true) })
            withTimeout(3_000) { running.join() }
            assertTrue(running.isCancelled)
        }
    }

    @Test fun stoppedSubagentsRejectNewMessagesAndParentCancelStopsDescendantInputs() {
        withRuntime("autodev-p2-subagent") { fixture ->
            val config = fixture.service.createConfig(
                fixture.owner, fixture.project,
                """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"subagents":{"fork":{"type":"self"}}}""",
                "json",
            )
            val parent = runBlocking { fixture.runtime.launch(fixture.owner, fixture.project, config.str("id"), null, "parent-work") }
            val parentRecord = fixture.store.get("agent", parent.str("id")!!)!!
            val compiled = compileAgentConfig(parseConfigSource(config.str("source") ?: """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"subagents":{"fork":{"type":"self"}}}""", "json"))
            val child = runBlocking { fixture.runtime.spawn(parentRecord, compiled, "fork", "child-work") }
            val childRecord = fixture.store.get("agent", child)!!
            val grandchildLaunch = runBlocking { fixture.runtime.launch(fixture.owner, fixture.project, config.str("id"), null, "grand-work") }
            fixture.store.put(
                "agent", grandchildLaunch.str("id")!!,
                JsonObject(grandchildLaunch + ("parent_agent_id" to JsonPrimitive(child))),
                fixture.owner.orgId, fixture.project,
            )
            runBlocking { fixture.runtime.stopAgent(parentRecord, child) }
            assertEquals("stopped", fixture.store.get("agent", child)!!.data.str("state"))
            assertEquals("stopped", fixture.store.get("agent", grandchildLaunch.str("id")!!)!!.data.str("state"))
            val stopped = assertFailsWith<PlatformException> {
                runBlocking {
                    fixture.runtime.submit(fixture.owner, fixture.project, child, "req-stopped", "again", "queued")
                }
            }
            assertEquals(409, stopped.status)
            assertTrue(stopped.message!!.contains("stopped"))

            val liveParent = runBlocking { fixture.runtime.launch(fixture.owner, fixture.project, config.str("id"), null, "live-parent") }
            val liveParentRecord = fixture.store.get("agent", liveParent.str("id")!!)!!
            val liveChild = runBlocking { fixture.runtime.spawn(liveParentRecord, compiled, "fork", "live-child") }
            val parentInput = fixture.store.list("input", projectId = fixture.project).first { it.data.str("agent_id") == liveParent.str("id") }
            val childInput = fixture.store.list("input", projectId = fixture.project).first { it.data.str("agent_id") == liveChild }
            runBlocking { fixture.runtime.cancelInput(fixture.owner, fixture.project, liveParent.str("id")!!, parentInput.id) }
            val childAfter = fixture.store.get("input", childInput.id)!!.data
            assertTrue(childAfter.str("state") in setOf("canceled", "delivered"))
            assertTrue(childAfter.str("cancel_requested") == "true" || childAfter.str("state") == "canceled")
            fixture.store.get("agent", childRecord.id)
        }
    }

    @Test fun cancellingQueuedParentInputDoesNotCancelRunningSubagent() {
        withRuntime("autodev-p2-queued-cancel", hang = true) { fixture ->
            val config = fixture.service.createConfig(
                fixture.owner, fixture.project,
                """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"subagents":{"fork":{"type":"self"}}}""",
                "json",
            )
            val compiled = compileAgentConfig(parseConfigSource(config.str("source")!!, "json"))
            runBlocking {
                val parent = fixture.runtime.launch(fixture.owner, fixture.project, config.str("id"), null, "parent-work")
                val parentRecord = fixture.store.get("agent", parent.str("id")!!)!!
                val draining = launch { fixture.runtime.drainOnce() }
                try {
                    withTimeout(3_000) {
                        while (fixture.store.list("input", projectId = fixture.project).none {
                                it.data.str("agent_id") == parent.str("id") && it.data.str("state") == "delivered"
                            }
                        ) delay(20)
                    }
                    val child = fixture.runtime.spawn(parentRecord, compiled, "fork", "child-work")
                    val queued = fixture.runtime.submit(
                        fixture.owner, fixture.project, parent.str("id")!!, "req-queued", "later", "enqueue",
                    )
                    assertEquals("QUEUED", queued.str("status"))
                    val childInput = fixture.store.list("input", projectId = fixture.project).first { it.data.str("agent_id") == child }
                    fixture.runtime.cancelInput(fixture.owner, fixture.project, parent.str("id")!!, "req-queued")
                    assertEquals("canceled", fixture.store.get("input", "req-queued")!!.data.str("state"))
                    val childAfter = fixture.store.get("input", childInput.id)!!.data
                    assertTrue(childAfter.str("state") in setOf("queued", "delivered"))
                    assertTrue(childAfter.str("cancel_requested") != "true")
                    assertEquals("idle", fixture.store.get("agent", child)!!.data.str("state") ?: "idle")
                } finally {
                    draining.cancelAndJoin()
                }
            }
        }
    }

    @Test fun nestedSubagentCancelVisitsEachDescendantOnce() {
        withRuntime("autodev-p2-nested-cancel", hang = true) { fixture ->
            val config = fixture.service.createConfig(
                fixture.owner, fixture.project,
                """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"subagents":{"fork":{"type":"self"}}}""",
                "json",
            )
            val compiled = compileAgentConfig(parseConfigSource(config.str("source")!!, "json"))
            runBlocking {
                val parent = fixture.runtime.launch(fixture.owner, fixture.project, config.str("id"), null, "parent-work")
                val parentRecord = fixture.store.get("agent", parent.str("id")!!)!!
                val draining = launch {
                    while (true) {
                        fixture.runtime.drainOnce()
                        delay(20)
                    }
                }
                try {
                    withTimeout(3_000) {
                        while (fixture.store.list("input", projectId = fixture.project).none {
                                it.data.str("agent_id") == parent.str("id") && it.data.str("state") == "delivered"
                            }
                        ) delay(20)
                    }
                    val child = fixture.runtime.spawn(parentRecord, compiled, "fork", "child-work")
                    val grandchild = fixture.runtime.launch(fixture.owner, fixture.project, config.str("id"), null, "grand-work")
                    fixture.store.put(
                        "agent", grandchild.str("id")!!,
                        JsonObject(grandchild + ("parent_agent_id" to JsonPrimitive(child))),
                        fixture.owner.orgId, fixture.project,
                    )
                    withTimeout(3_000) {
                        while (fixture.store.list("input", projectId = fixture.project).count {
                                it.data.str("agent_id") in setOf(child, grandchild.str("id")) && it.data.str("state") == "delivered"
                            } < 2
                        ) delay(20)
                    }
                    val parentInput = fixture.store.list("input", projectId = fixture.project).first { it.data.str("agent_id") == parent.str("id") }
                    withTimeout(3_000) {
                        fixture.runtime.cancelInput(fixture.owner, fixture.project, parent.str("id")!!, parentInput.id)
                    }
                    val childInput = fixture.store.list("input", projectId = fixture.project).first { it.data.str("agent_id") == child }
                    val grandInput = fixture.store.list("input", projectId = fixture.project).first { it.data.str("agent_id") == grandchild.str("id") }
                    assertTrue(childInput.data.str("cancel_requested") == "true" || childInput.data.str("state") == "canceled")
                    assertTrue(grandInput.data.str("cancel_requested") == "true" || grandInput.data.str("state") == "canceled")
                } finally {
                    draining.cancelAndJoin()
                }
            }
        }
    }

    @Test fun cancellingDeliveredSteerThatHasNotStartedDoesNotCancelRunningSubagent() {
        withRuntime("autodev-p2-steer-cancel", hang = true) { fixture ->
            val config = fixture.service.createConfig(
                fixture.owner, fixture.project,
                """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"subagents":{"fork":{"type":"self"}}}""",
                "json",
            )
            val compiled = compileAgentConfig(parseConfigSource(config.str("source")!!, "json"))
            runBlocking {
                val parent = fixture.runtime.launch(fixture.owner, fixture.project, config.str("id"), null, "parent-work")
                val parentRecord = fixture.store.get("agent", parent.str("id")!!)!!
                val draining = launch {
                    while (true) {
                        fixture.runtime.drainOnce()
                        delay(20)
                    }
                }
                try {
                    withTimeout(3_000) {
                        while (fixture.runtime.supervisor.status(parent.str("id")!!, parentRecord.data.str("principal")!!, fixture.store.list("input", projectId = fixture.project).first { it.data.str("agent_id") == parent.str("id") }.id)?.status != "RUNNING") {
                            delay(20)
                        }
                    }
                    val child = fixture.runtime.spawn(parentRecord, compiled, "fork", "child-work")
                    val steer = fixture.runtime.submit(
                        fixture.owner, fixture.project, parent.str("id")!!, "req-steer", "steer-later", "steer",
                    )
                    assertEquals("delivered", fixture.store.get("input", "req-steer")!!.data.str("state"))
                    val childInput = fixture.store.list("input", projectId = fixture.project).first { it.data.str("agent_id") == child }
                    fixture.runtime.cancelInput(fixture.owner, fixture.project, parent.str("id")!!, "req-steer")
                    val childAfter = fixture.store.get("input", childInput.id)!!.data
                    assertTrue(childAfter.str("state") in setOf("queued", "delivered"))
                    assertTrue(childAfter.str("cancel_requested") != "true")
                    assertTrue(steer.str("request_id") == "req-steer")
                } finally {
                    draining.cancelAndJoin()
                }
            }
        }
    }

    @Test fun cancellingSteerWhileHeadIsUnknownDoesNotCancelRunningSubagent() {
        val dir = Files.createTempDirectory("autodev-p2-unknown-steer")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val runtime = PlatformRuntime(service, sessions, HttpFetch(true), ModelStream { request, _ ->
            val lastUser = request.messages.indexOfLast { it.role == "user" }
            val answered = lastUser >= 0 && request.messages.drop(lastUser + 1).any { it.role == "toolResult" }
            if (!answered && request.messages.any { it.role == "user" && it.text.contains("write-unknown") }) {
                Message.assistant(Model("faux-1", "local", "openai-completions"), listOf(buildJsonObject {
                    put("type", "toolCall"); put("id", "w-unknown"); put("name", "write")
                    put("arguments", buildJsonObject { put("path", "note.txt"); put("content", "once") })
                }), cc.unitmesh.autodev.ai.StopReason.TOOL_USE)
            } else {
                kotlinx.coroutines.awaitCancellation()
            }
        })
        runtime.loseWriteReceipt = true
        try {
            val boot = service.bootstrap("owner@example.com", "password", "acme")
            val owner = service.authenticate("Bearer ${boot.str("token")}")
            val project = boot.str("project_id")!!
            val config = service.createConfig(
                owner, project,
                """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"write":{"permission":{"mode":"always_allow"}}},"subagents":{"fork":{"type":"self"}}}""",
                "json",
            )
            val compiled = compileAgentConfig(parseConfigSource(config.str("source")!!, "json"))
            runBlocking {
                val parent = runtime.launch(owner, project, config.str("id"), null, "write-unknown")
                val parentRecord = store.get("agent", parent.str("id")!!)!!
                val parentInput = store.list("input", projectId = project).first { it.data.str("agent_id") == parent.str("id") }
                runCatching { runtime.drainOnce() }
                assertEquals("UNKNOWN", runtime.supervisor.status(parent.str("id")!!, parentRecord.data.str("principal")!!, parentInput.id)?.status)
                runtime.publishCompletedAnswers()
                val child = runtime.spawn(parentRecord, compiled, "fork", "child-work")
                runtime.submit(owner, project, parent.str("id")!!, "req-steer", "steer-later", "steer")
                runtime.publishCompletedAnswers()
                val childInput = store.list("input", projectId = project).first { it.data.str("agent_id") == child }
                runtime.cancelInput(owner, project, parent.str("id")!!, "req-steer")
                val childAfterSteer = store.get("input", childInput.id)!!.data
                assertTrue(childAfterSteer.str("state") in setOf("queued", "delivered"))
                assertTrue(childAfterSteer.str("cancel_requested") != "true")
                runtime.cancelInput(owner, project, parent.str("id")!!, parentInput.id)
                val childAfterHead = store.get("input", childInput.id)!!.data
                assertTrue(childAfterHead.str("cancel_requested") == "true" || childAfterHead.str("state") == "canceled")
            }
        } finally {
            runtime.close()
            sessions.close()
            store.close()
        }
    }

    @Test fun negativeChunkSizeIsRejected() {
        val server = ServerSocket(0)
        val worker = thread(isDaemon = true) {
            server.accept().use { socket ->
                val input = socket.getInputStream()
                val buffer = ByteArray(1024)
                var seen = ByteArray(0)
                while (!seen.decodeToString().contains("\r\n\r\n")) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    seen += buffer.copyOf(n)
                }
                socket.getOutputStream().write(
                    "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n-1\r\n".toByteArray(),
                )
                socket.getOutputStream().flush()
            }
        }
        try {
            val failure = assertFailsWith<Exception> {
                runBlocking {
                    withTimeout(2_000) { HttpFetch(true).get("http://127.0.0.1:${server.localPort}/neg") }
                }
            }
            assertTrue(failure.message.orEmpty().contains("chunk", ignoreCase = true) || failure.cause?.message.orEmpty().contains("chunk", ignoreCase = true))
        } finally {
            server.close()
            worker.join(1_000)
        }
        val huge = ServerSocket(0)
        val hugeWorker = thread(isDaemon = true) {
            huge.accept().use { socket ->
                val input = socket.getInputStream()
                val buffer = ByteArray(1024)
                var seen = ByteArray(0)
                while (!seen.decodeToString().contains("\r\n\r\n")) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    seen += buffer.copyOf(n)
                }
                socket.getOutputStream().write(
                    "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n7fffffff\r\nxx".toByteArray(),
                )
                socket.getOutputStream().flush()
            }
        }
        try {
            val failure = assertFailsWith<Exception> {
                runBlocking {
                    withTimeout(2_000) { HttpFetch(true).get("http://127.0.0.1:${huge.localPort}/huge") }
                }
            }
            assertTrue(failure.message.orEmpty().contains("chunk", ignoreCase = true) || failure.cause?.message.orEmpty().contains("chunk", ignoreCase = true))
        } finally {
            huge.close()
            hugeWorker.join(1_000)
        }
    }

    @Test fun stoppedAgentScheduleIsFailedInsteadOfRetried() {
        withRuntime("autodev-p2-stopped-schedule") { fixture ->
            val config = fixture.service.createConfig(
                fixture.owner, fixture.project,
                """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"subagents":{"fork":{"type":"self"}}}""",
                "json",
            )
            val compiled = compileAgentConfig(parseConfigSource(config.str("source")!!, "json"))
            val parent = runBlocking { fixture.runtime.launch(fixture.owner, fixture.project, config.str("id"), null, "") }
            val parentRecord = fixture.store.get("agent", parent.str("id")!!)!!
            val child = runBlocking { fixture.runtime.spawn(parentRecord, compiled, "fork", "child-work") }
            val childRecord = fixture.store.get("agent", child)!!
            val scheduleId = fixture.runtime.schedule(childRecord, "later", 0)
            runBlocking { fixture.runtime.stopAgent(parentRecord, child) }
            assertEquals("canceled", fixture.store.get("schedule", scheduleId)!!.data.str("state"))
            fixture.store.put(
                "schedule", scheduleId,
                JsonObject(fixture.store.get("schedule", scheduleId)!!.data + ("state" to JsonPrimitive("scheduled"))),
                fixture.owner.orgId, fixture.project,
            )
            runBlocking { Maintenance(fixture.service, fixture.runtime, HttpFetch(true)).runOnce() }
            assertEquals("failed", fixture.store.get("schedule", scheduleId)!!.data.str("state"))
        }
    }

    @Test fun cancelPollAuthenticationDoesNotWriteMachineRow() {
        val dir = Files.createTempDirectory("autodev-p2-cancel-auth")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val boot = service.bootstrap("owner@example.com", "password", "acme")
        val owner = service.authenticate("Bearer ${boot.str("token")}")
        val machine = service.createMachine(owner, "cancel-box")
        val token = machine.str("token")!!
        service.authenticateMachine(token)
        val before = store.get("machine", machine.str("id")!!)!!
        Thread.sleep(5)
        repeat(20) { service.authenticateMachine(token, touch = false) }
        val after = store.get("machine", machine.str("id")!!)!!
        assertEquals(before.updatedAt, after.updatedAt)
        assertEquals(before.data, after.data)
        store.close()
    }
}

private class RuntimeFixture(
    val store: PlatformStore,
    val sessions: SqliteDurableStore,
    val service: PlatformService,
    val runtime: PlatformRuntime,
    val owner: Principal,
    val project: String,
) : AutoCloseable {
    override fun close() {
        runtime.close()
        sessions.close()
        store.close()
    }
}

private fun withRuntime(prefix: String, hang: Boolean = false, block: (RuntimeFixture) -> Unit) {
    val dir = Files.createTempDirectory(prefix)
    val store = PlatformStore.open(dir.resolve("platform.db"))
    val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
    val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
    val runtime = PlatformRuntime(service, sessions, HttpFetch(true), ModelStream { _, _ ->
        if (hang) awaitCancellation()
        Message.assistant(Model("faux-1", "local", "openai-completions"), listOf(textBlock("done")))
    })
    val boot = service.bootstrap("owner@example.com", "password", "acme")
    val owner = service.authenticate("Bearer ${boot.str("token")}")
    RuntimeFixture(store, sessions, service, runtime, owner, boot.str("project_id")!!).use(block)
}

private fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.content
private fun JsonObject.int(key: String) = (this[key] as? JsonPrimitive)?.content?.toIntOrNull()
private fun JsonObject.long(key: String) = (this[key] as? JsonPrimitive)?.content?.toLongOrNull()
