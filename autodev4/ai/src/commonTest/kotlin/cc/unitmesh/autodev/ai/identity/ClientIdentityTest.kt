package cc.unitmesh.autodev.ai.identity

import kotlinx.serialization.json.*
import kotlin.test.*

class ClientIdentityTest {
    private val pi = PiUserAgent("2.0", "linux; node/v24; arm64")
    private val router = ClientIdentityTarget("openrouter", "https://gateway.example")
    private val identity = buildJsonObject {
        put("userAgent", "short")
        put("client", "editor")
        put("attribution", PI_ATTRIBUTION)
    }

    @Test
    fun missingAndEmptySourcesDifferAndOnlyKnownFieldsMerge() {
        assertNull(mergeClientIdentity())
        assertNull(mergeClientIdentity(null, null))
        assertEquals(buildJsonObject {}, mergeClientIdentity(buildJsonObject { put("ignored", true) }))
        val wrapper = buildJsonObject {
            put("version", "4")
            put("client", "wrapper")
        }
        val request = buildJsonObject {
            put("client", "")
            put("attribution", JsonNull)
        }
        assertEquals(buildJsonObject {
            put("userAgent", "short")
            put("version", "4")
            put("client", "")
            put("attribution", JsonNull)
        }, mergeClientIdentity(identity, null, wrapper, request))
        assertEquals(PI_ATTRIBUTION, identity["attribution"])
        assertTrue(getAttributionHeaders(router, mergeClientIdentity(identity, request)).isEmpty())
    }

    @Test
    fun hostAndCompatibilityVersionsAreIndependent() {
        assertEquals(mapOf("User-Agent" to "AutoDev/3"), getIdentityHeaders(router))
        assertEquals("AutoDev/3", formatUserAgent(buildJsonObject { put("client", "autodev3") }))
        assertEquals("pi/2.0 (linux; node/v24; arm64) pi-ai", formatUserAgent(pi = pi))
        val override = buildJsonObject {
            put("version", "5.6")
            put("client", "")
        }
        assertEquals("pi/5.6 (browser)", formatUserAgent(override, PiUserAgent("2.0")))
        assertEquals("pi editor", formatUserAgent(identity, pi))
        val custom = buildJsonObject {
            putJsonObject("userAgent") { put("custom", "app/4") }
            put("client", "unused")
        }
        assertEquals("app/4", formatUserAgent(custom, pi))
        assertEquals(mapOf("User-Agent" to "app/4"), getIdentityHeaders(router, custom))
        assertEquals("AutoDev/3", formatUserAgent())
    }

    @Test
    fun clientTokenRequiresAnExactHostOrSubdomain() {
        fun agent(url: String) = getIdentityHeaders(ClientIdentityTarget("custom", url), identity, pi)["User-Agent"]
        assertEquals("pi editor", agent("https://pi.dev"))
        assertEquals("pi editor", agent("https://RADIUS.Pi.Dev:8443/v1"))
        for (url in listOf(
            "not a url", "https://notpi.dev", "https://pi.dev.example", "https://pi.dev@other.example",
            "https://example.org/?url=https://pi.dev", "https://pi.dev:65536", "https://example.org\\@pi.dev",
        )) assertEquals("pi", agent(url), url)
        assertEquals("pi/2.0 (linux; node/v24; arm64)", getIdentityHeaders(router, pi = pi)["User-Agent"])
    }

    @Test
    fun attributionRequiresAnObjectAndReplacesCategoriesAsAUnit() {
        assertTrue(getAttributionHeaders(router).isEmpty())
        assertTrue(getAttributionHeaders(router, buildJsonObject { put("attribution", JsonNull) }).isEmpty())
        fun app(vararg categories: String) = mergeClientIdentity(identity, buildJsonObject {
            putJsonObject("attribution") {
                put("name", "myApp")
                put("url", "https://example.org")
                putJsonArray("categories") { categories.forEach { add(it) } }
            }
        })
        val base = mapOf("HTTP-Referer" to "https://example.org", "X-OpenRouter-Title" to "myApp")
        assertEquals(base, getAttributionHeaders(router, app()))
        val legacy = ClientIdentityTarget("nvidia", "legacy-openrouter.ai")
        assertEquals(base + ("X-OpenRouter-Categories" to "cli,cloud"), getAttributionHeaders(legacy, app("cli", "cloud")))
        val nim = ClientIdentityTarget("custom", "https://integrate.api.nvidia.com/v1")
        assertEquals(mapOf("X-BILLING-INVOKE-ORIGIN" to "MyApp"), getAttributionHeaders(nim, app()))
        val gateway = ClientIdentityTarget("gateway", "https://proxy.integrate.api.nvidia.com")
        assertTrue(getAttributionHeaders(gateway, app()).isEmpty())
    }

    @Test
    fun openCodeSessionRoutingIsIndependentOfAttribution() {
        for (target in listOf(
            ClientIdentityTarget("opencode-go", "https://example.org"),
            ClientIdentityTarget("opencode", "https://example.org"),
            ClientIdentityTarget("custom", "https://OPENCODE.ai:443/zen/v1"),
        )) {
            assertNull(getOpenCodeSessionHeaders(target, null))
            assertNull(getOpenCodeSessionHeaders(target, ""))
            assertEquals(mapOf("x-opencode-session" to "s"), getOpenCodeSessionHeaders(target, "s"))
            assertTrue(getAttributionHeaders(target).isEmpty())
            assertEquals(mapOf("x-opencode-client" to "pi"), getAttributionHeaders(target, identity))
        }
        val other = ClientIdentityTarget("custom", "https://opencode.ai.example")
        assertNull(getOpenCodeSessionHeaders(other, "s"))
        assertTrue(getAttributionHeaders(other, identity).isEmpty())
    }
}
