@file:OptIn(ExperimentalJsExport::class)

package cc.unitmesh.autodev.ai

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.await
import kotlinx.coroutines.promise
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.js.Promise

private class RawProviderFailure(val value: dynamic) : Exception()

// Keep arbitrary JS rejection values out of Promise.await's Throwable conversion.
private fun captureCall(call: () -> dynamic): Promise<dynamic> = js("""
    (function () {
        function failed(error) { return { failed: true, value: error }; }
        try {
            return Promise.resolve(call()).then(function (value) { return { value: value }; }, failed);
        } catch (error) {
            return Promise.resolve(failed(error));
        }
    })()
""")

private fun providerErrorShape(value: dynamic): Boolean = js("""
    value instanceof Error && "status" in value && "headers" in value &&
    (value.status === undefined || typeof value.status === "number") &&
    (value.headers === undefined || value.headers instanceof Headers)
""")

private fun abortedError(): dynamic = js("""
    Object.assign(new Error("Request aborted"), { name: "AbortError" })
""")

private fun rejectRaw(value: dynamic): dynamic = js("Promise.reject(value)")

private fun headersMap(headers: dynamic): Map<String, String> = buildMap {
    val entries: dynamic = js("headers === undefined ? [] : Array.from(headers.entries())")
    val size = entries.length.unsafeCast<Int>()
    for (index in 0 until size) {
        val entry = entries[index]
        put(entry[0].unsafeCast<String>(), entry[1].unsafeCast<String>())
    }
}

private fun responseObject(response: ProviderErrorResponse): dynamic {
    val headers: dynamic = js("({})")
    for ((key, value) in response.headers) {
        js("Object.defineProperty(headers, key, { value: value, enumerable: true, configurable: true, writable: true })")
    }
    val result: dynamic = js("({})")
    result.status = response.status.toDouble()
    result.headers = headers
    return result
}

private fun startRetryTimer(ms: Double, signal: dynamic, done: () -> Unit): () -> Unit = js("""
    (function () {
        function cleanup() {
            clearTimeout(timer);
            if (signal != null) signal.removeEventListener("abort", finish);
        }
        function finish() {
            cleanup();
            done();
        }
        var timer = setTimeout(finish, ms);
        if (signal != null) signal.addEventListener("abort", finish, { once: true });
        return cleanup;
    })()
""")

private suspend fun waitForRetryTimer(ms: Double, signal: dynamic) {
    suspendCancellableCoroutine<Unit> { continuation ->
        val cleanup = startRetryTimer(ms, signal) { continuation.resume(Unit) }
        continuation.invokeOnCancellation { cleanup() }
    }
}

private fun jsDateDelay(value: String): Double = js("Date.parse(value) - Date.now()")

@JsExport
fun jsSafeRetryDiagnostic(failure: dynamic): String? = (failure as? RetryDelayExceeded)?.diagnostic

private fun classifyRawFailure(failure: Throwable, codexErrorText: dynamic): ProviderRequestException? {
    if (failure !is RawProviderFailure) return null
    val value = failure.value
    if (codexErrorText != null) {
        val text = codexErrorText() as? String
        if (text != null) return codexRetryFailure(value.status as Int, headersMap(value.headers), text)
        return codexConnectionFailure(value?.name as? String, value?.message as? String ?: value as? String ?: "")
    }
    if (!providerErrorShape(value)) return null
    return ProviderRequestException(
        js("String(value.message)").unsafeCast<String>(),
        if (jsTypeOf(value.status) == "undefined") null else value.status.unsafeCast<Double>(),
        headersMap(value.headers),
    )
}

@JsExport
@JsName("retryProviderRequest")
fun jsRetryProviderRequest(request: dynamic, options: dynamic = undefined): Promise<dynamic> =
    CoroutineScope(Dispatchers.Default).promise(start = CoroutineStart.UNDISPATCHED) {
        val nativeSignal = options?.signal
        val exclusions = options?.noRetryStatuses
        val codexErrorText = options?.codexErrorText
        val policy = ProviderRetryOptions(
            maxRetries = (options?.maxRetries as? Number) ?: 0,
            maxRetryDelayMs = (options?.maxRetryDelayMs as? Number) ?: 60_000,
            signal = AbortSignal { nativeSignal?.aborted == true },
            noRetryStatuses = List((exclusions?.length as? Int) ?: 0) { index ->
                exclusions[index].unsafeCast<Number>()
            },
            onErrorResponse = { response ->
                if (options?.onErrorResponse != null) {
                    val result = captureCall { options.onErrorResponse(responseObject(response)) }.await()
                    if (result.failed == true) throw RawProviderFailure(result.value)
                }
            },
        )
        try {
            retryProviderRequest(
                policy,
                ::jsDateDelay,
                { js("Math.random()").unsafeCast<Double>() },
                { waitForRetryTimer(it, nativeSignal) },
                { classifyRawFailure(it, codexErrorText) },
                codexSse = codexErrorText != null,
            ) {
                val result = captureCall { request() }.await()
                if (result.failed == true) throw RawProviderFailure(result.value)
                result.value
            }
        } catch (failure: ProviderRequestAbortedException) {
            rejectRaw(abortedError())
        } catch (failure: RawProviderFailure) {
            rejectRaw(failure.value)
        }
    }
