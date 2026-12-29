package cc.unitmesh.autodev.schema

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Ipv6FormatRegressionTest {
    @Test
    fun ipv6AcceptsCompressedEmbeddedIpv4AndRejectsOverflow() {
        assertTrue(matchesAddressFormat("ipv6", "::192.0.2.1"))
        assertTrue(matchesAddressFormat("ipv6", "2001:db8::192.0.2.1"))
        assertTrue(matchesAddressFormat("ipv6", "1::192.0.2.1"))
        assertTrue(matchesAddressFormat("ipv6", "1:2::192.168.0.1"))
        assertTrue(matchesAddressFormat("ipv6", "::ffff:192.0.2.1"))
        assertTrue(matchesAddressFormat("ipv6", "1:2:3:4:5:6:192.0.2.1"))
        assertFalse(matchesAddressFormat("ipv6", ":::192.0.2.1"))
        assertFalse(matchesAddressFormat("ipv6", "2001:db8:::192.0.2.1"))
        assertFalse(matchesAddressFormat("ipv6", ":192.0.2.1"))
        assertFalse(matchesAddressFormat("ipv6", "1:2:3:4:5:192.0.2.1"))
        assertFalse(matchesAddressFormat("ipv6", "1:2:3:4:5:6:7:192.0.2.1"))
        assertFalse(matchesAddressFormat("ipv6", "1:2:3:4:5:6::192.0.2.1"))
        assertFalse(matchesAddressFormat("ipv6", "::1:2:3:4:5:6:192.0.2.1"))
        assertFalse(matchesAddressFormat("ipv6", "1:1:1:1:1:1:1:1:1"))
        assertFalse(matchesAddressFormat("ipv6", "1:".repeat(40) + "1"))
        assertFalse(matchesAddressFormat("ipv6", ":".repeat(64)))
    }

    @Test
    fun uriFamilyKeepsCompressedIpv4TailAndRejectsBadColons() {
        val accepted = listOf(
            "http://[::192.0.2.1]/",
            "http://[2001:db8::192.0.2.1]/",
            "http://[1::192.0.2.1]/",
            "http://[1:2::192.168.0.1]/",
            "http://[::ffff:192.0.2.1]/",
            "http://[1:2:3:4:5:6:192.0.2.1]/",
        )
        val rejected = listOf(
            "http://[:::192.0.2.1]/",
            "http://[2001:db8:::192.0.2.1]/",
            "http://[:192.0.2.1]/",
            "http://[::192.0.2.1:]/",
            "http://[1:2:3:4:5:192.0.2.1]/",
            "http://[1:2:3:4:5:6:7:192.0.2.1]/",
            "http://[1:2:3:4:5:6::192.0.2.1]/",
            "http://[::1:2:3:4:5:6:192.0.2.1]/",
            "http://[::ffff:192.168.0.01]/",
            "http://[::192.0.2.256]/",
        )
        for (value in accepted) {
            assertTrue(matchesUriFormat("uri", value), "uri $value")
            assertTrue(matchesUriFormat("uri-reference", value), "uri-reference $value")
            assertTrue(matchesUriFormat("iri", value), "iri $value")
            assertTrue(matchesUriFormat("iri-reference", value), "iri-reference $value")
            assertTrue(matchesUriFormat("url", value), "url $value")
        }
        for (value in rejected) {
            assertFalse(matchesUriFormat("uri", value), "uri $value")
            assertFalse(matchesUriFormat("uri-reference", value), "uri-reference $value")
            assertFalse(matchesUriFormat("iri", value), "iri $value")
            assertFalse(matchesUriFormat("iri-reference", value), "iri-reference $value")
            assertFalse(matchesUriFormat("url", value), "url $value")
        }
        assertTrue(matchesUriFormat("uri-reference", "//[::192.0.2.1]/"))
        assertTrue(matchesUriFormat("iri-reference", "//[2001:db8::192.0.2.1]/"))
        assertFalse(matchesUriFormat("uri", "http://[1:1:1:1:1:1:1:1:1]/"))
    }
}
