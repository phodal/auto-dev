@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.coding

import cc.unitmesh.autodev.agent.asObject
import cc.unitmesh.autodev.agent.resolve
import cc.unitmesh.autodev.agent.startPromise
import cc.unitmesh.autodev.ai.Model
import kotlin.js.Date
import kotlin.js.Promise
import kotlin.js.json
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

private class CacheRun(val request: dynamic, val current: () -> Boolean, val plan: CacheSchedule) {
    val ticket = json()
    val controller = js("new AbortController()")
    var timer: dynamic = undefined
    var overridden = false
}

private fun inactive(reason: String): dynamic = json("state" to "inactive", "reason" to reason)
private fun CacheDecision.export(): dynamic = json(
    "phase" to (if (idle) "idle" else "streaming"), "warmCost" to warmCost, "missCost" to missCost,
    "continuationProbability" to continuationProbability, "expectedSavings" to savings,
    "economicsAvailable" to available, "action" to action
)

/** Only the host can enable replay. Never rebuild a replayable request from a saved transcript. */
@JsExport
class JsCacheWarmer(
    private val models: dynamic,
    private val manager: dynamic,
    private val mode: () -> String,
    private val decide: dynamic = undefined
) {
    private var active: CacheRun? = null
    private var stopped = inactive("waiting for first request")
    var onWarmed: dynamic = undefined
    val run: dynamic get() = active?.ticket ?: undefined
    val status: dynamic get() {
        if (mode() == "off") return inactive("cache warming disabled")
        val job = active ?: return stopped
        if (!job.current()) return inactive("conversation context changed")
        val decision = job.plan.evaluate(promptSize())
        if (!decision.available && job.timer != null) return inactive("cache economics unavailable")
        return json("state" to (if (job.timer != null) "scheduled" else "refreshing"),
            "nextWarmAt" to job.plan.nextAt, "decision" to decision.export(), "extensionOverride" to job.overridden)
    }

    private fun promptSize(): Double {
        val branch: Array<dynamic> = manager.getBranch()
        val usage = branch.lastOrNull { it.type == "message" && it.message.role == "assistant" }?.message?.usage
        fun count(key: String) = (if (usage != null) usage[key] as? Number else null)?.toDouble() ?: 0.0
        return count("input") + count("cacheRead") + count("cacheWrite")
    }

    fun start(request: dynamic, isCurrent: () -> Boolean) {
        cancel()
        if (mode() == "off") return stop("cache warming disabled")
        val model = Model(asObject(request.model))
        val params = request.options
        if (!model.canReplayCache(params?.reasoning != null)) return stop("request cannot be replayed safely")
        val retention = params?.cacheRetention as? String ?:
            if (params?.env?.PI_CACHE_RETENTION == "long") "long" else "short"
        if (retention == "none") return stop("request disabled prompt caching")
        val ttl = model.cacheLifetimeMs(retention) ?: return stop("cache lifetime unavailable")
        val job = CacheRun(request, isCurrent, CacheSchedule(model, ttl, Date.now()))
        active = job
        schedule(job)
    }

    fun onAgentSettled() {
        active?.plan?.idle = true
        onModeChanged()
    }

    fun onModeChanged() {
        val job = active ?: return
        when {
            mode() == "off" -> stop("cache warming disabled")
            mode() == "streaming" && job.plan.idle -> stop("agent run settled")
            !job.current() -> stop("conversation context changed")
            else -> job.plan.expired(Date.now())?.let { stop(it) }
        }
    }

    fun cancel() = stop("inactive")

    private fun stop(reason: String) {
        stopped = inactive(reason)
        val old = active ?: return
        active = null
        if (old.timer != null) js("clearTimeout")(old.timer)
        old.controller.abort()
    }

    private fun schedule(job: CacheRun) {
        val now = Date.now()
        job.plan.reschedule(now)
        job.plan.expired(now)?.let { return stop(it) }
        job.overridden = false
        job.timer = js("setTimeout")({ refresh(job.ticket) }, job.plan.nextAt - now)
        if (job.timer?.unref != null) job.timer.unref()
    }

    /** A stale timer must not spend tokens on behalf of a replacement request. */
    fun refresh(ticket: dynamic): Promise<dynamic> = startPromise {
        val job = active ?: return@startPromise undefined
        if (ticket !== job.ticket || job.timer == null) return@startPromise undefined
        js("clearTimeout")(job.timer)
        job.timer = undefined
        onModeChanged()
        if (active !== job) return@startPromise undefined
        val decision = job.plan.evaluate(promptSize())
        val action = if (decide == null) decision.action else try {
            val event = json("type" to "cache_warming_decision", "warmCost" to decision.warmCost,
                "missCost" to decision.missCost, "continuationProbability" to decision.continuationProbability,
                "action" to decision.action)
            resolve(decide(event)) as? String ?: decision.action
        } catch (_: dynamic) { decision.action }
        if (active !== job) return@startPromise undefined
        onModeChanged()
        if (active !== job) return@startPromise undefined
        job.overridden = action != decision.action
        if (action != "warm") {
            stop(when {
                job.overridden -> "stopped by extension"
                decision.available -> "expected savings below threshold"
                else -> "cache economics unavailable"
            })
            stopped.decision = decision.export()
            stopped.extensionOverride = job.overridden
            return@startPromise undefined
        }
        try {
            val request = job.request
            val params = js("Object").assign(json(), request.options, json("maxTokens" to 1, "maxRetries" to 0,
                "disableContinuation" to true, "signal" to job.controller.signal))
            val stream = resolve(models.streamSimple(request.model, request.context, params))
            val message = resolve(stream.result())
            if (active === job && job.current() && message.stopReason != "error" && message.stopReason != "aborted") {
                val note = if (job.overridden) "extension override" else undefined
                val entry = manager.appendUsage("cache_warm", message.provider, message.responseModel ?: message.model,
                    message.usage, note)
                if (onWarmed != null) onWarmed(entry)
            }
        } catch (_: dynamic) {
            // A failed background refresh must not interrupt the user's turn.
        }
        if (active === job) schedule(job)
        undefined
    }
}

private fun dollars(amount: Double) = (if (amount < 0) "-$" else "$") + abs(amount).asDynamic().toFixed(3)

@JsExport
fun jsFormatCacheWarmingStatus(status: dynamic, now: Double = Date.now()): String {
    val d = status.decision
    if (d == null || (status.state == "inactive" && d.economicsAvailable != true && status.extensionOverride != true)) {
        return "Inactive (${status.reason ?: "unknown reason"})"
    }
    val probability = ((d.continuationProbability as Double) * 100).roundToInt()
    val whenRunning = if (d.phase == "streaming") " while agent is running" else ""
    val sign = if (d.action == "warm") ">=" else "<"
    val economics = if (d.economicsAvailable != true) "cache economics unavailable" else
        "$probability% continuation probability$whenRunning, expected savings ${dollars(d.expectedSavings)} $sign ${dollars(MINIMUM_CACHE_SAVING)}"
    val details = if (status.extensionOverride == true) "extension override, $economics" else "$economics -> ${d.action}"
    val seconds = ceil(((status.nextWarmAt as? Double ?: now) - now) / 1000).toInt()
    val label = when {
        status.state == "inactive" -> "Stopped"
        status.state == "refreshing" -> "Warming cache"
        seconds <= 0 -> "Decision now"
        else -> "Decision in " + listOf(seconds / 3600 to "h", seconds / 60 % 60 to "m", seconds % 60 to "s")
            .filter { it.first > 0 }.joinToString(" ") { "${it.first}${it.second}" }
    }
    return "$label ($details)"
}

@JsExport
fun jsFormatCacheWarmingUsage(totalCost: Double, note: String? = null): String {
    val detail = if (note.isNullOrEmpty()) "" else " ($note)"
    val amount = totalCost.asDynamic().toFixed(6) as String
    return "Cache warmed$detail: $" + amount.trimEnd('0').padEnd(amount.indexOf('.') + 4, '0')
}
