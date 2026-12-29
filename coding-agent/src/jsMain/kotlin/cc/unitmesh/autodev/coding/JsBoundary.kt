package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.*
import cc.unitmesh.autodev.coding.compaction.records
import cc.unitmesh.autodev.coding.session.jsProjection
import kotlin.js.json

internal fun JsAgentSession.sessionHooks() = SessionHooks(
    handles = { phase ->
        val runner = extensionRunner
        runner?.emitBoundary != null && (runner.hasHandlers == null || runner.hasHandlers(phase.wireName) == true)
    },
    onEntry = { entry ->
        agent.state.messages = agent.values.exports(agent.core.state.messages)
        emit(json("type" to "entry_appended", "entry" to asJs(entry)))
    },
    onError = { phase, message ->
        if (extensionRunner?.emitError != null) extensionRunner.emitError(json(
            "event" to phase.wireName, "error" to message, "extensionPath" to "<boundary>"
        ))
    }
) { event, preview ->
    val base = json("type" to event.phase.wireName, "outcome" to event.outcome)
    if (event.phase == BoundaryPhase.TURN_END) {
        base["turnIndex"] = event.turnIndex
        base["message"] = agent.values.export(checkNotNull(event.message))
        base["toolResults"] = agent.values.exports(event.toolResults)
        base["messageEntryId"] = event.messageEntryId
        base["toolResultEntryIds"] = event.toolResultEntryIds.toTypedArray()
    }
    val build: (dynamic) -> dynamic = { entries ->
        val data = preview(records(entries))
        val view = data.projection.jsProjection()
        json(
            "contextEntries" to view.entries, "contextMessages" to view.messages,
            "llmMessages" to agent.values.exports(data.llmMessages),
            "pendingMessages" to agent.values.exports(data.pendingMessages), "canContinue" to data.canContinue
        )
    }
    val result = resolve(extensionRunner.emitBoundary(base, build))
    BoundaryDecision(records(result.entries), result["continue"] == true)
}
