package cc.unitmesh.autodev.ai

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderRetryTest {
    @Test
    fun invalidLimitsAndPreCancelledCallsDoNotStartRequests() = runTest {
        var calls = 0
        for (value in listOf(Double.NaN, Double.POSITIVE_INFINITY, -1.0, 0.5, 1e20)) {
            assertFailsWith<IllegalArgumentException> {
                retryProviderRequest(ProviderRetryOptions(maxRetries = value)) { calls++ }
            }
        }
        val cancelled = AbortSignal().apply { abort() }
        assertFailsWith<ProviderRequestAbortedException> {
            retryProviderRequest(ProviderRetryOptions(signal = cancelled)) { calls++ }
        }
        assertEquals(0, calls)
    }

    @Test
    fun reportsFailedAttemptsAndPrefersMilliseconds() = runTest {
        val responses = mutableListOf<ProviderErrorResponse>()
        val headers = mapOf("Retry-After-Ms" to "1000ms", "retry-after" to "20")
        var calls = 0
        val result = retryProviderRequest(ProviderRetryOptions(maxRetries = 2, onErrorResponse = { responses += it })) {
            when (++calls) {
                1 -> throw ProviderRequestException("rate limit", 429, headers)
                2 -> throw ProviderRequestException("unavailable", 503, mapOf("retry-after" to "0.5"))
                else -> "ok"
            }
        }
        assertEquals("ok", result)
        assertEquals(1500L, currentTime)
        assertEquals(listOf(429, 503), responses.map { it.status.toInt() })
        assertEquals(headers, responses.first().headers)
    }

    @Test
    fun reportsExcludedStatusAndPreservesFailure() = runTest {
        val failure = ProviderRequestException("unavailable", 504, mapOf("x-should-retry" to "true"))
        val responses = mutableListOf<ProviderErrorResponse>()
        val thrown = assertFailsWith<ProviderRequestException> {
            retryProviderRequest(ProviderRetryOptions(
                maxRetries = 2,
                noRetryStatuses = listOf(504),
                onErrorResponse = { responses += it },
            )) { throw failure }
        }
        assertSame(failure, thrown)
        assertEquals(listOf(ProviderErrorResponse(504, failure.headers)), responses)
        assertEquals(0L, currentTime)
    }

    @Test
    fun enforcesServerDelayLimit() = runTest {
        val thrown = assertFailsWith<IllegalStateException> {
            retryProviderRequest(ProviderRetryOptions(maxRetries = 1)) {
                throw ProviderRequestException("busy", 429, mapOf("retry-after" to "61"))
            }
        }
        assertEquals("Server requested 61s retry delay (max: 60s). busy", thrown.message)
        assertEquals(0L, currentTime)
    }

    @Test
    fun abortInterruptsUncappedBackoff() = runTest {
        val signal = AbortSignal()
        var calls = 0
        val job = launch {
            assertFailsWith<ProviderRequestAbortedException> {
                retryProviderRequest(ProviderRetryOptions(maxRetries = 2, maxRetryDelayMs = 0, signal = signal)) {
                    calls++
                    throw ProviderRequestException("busy", 429, mapOf("retry-after" to "120"))
                }
            }
        }
        runCurrent()
        advanceTimeBy(1_000)
        signal.abort()
        runCurrent()
        assertTrue(job.isCompleted)
        assertEquals(1, calls)
        assertEquals(1_000L, currentTime)
    }

    @Test
    fun retriesConnectionFailuresWithCappedJitteredBackoff() = runTest {
        val delays = mutableListOf<Double>()
        var calls = 0
        val result = retryProviderRequest(
            ProviderRetryOptions(maxRetries = 6),
            dateDelay = { Double.NaN },
            random = { 0.5 },
            wait = { delays += it },
        ) {
            if (++calls <= 6) throw ProviderRequestException("connection lost")
            "ok"
        }
        assertEquals("ok", result)
        assertEquals(listOf(437.5, 875.0, 1750.0, 3500.0, 7000.0, 7000.0), delays)
    }

    @Test
    fun honorsProviderVeto() = runTest {
        val failure = ProviderRequestException("busy", 429, mapOf("x-should-retry" to "false"))
        var calls = 0
        val thrown = assertFailsWith<ProviderRequestException> {
            retryProviderRequest(ProviderRetryOptions(maxRetries = 2)) {
                calls++
                throw failure
            }
        }
        assertSame(failure, thrown)
        assertEquals(1, calls)
    }

    @Test
    fun callbackFailureStopsRetries() = runTest {
        val callbackFailure = IllegalArgumentException("callback failed")
        val thrown = assertFailsWith<IllegalArgumentException> {
            retryProviderRequest(ProviderRetryOptions(maxRetries = 2, onErrorResponse = { throw callbackFailure })) {
                throw ProviderRequestException("busy", 429)
            }
        }
        assertSame(callbackFailure, thrown)
    }
}
