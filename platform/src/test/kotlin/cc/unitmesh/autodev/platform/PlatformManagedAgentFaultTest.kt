package cc.unitmesh.autodev.platform

import cc.unitmesh.autodev.ai.Message
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.ai.ModelStream
import cc.unitmesh.autodev.ai.StopReason
import cc.unitmesh.autodev.ai.textBlock
import cc.unitmesh.autodev.storage.sqlite.SqliteDurableStore
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlatformManagedAgentFaultTest {
    private val model = Model("faux-1", "local", "openai-completions")

    @Test fun apiAcceptThenRestartDoesNotLoseOrDuplicateTheRun() {
        val dir = Files.createTempDirectory("fault-restart")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val boot = bootstrap(store, dir)
        val firstSessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val first = PlatformRuntime(boot.service, firstSessions, HttpFetch(true), reply("kept"))
        val agent = launch(first, boot, """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""")
        kotlinx.coroutines.runBlocking {
            first.submit(boot.principal, boot.project, agent, "req-keep", "hello", "enqueue")
        }
        assertEquals("req-keep", store.get("input", "req-keep")!!.id)
        first.close()

        val secondSessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val second = PlatformRuntime(boot.service, secondSessions, HttpFetch(true), reply("kept"))
        kotlinx.coroutines.runBlocking {
            second.drainOnce()
            val duplicate = second.submit(boot.principal, boot.project, agent, "req-keep", "hello", "enqueue")
            assertEquals(true, duplicate.bool("duplicate"))
            second.drainOnce()
            val facts = second.runFacts(boot.principal, boot.project, agent, "req-keep")
            assertEquals("COMPLETED", facts.str("status"))
            assertEquals(true, facts.bool("run_completed"))
        }
        assertEquals(1, store.list("input", projectId = boot.project).count { it.id == "req-keep" })
        second.close()
        store.close()
    }

    @Test fun modelCrashMidTurnKeepsHistoryAndHonorsCrashLoopCap() {
        val dir = Files.createTempDirectory("fault-model")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val boot = bootstrap(store, dir)
        val calls = AtomicInteger()
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val runtime = PlatformRuntime(boot.service, sessions, HttpFetch(true), ModelStream { _, _ ->
            if (calls.incrementAndGet() == 1) {
                entered.complete(Unit)
                awaitCancellation()
            }
            Message.assistant(model, listOf(textBlock("recovered")))
        }, maxAttempts = 3)
        val agent = launch(runtime, boot, """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""")
        kotlinx.coroutines.runBlocking {
            runtime.submit(boot.principal, boot.project, agent, "req-crash", "hello", "enqueue")
            coroutineScope {
                val running = async(Dispatchers.Default) { runtime.drainOnce() }
                entered.await()
                running.cancel()
                running.join()
            }
            runtime.drainOnce()
            val facts = runtime.runFacts(boot.principal, boot.project, agent, "req-crash")
            assertEquals("COMPLETED", facts.str("status"))
            assertTrue(calls.get() >= 2)
            assertEquals(1, sessions.readEntries(agent).count { (it.entry["message"] as? kotlinx.serialization.json.JsonObject)?.str("role") == "user" })
        }
        runtime.close()

        val loopCalls = AtomicInteger()
        val loopSessions = SqliteDurableStore.open(dir.resolve("loop.db"))
        val looping = PlatformRuntime(boot.service, loopSessions, HttpFetch(true), ModelStream { _, _ ->
            loopCalls.incrementAndGet()
            awaitCancellation()
        }, maxAttempts = 2, leaseTtlMillis = 150)
        val loopAgent = launch(looping, boot, """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""")
        kotlinx.coroutines.runBlocking {
            looping.submit(boot.principal, boot.project, loopAgent, "req-loop", "hello", "enqueue")
            repeat(2) { attempt ->
                coroutineScope {
                    val started = kotlinx.coroutines.CompletableDeferred<Unit>()
                    val running = async(Dispatchers.Default) {
                        runCatching { looping.drainOnce() }
                    }
                    val deadline = System.currentTimeMillis() + 2_000
                    while (loopCalls.get() < attempt + 1 && System.currentTimeMillis() < deadline) delay(10)
                    started.complete(Unit)
                    running.cancel()
                    running.join()
                }
            }
            looping.drainOnce()
            val capped = looping.supervisor.status(loopAgent, boot.principal.userId!!, "req-loop")?.status
            assertEquals("FAILED", capped)
            looping.drainOnce()
            assertEquals("FAILED", looping.supervisor.status(loopAgent, boot.principal.userId!!, "req-loop")?.status)
            assertEquals(2, loopCalls.get())
        }
        looping.close()
        store.close()
    }

    @Test fun lostWriteReceiptEntersUnknownAndDoesNotRewrite() {
        val dir = Files.createTempDirectory("fault-receipt")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val boot = bootstrap(store, dir)
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val runtime = PlatformRuntime(boot.service, sessions, HttpFetch(true), ModelStream { request, _ ->
            val lastUser = request.messages.indexOfLast { it.role == "user" }
            val lastUserText = request.messages.getOrNull(lastUser)?.text.orEmpty()
            val answered = lastUser >= 0 && request.messages.drop(lastUser + 1).any { it.role == "toolResult" }
            when {
                lastUserText.contains("write later") && !answered -> Message.assistant(model, listOf(buildJsonObject {
                    put("type", "toolCall"); put("id", "w3"); put("name", "write")
                    put("arguments", buildJsonObject { put("path", "note3.txt"); put("content", "later") })
                }), StopReason.TOOL_USE)
                lastUserText.contains("write again") && !answered -> Message.assistant(model, listOf(buildJsonObject {
                    put("type", "toolCall"); put("id", "w2"); put("name", "write")
                    put("arguments", buildJsonObject { put("path", "note2.txt"); put("content", "twice") })
                }), StopReason.TOOL_USE)
                request.messages.none { it.role == "toolResult" } -> Message.assistant(model, listOf(buildJsonObject {
                    put("type", "toolCall"); put("id", "w1"); put("name", "write")
                    put("arguments", buildJsonObject { put("path", "note.txt"); put("content", "once") })
                }), StopReason.TOOL_USE)
                else -> Message.assistant(model, listOf(textBlock("wrote")))
            }
        })
        runtime.loseWriteReceipt = true
        val agent = launch(runtime, boot, """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"write":{"permission":{"mode":"always_allow"}}}}""")
        val workspace = java.nio.file.Path.of(store.get("agent", agent)!!.data.str("workspace")!!)
        kotlinx.coroutines.runBlocking {
            runtime.submit(boot.principal, boot.project, agent, "req-write", "write it", "enqueue")
            runCatching { runtime.drainOnce() }
            assertEquals("UNKNOWN", runtime.supervisor.status(agent, boot.principal.userId!!, "req-write")?.status)
            assertEquals("once", Files.readString(workspace.resolve("note.txt")))
            runtime.loseWriteReceipt = false
            runtime.drainOnce()
            assertEquals("UNKNOWN", runtime.supervisor.status(agent, boot.principal.userId!!, "req-write")?.status)
            assertEquals("once", Files.readString(workspace.resolve("note.txt")))
            runtime.submit(boot.principal, boot.project, agent, "req-next", "after", "enqueue")
            runtime.drainOnce()
            assertEquals("queued", store.get("input", "req-next")!!.data.str("state"))
            runtime.reconcileUnknown(boot.principal, boot.project, agent, "req-write", "failed", "checked disk")
            runtime.drainOnce()
            runtime.drainOnce()
            assertEquals("delivered", store.get("input", "req-next")!!.data.str("state"))
            assertEquals("COMPLETED", runtime.supervisor.status(agent, boot.principal.userId!!, "req-next")?.status)
            runtime.loseWriteReceipt = true
            runtime.submit(boot.principal, boot.project, agent, "req-write-2", "write again", "enqueue")
            runCatching { runtime.drainOnce() }
            assertEquals("UNKNOWN", runtime.supervisor.status(agent, boot.principal.userId!!, "req-write-2")?.status)
            assertEquals("twice", Files.readString(workspace.resolve("note2.txt")))
            runtime.drainOnce()
            assertEquals("UNKNOWN", runtime.supervisor.status(agent, boot.principal.userId!!, "req-write-2")?.status)
            assertEquals("twice", Files.readString(workspace.resolve("note2.txt")))
            runtime.reconcileUnknown(boot.principal, boot.project, agent, "req-write-2", "failed", "checked disk")
            runtime.loseWriteReceipt = false
            runtime.crashBeforeWriteReceipt = true
            runtime.writeEntered = kotlinx.coroutines.CompletableDeferred()
            runtime.submit(boot.principal, boot.project, agent, "req-write-3", "write later", "enqueue")
            coroutineScope {
                val running = async(Dispatchers.Default) { runCatching { runtime.drainOnce() } }
                runtime.writeEntered!!.await()
                running.cancel()
                running.join()
            }
            runtime.crashBeforeWriteReceipt = false
            runtime.drainOnce()
            assertEquals("UNKNOWN", runtime.supervisor.status(agent, boot.principal.userId!!, "req-write-3")?.status)
        }
        runtime.close()
        store.close()
    }

    @Test fun takeoverRejectsThePreviousExecutorAndHeartbeatDoesNotSchedule() {
        val dir = Files.createTempDirectory("fault-takeover")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val boot = bootstrap(store, dir)
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val releaseFirst = kotlinx.coroutines.CompletableDeferred<Unit>()
        val first = PlatformRuntime(boot.service, sessions, HttpFetch(true), ModelStream { _, _ ->
            entered.complete(Unit)
            releaseFirst.await()
            Message.assistant(model, listOf(textBlock("late-write")))
        }, leaseTtlMillis = 200, leaseHeartbeat = false)
        val agent = launch(first, boot, """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""")
        kotlinx.coroutines.runBlocking {
            first.submit(boot.principal, boot.project, agent, "req-run", "hello", "enqueue")
            coroutineScope {
                val running = async(Dispatchers.Default) { runCatching { first.drainOnce() } }
                entered.await()
                Maintenance(boot.service, first, HttpFetch(true)).runOnce()
                val mid = first.supervisor.status(agent, boot.principal.userId!!, "req-run")?.status
                assertEquals("RUNNING", mid)
                val blocked = PlatformRuntime(boot.service, sessions, HttpFetch(true), reply("should-not-run"))
                assertEquals(0, blocked.drainOnce())
                assertEquals("RUNNING", first.supervisor.status(agent, boot.principal.userId!!, "req-run")?.status)
                delay(350)
                val second = PlatformRuntime(boot.service, SqliteDurableStore.open(dir.resolve("sessions.db")), HttpFetch(true), reply("taken-over"))
                second.drainOnce()
                assertEquals("COMPLETED", second.supervisor.status(agent, boot.principal.userId!!, "req-run")?.status)
                releaseFirst.complete(Unit)
                val late = running.await()
                assertTrue(late.isFailure, "late write from the previous executor must be rejected")
                assertEquals("COMPLETED", second.supervisor.status(agent, boot.principal.userId!!, "req-run")?.status)
                assertEquals(1, sessions.readEntries(agent).count { (it.entry["message"] as? kotlinx.serialization.json.JsonObject)?.str("role") == "user" })
                second.close()
            }
        }
        first.close()
        store.close()
    }

    @Test fun approvalSurvivesReplicaSwitchAndRejectsASecondDecision() = testApplication {
        val dir = Files.createTempDirectory("fault-approval")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val runtime = PlatformRuntime(service, sessions, HttpFetch(true), ModelStream { request, _ ->
            if (request.messages.none { it.role == "toolResult" }) {
                Message.assistant(model, listOf(buildJsonObject {
                    put("type", "toolCall"); put("id", "c1"); put("name", "get_current_time"); put("arguments", buildJsonObject { })
                }), StopReason.TOOL_USE)
            } else Message.assistant(model, listOf(textBlock("approved-run")))
        })
        application { platformApi(service, runtime) }
        val bootJson = platformJson.parseToJsonElement(
            client.post("/api/v1/bootstrap") {
                contentType(ContentType.Application.Json)
                setBody("""{"email":"owner@example.com","password":"password","org_name":"acme"}""")
            }.bodyAsText()
        ).jsonObject
        val token = bootJson.str("token")!!
        val org = bootJson.str("org_id")!!
        val project = bootJson.str("project_id")!!
        val config = platformJson.parseToJsonElement(
            client.post("/api/v1/orgs/$org/projects/$project/agent-configs") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody("""{"source":${quote("""{"instruction":"help","model":{"provider_config":"local","name":"faux-1"},"tools":{"get_current_time":{"permission":{"mode":"always_ask"}}}}""")},"source_format":"json"}""")
            }.bodyAsText()
        ).jsonObject
        val agent = platformJson.parseToJsonElement(
            client.post("/api/v1/orgs/$org/projects/$project/agents") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody("""{"config":"${config.str("id")}","message":"what time"}""")
            }.bodyAsText()
        ).jsonObject
        coroutineScope {
            val drain = async(Dispatchers.Default) { runtime.drainOnce() }
            waitUntil(3_000) { store.list("interaction", projectId = project).any { it.data.str("state") == "open" } }
            val interaction = store.list("interaction", projectId = project).first { it.data.str("state") == "open" }
            val replica = PlatformRuntime(service, sessions, HttpFetch(true), reply("unused"))
            replica.resolveInteraction(
                Principal("user", "owner", org, bootJson.str("user_id") ?: "owner", "owner"),
                project, interaction.id, true, "yes",
            )
            val again = replica.resolveInteraction(
                Principal("user", "owner", org, bootJson.str("user_id") ?: "owner", "owner"),
                project, interaction.id, true, "yes",
            )
            assertEquals("resolved", again.str("state"))
            val conflict = assertFailsWith<PlatformException> {
                replica.resolveInteraction(
                    Principal("user", "owner", org, bootJson.str("user_id") ?: "owner", "owner"),
                    project, interaction.id, false, "no",
                )
            }
            assertEquals(409, conflict.status)
            drain.await()
            runtime.drainOnce()
        }
        assertEquals(1, store.list("interaction", projectId = project).count { it.data.str("state") == "resolved" })
        runtime.close()
        store.close()
    }

    @Test fun cancelAndCompleteRaceKeepsASingleTerminalState() {
        val dir = Files.createTempDirectory("fault-cancel")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val boot = bootstrap(store, dir)
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val runtime = PlatformRuntime(boot.service, sessions, HttpFetch(true), ModelStream { _, _ ->
            entered.complete(Unit)
            release.await()
            Message.assistant(model, listOf(textBlock("done")))
        })
        val agent = launch(runtime, boot, """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""")
        kotlinx.coroutines.runBlocking {
            runtime.submit(boot.principal, boot.project, agent, "req-race", "hello", "enqueue")
            coroutineScope {
                val drain = async(Dispatchers.Default) { runtime.drainOnce() }
                entered.await()
                assertEquals("RUNNING", runtime.supervisor.status(agent, boot.principal.userId!!, "req-race")?.status)
                val cancel = async(Dispatchers.Default) {
                    runtime.cancelInput(boot.principal, boot.project, agent, "req-race")
                }
                kotlinx.coroutines.withTimeout(3_000) { cancel.await() }
                release.complete(Unit)
                kotlinx.coroutines.withTimeout(5_000) { drain.await() }
            }
            runtime.drainOnce()
            val status = runtime.supervisor.status(agent, boot.principal.userId!!, "req-race")?.status
            assertTrue(status == "COMPLETED" || status == "CANCELLED", status)
            runtime.drainOnce()
            assertEquals(status, runtime.supervisor.status(agent, boot.principal.userId!!, "req-race")?.status)
        }
        runtime.close()
        store.close()
    }

    @Test fun offlineRemoteMachineFailsWithoutMigratingWorkspace() = testApplication {
        val dir = Files.createTempDirectory("fault-offline")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val runtime = PlatformRuntime(service, sessions, HttpFetch(true), reply("done"))
        application { platformApi(service, runtime) }
        val boot = platformJson.parseToJsonElement(
            client.post("/api/v1/bootstrap") {
                contentType(ContentType.Application.Json)
                setBody("""{"email":"owner@example.com","password":"password","org_name":"acme"}""")
            }.bodyAsText()
        ).jsonObject
        val token = boot.str("token")!!
        val org = boot.str("org_id")!!
        val project = boot.str("project_id")!!
        suspend fun authed(path: String, body: String) = client.post(path) {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        val machine = platformJson.parseToJsonElement(authed("/api/v1/orgs/$org/machines", """{"name":"offline-box"}""").bodyAsText()).jsonObject
        authed("/api/v1/orgs/$org/projects/$project/grants", """{"kind":"machine","resource_id":"${machine.str("id")}"}""")
        val config = platformJson.parseToJsonElement(
            authed(
                "/api/v1/orgs/$org/projects/$project/agent-configs",
                """{"source":${quote("""{"instruction":"x","model":{"provider_config":"local","name":"faux-1"},"machine_sources":[{"machine_name":"offline-box"}]}""")},"source_format":"json"}""",
            ).bodyAsText()
        ).jsonObject
        val launch = authed("/api/v1/orgs/$org/projects/$project/agents", """{"config":"${config.str("id")}"}""")
        assertEquals(HttpStatusCode.Conflict, launch.status)
        assertTrue(launch.bodyAsText().contains("offline"))
        assertTrue(launch.bodyAsText().contains("cannot be recovered"))
        runtime.close()
        store.close()
    }

    @Test fun completedRunIsNotMarkedDeliveredOrVerifiedWhenThoseStepsFail() {
        val dir = Files.createTempDirectory("fault-facts")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val boot = bootstrap(store, dir)
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val runtime = PlatformRuntime(boot.service, sessions, HttpFetch(true), reply("done"))
        val agent = launch(runtime, boot, """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""")
        kotlinx.coroutines.runBlocking {
            val emptyInput = assertFailsWith<PlatformException> {
                runtime.submit(boot.principal, boot.project, agent, "req-empty", "", "enqueue")
            }
            assertEquals(400, emptyInput.status)
            runtime.submit(boot.principal, boot.project, agent, "req-facts", "hello", "enqueue")
            runtime.drainOnce()
            val after = runtime.runFacts(boot.principal, boot.project, agent, "req-facts")
            assertEquals(true, after.bool("run_completed"))
            assertEquals(false, after.bool("artifact_delivered"))
            assertEquals(false, after.bool("verification_passed"))
            val empty = assertFailsWith<PlatformException> {
                runtime.deliverRunArtifact(boot.principal, boot.project, agent, "req-facts", "out.txt", ByteArray(0))
            }
            assertEquals(400, empty.status)
            runtime.persistArtifact = { _, _, _, _ -> error("uploader unavailable") }
            val delivery = assertFailsWith<PlatformException> {
                runtime.deliverRunArtifact(boot.principal, boot.project, agent, "req-facts", "out.txt", "ok".toByteArray())
            }
            assertEquals(502, delivery.status)
            runtime.persistArtifact = null
            val missingEvidence = assertFailsWith<PlatformException> {
                runtime.verifyRun(boot.principal, boot.project, agent, "req-facts", buildJsonObject { put("passed", false) })
            }
            assertEquals(400, missingEvidence.status)
            val verify = assertFailsWith<PlatformException> {
                runtime.verifyRun(
                    boot.principal, boot.project, agent, "req-facts",
                    buildJsonObject {
                        put("passed", false)
                        put("verifier", "ci")
                        put("evidence_ref", "checks/1")
                        put("checked_at", "2027-01-02T00:00:00Z")
                    },
                )
            }
            assertEquals(409, verify.status)
            val facts = runtime.runFacts(boot.principal, boot.project, agent, "req-facts")
            assertEquals(true, facts.bool("run_completed"))
            assertEquals(false, facts.bool("artifact_delivered"))
            assertEquals(false, facts.bool("verification_passed"))
            val rejected = assertFailsWith<PlatformException> {
                runtime.submit(
                    boot.principal, boot.project, agent, "req-native", "need native", "enqueue",
                    requiredCapabilities = buildJsonObject { put("live_recovery", "native_session") },
                )
            }
            assertEquals(409, rejected.status)
            val caps = runtime.environmentCapabilities(boot.principal, boot.project, agent)
            assertEquals(true, caps.bool("history_recovery"))
            assertEquals(true, caps.bool("logical_recovery"))
            assertEquals("semantic_continuation", caps.str("live_recovery"))
            assertEquals(true, caps.bool("side_effect_safe_recovery"))
            assertEquals(false, caps.bool("credential_egress"))
            assertEquals(false, caps.bool("network_isolation"))
        }
        runtime.close()
        store.close()
    }

    @Test fun busyModesStayExplicitAndFollowUpDoesNotJumpTheQueue() {
        val dir = Files.createTempDirectory("fault-modes")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val boot = bootstrap(store, dir)
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val runtime = PlatformRuntime(boot.service, sessions, HttpFetch(true), ModelStream { _, _ ->
            entered.complete(Unit)
            awaitCancellation()
        })
        val agent = launch(runtime, boot, """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""")
        kotlinx.coroutines.runBlocking {
            runtime.submit(boot.principal, boot.project, agent, "req-head", "hello", "enqueue")
            coroutineScope {
                val running = async(Dispatchers.Default) { runtime.drainOnce() }
                entered.await()
                val follow = runtime.submit(boot.principal, boot.project, agent, "req-follow", "later", "follow_up")
                val queued = runtime.submit(boot.principal, boot.project, agent, "req-enqueue", "queued", "enqueue")
                assertEquals("QUEUED", follow.str("status"))
                assertEquals("QUEUED", queued.str("status"))
                assertEquals("follow_up", store.get("input", "req-follow")!!.data.str("mode"))
                assertEquals("enqueue", store.get("input", "req-enqueue")!!.data.str("mode"))
                val steer = runtime.submit(boot.principal, boot.project, agent, "req-steer", "now", "steer")
                assertEquals("next_turn", store.get("input", "req-steer")!!.data.str("mode"))
                assertEquals("delivered", store.get("input", "req-steer")!!.data.str("state"))
                running.cancel()
                running.join()
            }
            runtime.submit(boot.principal, boot.project, agent, "req-cancel", "stop", "cancel")
            assertEquals("cancel", store.get("input", "req-cancel")!!.data.str("mode"))
            val head = runtime.supervisor.status(agent, boot.principal.userId!!, "req-head")?.status
            assertEquals("CANCELLED", head)
        }
        runtime.close()
        store.close()
    }

    @Test fun cancelDuringBlockedModelSettlesWithoutResurrection() {
        val dir = Files.createTempDirectory("fault-inflight-cancel")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val boot = bootstrap(store, dir)
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val runtime = PlatformRuntime(boot.service, sessions, HttpFetch(true), ModelStream { _, _ ->
            entered.complete(Unit)
            awaitCancellation()
        })
        val agent = launch(runtime, boot, """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""")
        kotlinx.coroutines.runBlocking {
            runtime.submit(boot.principal, boot.project, agent, "req-live", "hello", "enqueue")
            coroutineScope {
                val running = async(Dispatchers.Default) { runCatching { runtime.drainOnce() } }
                entered.await()
                val accepted = runtime.cancelInput(boot.principal, boot.project, agent, "req-live")
                assertEquals(true, accepted.bool("cancel_requested"))
                val deadline = System.currentTimeMillis() + 3_000
                while (runtime.supervisor.status(agent, boot.principal.userId!!, "req-live")?.status != "CANCELLED" &&
                    System.currentTimeMillis() < deadline
                ) delay(20)
                running.await()
            }
            runtime.drainOnce()
            runtime.publishCompletedAnswers()
            assertEquals("CANCELLED", runtime.supervisor.status(agent, boot.principal.userId!!, "req-live")?.status)
            runtime.drainOnce()
            assertEquals("CANCELLED", runtime.supervisor.status(agent, boot.principal.userId!!, "req-live")?.status)
        }
        runtime.close()
        store.close()
    }

    @Test fun approvalDeadlineRejectsALateDecision() {
        val dir = Files.createTempDirectory("fault-deadline")
        val store = PlatformStore.open(dir.resolve("platform.db"))
        val boot = bootstrap(store, dir)
        val sessions = SqliteDurableStore.open(dir.resolve("sessions.db"))
        val runtime = PlatformRuntime(boot.service, sessions, HttpFetch(true), reply("done"))
        val agent = launch(runtime, boot, """{"instruction":"help","model":{"provider_config":"local","name":"faux-1"}}""")
        val interactionId = "int-deadline"
        store.put(
            "interaction", interactionId,
            jsonOf("id" to interactionId, "agent_id" to agent, "kind" to "permission", "tool" to "write", "state" to "open", "deadline_at" to 1),
            boot.org, boot.project,
        )
        val expired = assertFailsWith<PlatformException> {
            runtime.resolveInteraction(boot.principal, boot.project, interactionId, true, "late")
        }
        assertEquals(409, expired.status)
        assertEquals("expired", store.get("interaction", interactionId)!!.data.str("state"))
        runtime.close()
        store.close()
    }

    private fun reply(text: String) = ModelStream { _, _ -> Message.assistant(model, listOf(textBlock(text))) }

    private fun launch(runtime: PlatformRuntime, boot: Boot, source: String): String {
        val created = kotlinx.coroutines.runBlocking {
            val stored = boot.service.createConfig(boot.principal, boot.project, source, "json")
            runtime.launch(boot.principal, boot.project, stored.str("id"), null, "")
        }
        return created.str("id")!!
    }

    private fun bootstrap(store: PlatformStore, dir: java.nio.file.Path): Boot {
        val service = PlatformService(store, SecretBox("test-secret-key-material".toByteArray()), MachineHub(), dir, true)
        val boot = kotlinx.coroutines.runBlocking {
            service.bootstrap("owner@example.com", "password", "acme")
        }
        val org = boot.str("org_id")!!
        val project = boot.str("project_id")!!
        val principal = Principal("user", boot.str("user_id") ?: "owner", org, boot.str("user_id") ?: "owner", "owner")
        return Boot(service, principal, org, project)
    }

    private data class Boot(val service: PlatformService, val principal: Principal, val org: String, val project: String)
}

private fun quote(value: String) = platformJson.encodeToString(kotlinx.serialization.json.JsonPrimitive(value))
