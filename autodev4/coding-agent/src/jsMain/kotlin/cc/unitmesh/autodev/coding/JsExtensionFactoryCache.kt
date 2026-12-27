@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.resolve
import cc.unitmesh.autodev.agent.startPromise
import kotlin.js.json

/** Only the optional cached loader reuses code. Each call still creates new extension state. */
@JsExport
class JsExtensionFactoryCache {
    private var context: String? = null
    private var owner: dynamic = null
    private var generation = 0
    private var factories = mutableMapOf<String, dynamic>()

    fun clear() {
        context = null
        owner = null
        generation += 1
        factories = mutableMapOf()
    }

    fun importer(scope: String, identity: dynamic, load: dynamic): dynamic {
        if (context != scope || owner !== identity) {
            clear()
            context = scope
            owner = identity
        }
        // Token matches Pi: a slow import must not republish after clear() or a scope change.
        val token = generation
        val current = factories
        return { source: String ->
            startPromise {
                if (token == generation && current === factories) {
                    val cached = current[source]
                    if (cached != null) return@startPromise json("default" to cached)
                }
                val module = resolve(load(source))
                if (token == generation && current === factories && jsTypeOf(module?.default) == "function") {
                    current[source] = module.default
                }
                module
            }
        }
    }
}
