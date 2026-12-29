package cc.unitmesh.autodev.coding

import kotlin.js.Promise
import kotlin.js.json

/** Standalone UI binding. The host owns rendering, timeouts and cancellation. */
internal class JsRunnerUi(private val guard: () -> Unit) {
    var emit: ((dynamic) -> Promise<dynamic>)? = null
    private val empty: dynamic = buildEmpty()
    var current: dynamic = empty
        private set
    val bound: Boolean get() = current !== empty
    private var depth = 0
    private var activePrompt: dynamic = null

    fun bind(ui: dynamic) {
        current = if (ui == null) empty else wrap(ui)
    }

    fun release() {
        emit = null
        current = empty
        activePrompt = null
    }

    private fun buildEmpty(): dynamic {
        val ui: dynamic = json()
        for (name in listOf("select", "input", "editor", "custom")) {
            ui[name] = { guard(); Promise.resolve<dynamic>(undefined) }
        }
        ui.confirm = { guard(); Promise.resolve(false) }
        for (name in listOf(
            "notify", "setStatus", "setWorkingMessage", "setWorkingVisible", "setWorkingIndicator",
            "setHiddenThinkingLabel", "setWidget", "setFooter", "setHeader", "setTitle", "pasteToEditor",
            "setEditorText", "addAutocompleteProvider", "setEditorComponent", "setToolsExpanded"
        )) ui[name] = { guard() }
        ui.onTerminalInput = {
            guard()
            val stop: () -> Unit = {}
            stop
        }
        ui.getEditorText = { guard(); "" }
        ui.getEditorComponent = { guard(); undefined }
        ui.getAllThemes = { guard(); emptyArray<dynamic>() }
        ui.getTheme = { guard(); undefined }
        ui.setTheme = { guard(); json("success" to false, "error" to "UI not available") }
        ui.getToolsExpanded = { guard(); false }
        return ui
    }

    private fun wrap(host: dynamic): dynamic {
        val wrapped = guardedContext(host, guard)
        fun install(kind: String, callback: dynamic) {
            if (jsTypeOf(host[kind]) == "function") {
                js("Object").defineProperty(wrapped, kind, json("value" to callback, "enumerable" to true))
            }
        }
        for (kind in listOf("select", "confirm", "input")) {
            install(kind, { title: dynamic, value: dynamic, options: dynamic ->
                prompt(kind, title) { host[kind].call(host, title, value, options) }
            })
        }
        install("editor", { title: dynamic, prefill: dynamic ->
            prompt("editor", title) { host.editor(title, prefill) }
        })
        install("custom", { factory: dynamic, options: dynamic ->
            prompt("custom", undefined) { host.custom(factory, options) }
        })
        return wrapped
    }

    private fun prompt(kind: String, title: dynamic, run: () -> dynamic): Promise<dynamic> {
        try {
            guard()
        } catch (failure: dynamic) {
            return Promise.reject(failure)
        }
        if (depth++ == 0) {
            activePrompt = json("reason" to "ui_prompt", "kind" to kind)
            if (title != null && title != "") activePrompt.title = title
            notify("ui_prompt_start")
        }
        val pending = try {
            Promise.resolve<dynamic>(run())
        } catch (failure: dynamic) {
            Promise.reject(failure)
        }
        return pending.finally {
            if (--depth == 0) {
                notify("ui_prompt_end")
                activePrompt = null
            }
        }
    }

    private fun notify(type: String) {
        if (emit == null) return
        val event = js("Object").assign(json("type" to type), activePrompt)
        js("queueMicrotask")({
            // The shared dispatcher reports handler failures. A release can race an awaited handler.
            emit?.invoke(event)?.catch<dynamic> { undefined }
        })
    }
}
