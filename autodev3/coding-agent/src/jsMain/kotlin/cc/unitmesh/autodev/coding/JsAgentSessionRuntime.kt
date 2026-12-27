@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.asObject
import cc.unitmesh.autodev.agent.resolve
import cc.unitmesh.autodev.agent.startPromise
import cc.unitmesh.autodev.ai.Model
import cc.unitmesh.autodev.coding.session.*
import kotlin.js.Promise
import kotlin.js.json

@JsExport
fun jsInitializeSelection(
    manager: JsSessionManager, model: dynamic, requested: dynamic, perModel: dynamic, default: dynamic
): String = manager.current().initializeSelection(
    if (model == null) null else Model(asObject(model)),
    requested as? String, perModel as? String, default as? String
)

private class Binding(
    val session: JsAgentSession,
    val services: dynamic,
    val diagnostics: Array<dynamic>,
    val fallback: dynamic,
    private val beforeInvalidate: () -> Unit,
    private val settleWrites: suspend (dynamic) -> Unit
) : RuntimeSession {
    override suspend fun abortAndWait() { resolve(session.abort()) }

    override suspend fun shutdown(reason: SessionChange, target: String?) {
        val event = json("type" to "session_shutdown", "reason" to reason.name.lowercase()).asDynamic()
        if (reason != SessionChange.QUIT) event.targetSessionFile = target ?: undefined
        resolve(session._emitExtensionEvent(event))
        beforeInvalidate()
    }

    override fun invalidate() = session.dispose()
    override suspend fun settle() = settleWrites(services.modelRuntime)
}

/** Factories provide resources for each cwd. Session ownership stays in the shared runtime. */
@JsExport
class JsAgentSessionRuntime(
    initial: JsAgentSession,
    services: dynamic,
    private val factory: dynamic,
    diagnostics: Array<dynamic>,
    fallback: dynamic,
    private val files: dynamic
) {
    private var rebind: dynamic = undefined
    private var beforeInvalidate: dynamic = undefined
    private val reported = mutableSetOf<Pair<String, String>>()
    private val retired = mutableSetOf<dynamic>()
    private val lifecycle = AgentSessionRuntime(binding(initial, services, diagnostics, fallback)) { previous, next ->
        val runtime = previous.services.modelRuntime
        if (runtime?.dispose != null && runtime !== next.services.modelRuntime) {
            // Do not delay a switch for an in-flight credential write, but await it on exit.
            val pending = runtime.dispose()
            if (pending?.then != null) {
                retired.add(pending)
                pending.then({ _: dynamic -> retired.remove(pending) }, { _: dynamic -> Unit })
            }
        }
    }

    private fun binding(
        session: JsAgentSession, services: dynamic, diagnostics: Array<dynamic>?, fallback: dynamic
    ) = Binding(session, services, diagnostics ?: emptyArray(), fallback, {
        if (beforeInvalidate != null) beforeInvalidate()
    }) { runtime ->
        val writes = retired.toMutableList()
        if (runtime?.settleCredentialWrites != null) writes.add(runtime.settleCredentialWrites())
        val settled: Array<dynamic> = resolve(js("Promise").allSettled(writes.toTypedArray()))
        retired.clear()
        for (write in settled) {
            if (write.status == "rejected") error(write.reason?.message as? String ?: "Credential write failed")
        }
    }

    val session get() = lifecycle.current.session
    val services: dynamic get() = lifecycle.current.services
    val cwd: String get() = services.cwd
    val diagnostics get() = lifecycle.current.diagnostics
    val modelFallbackMessage: dynamic get() = lifecycle.current.fallback

    fun takeUnreportedDiagnostics(): Array<dynamic> =
        diagnostics.filter { reported.add((it.type as String) to (it.message as String)) }.toTypedArray()

    fun setRebindSession(callback: dynamic = undefined) { rebind = callback }
    fun setBeforeSessionInvalidate(callback: dynamic = undefined) { beforeInvalidate = callback }

    private suspend fun replace(
        reason: SessionChange,
        event: dynamic,
        options: dynamic,
        destination: () -> JsSessionManager
    ): Boolean = lifecycle.replace(prepare = { previous ->
        val runner = previous.session.extensionRunner
        if (runner?.emit != null && (runner.hasHandlers == null || runner.hasHandlers(event.type) == true)) {
            val answer = resolve(runner.emit(event))
            if (answer?.cancel == true) return@replace null
        }
        val manager = destination()
        val start = json("type" to "session_start", "reason" to reason.name.lowercase(),
            "previousSessionFile" to previous.session.sessionFile)
        SessionReplacement(reason, manager.getSessionFile() as? String) {
            val parameters = json(
                "cwd" to manager.getCwd(), "agentDir" to previous.services.agentDir,
                "sessionManager" to manager, "sessionStartEvent" to start
            ).asDynamic()
            if (reason == SessionChange.RESUME && options?.projectTrustContextFactory != null) {
                parameters.projectTrustContext = options.projectTrustContextFactory(manager.getCwd())
            }
            val result = resolve(factory(parameters))
            check(result.session !== previous.session) { "The factory returned the previous session" }
            binding(result.session, result.services, result.diagnostics, result.modelFallbackMessage)
        }
    }, rebind = { next ->
        if (reason == SessionChange.NEW && options?.setup != null) {
            resolve(options.setup(next.session.sessionManager))
            next.session.refreshContext()
        }
        if (rebind != null) resolve(rebind(next.session))
        if (options?.withSession != null) resolve(options.withSession(next.session.createReplacedSessionContext()))
    })

    private fun beforeSwitch(reason: SessionChange, file: dynamic = undefined) =
        json("type" to "session_before_switch", "reason" to reason.name.lowercase(), "targetSessionFile" to file)

    fun newSession(options: dynamic = undefined): Promise<dynamic> = startPromise {
        val changed = replace(SessionChange.NEW, beforeSwitch(SessionChange.NEW), options) {
            val old = session.sessionManager
            val next = if (old.isPersisted()) jsSessionCreate(cwd, old.getCustomSessionDir()) else jsSessionInMemory(cwd)
            if (options?.parentSession != null) next.newSession(json("parentSession" to options.parentSession))
            next
        }
        json("cancelled" to !changed)
    }

    private fun open(path: String, override: dynamic): JsSessionManager {
        val next = jsSessionOpen(path, session.sessionManager.getCustomSessionDir(), override)
        files.assertSessionCwdExists(next, cwd)
        return next
    }

    fun switchSession(path: String, options: dynamic = undefined): Promise<dynamic> = startPromise {
        val changed = replace(SessionChange.RESUME, beforeSwitch(SessionChange.RESUME, path), options) {
            open(path, options?.cwdOverride)
        }
        json("cancelled" to !changed)
    }

    fun importFromJsonl(inputPath: String, cwdOverride: dynamic = undefined): Promise<dynamic> = startPromise {
        val plan = files.planImport(inputPath, session.sessionManager.getSessionDir())
        val changed = replace(SessionChange.RESUME, beforeSwitch(SessionChange.RESUME, plan.path), undefined) {
            plan.copy()
            try {
                open(plan.path, cwdOverride)
            } catch (error: Throwable) {
                plan.undo()
                throw error
            }
        }
        json("cancelled" to !changed)
    }

    private fun branch(leafId: String?): JsSessionManager {
        val manager = session.sessionManager
        if (!manager.isPersisted()) {
            if (leafId == null) return jsSessionInMemory(cwd)
            val entries = manager.current().branchedEntries(leafId, null)
            return JsSessionManager(SessionManager.inMemory(cwd, entries = entries))
        }
        val parent = checkNotNull(manager.getSessionFile() as? String) { "Persisted session is missing a session file" }
        val directory = manager.getCustomSessionDir()
        if (leafId == null) return jsSessionCreate(cwd, directory, json("parentSession" to parent))
        check(host().existsSync(parent) == true) {
            "This session has not been saved yet. Send a message before cloning or forking it."
        }
        val next = jsSessionOpen(parent, directory, cwd)
        check(next.createBranchedSession(leafId) != null) { "Failed to create forked session" }
        return next
    }

    fun fork(entryId: String, options: dynamic = undefined): Promise<dynamic> = startPromise {
        val position = options?.position as? String ?: "before"
        val event = json("type" to "session_before_fork", "entryId" to entryId, "position" to position)
        var selected: String? = null
        val changed = replace(SessionChange.FORK, event, options) {
            val target = session.sessionManager.current().forkTarget(entryId, at = position == "at")
            selected = target.selectedText
            branch(target.leafId)
        }
        if (changed) json("cancelled" to false, "selectedText" to (selected ?: undefined))
        else json("cancelled" to true)
    }

    fun dispose(): Promise<dynamic> = startPromise { lifecycle.dispose(); undefined }
}
