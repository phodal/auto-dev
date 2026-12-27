package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.coding.session.JsSessionManager
import kotlin.js.json

private val sessionReads = listOf(
    "getCwd", "getSessionDir", "getSessionId", "getSessionFile", "getLeafId",
    "getLeafEntry", "getEntry", "getLabel", "getBranch", "buildContextEntries", "buildSessionProjection",
    "getHeader", "getEntries", "getTree", "getSessionName",
)

// Clone JSON-like values without walking session getters or serializing the manager.
internal fun snapshotValue(value: dynamic): dynamic {
    if (value == null || jsTypeOf(value) != "object") return value
    return js("structuredClone")(value)
}

// Catalog headers and caller-supplied keys must not reach tools or scripts.
internal fun publicModel(model: dynamic): dynamic {
    if (model == null) return model
    val copy: dynamic = snapshotValue(model)
    js("delete copy.headers; delete copy.apiKey; delete copy.env; delete copy.authorization")
    return copy
}

// Only the registered extension sees this copy. A host's own router can use catalog identity.
internal fun publicRouteRequest(request: dynamic): dynamic {
    val snapshot: dynamic = json("model" to publicModel(request.model))
    for (key in listOf("reason", "thinkingLevel", "messages", "state")) {
        if (request[key] !== undefined) snapshot[key] = snapshotValue(request[key])
    }
    if (request.signal != null) snapshot.signal = request.signal
    for (key in listOf("previous", "failed")) {
        val source = request[key] ?: continue
        val item: dynamic = json("model" to publicModel(source.model))
        if (source.thinkingLevel != null) item.thinkingLevel = source.thinkingLevel
        if (source.message != null) item.message = snapshotValue(source.message)
        snapshot[key] = item
    }
    return snapshot
}

// Prompt rendering only needs the identity Pi exposes as SystemPromptModel.
internal fun promptModel(model: dynamic): dynamic {
    if (model == null) return undefined
    val snapshot: dynamic = json()
    snapshot.id = model.id
    snapshot.name = model.name
    snapshot.provider = model.provider
    return snapshot
}

internal fun sessionView(manager: JsSessionManager, guard: () -> Unit): dynamic {
    val view: dynamic = json()
    val snapshot = ::snapshotValue
    for (name in sessionReads) {
        val method = manager.asDynamic()[name]
        view[name] = js("(function (fn) { return function () { guard(); return snapshot(fn.apply(manager, arguments)); }; })")(method)
    }
    return view
}
