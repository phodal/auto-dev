@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.asJs
import cc.unitmesh.autodev.agent.asObject

@JsExport
fun jsToJsonEvent(event: dynamic): dynamic {
    if (event.type != "message_update") return event
    return asJs(toJsonEvent(asObject(event)))
}
