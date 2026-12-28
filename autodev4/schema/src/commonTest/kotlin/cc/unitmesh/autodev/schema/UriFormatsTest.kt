package cc.unitmesh.autodev.schema

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UriFormatsTest {
    private fun accept(name: String, vararg values: String) {
        for (value in values) assertTrue(matchesUriFormat(name, value), "$name should accept $value")
    }

    private fun reject(name: String, vararg values: String) {
        for (value in values) assertFalse(matchesUriFormat(name, value), "$name should reject $value")
    }

    @Test
    fun uriMatchesSuiteAndRfcSyntax() {
        accept(
            "uri",
            "http://foo.bar/?baz=qux#quux",
            "http://foo.com/blah_(wikipedia)_blah#cite-1",
            "http://foo.bar/?q=Test%20URL-encoded%20stuff",
            "http://xn--nw2a.xn--j6w193g/",
            "http://-.~_!\$&'()*+,;=:%40:80%2f::::::@example.com",
            "http://223.255.255.254",
            "ftp://ftp.is.co.za/rfc/rfc1808.txt",
            "http://www.ietf.org/rfc/rfc2396.txt",
            "ldap://[2001:db8::7]/c=GB?objectClass?one",
            "mailto:John.Doe@example.com",
            "news:comp.infosystems.www.servers.unix",
            "tel:+1-816-555-1212",
            "urn:oasis:names:specification:docbook:dtd:xml:4.1.2",
            "http://087.10.0.1/",
            "http://999.999.999.999/",
            "HTTP://EXAMPLE.COM",
            "http://[::1]",
            "http://[v1.fe]",
            "http://example.com:65536",
            "scheme:",
        )
        reject(
            "uri",
            "//foo.bar/?baz=qux#quux",
            "/abc",
            "\\\\WINDOWS\\fileshare",
            "abc",
            "http:// shouldfail.com",
            ":// should fail",
            "bar,baz:foo",
            "https://[@example.org/test.txt",
            "https://example.org/foobar\u00ae.txt",
            "https://example.org/foobar\\.txt",
            "https://example.org/foobar\".txt",
            "https://example.org/foobar<>.txt",
            "https://example.org/foobar{}.txt",
            "https://example.org/foobar^.txt",
            "https://example.org/foobar`.txt",
            "https://example.org/foo bar.txt",
            "https://example.org/foobar|.txt",
            "http://example.com/%6G",
            "http://example.com/%A",
            "http://example.com/%",
            "1http://example.com",
            "ht_tp://example.com",
            "http://example.com:abc/path",
            "http://[::ffff:01.2.3.4]",
            "http:/[::1]",
            "http://foo.bar/\n",
            "http://2001:0db8:85a3:0000:0000:8a2e:0370:7334",
            "http://[fe80::1%25eth0]",
            "1:b",
        )
    }

    @Test
    fun uriReferenceAllowsRelativeForms() {
        accept(
            "uri-reference",
            "http://foo.bar/?baz=qux#quux",
            "//foo.bar/?baz=qux#quux",
            "/abc",
            "abc",
            "#fragment",
            "http://087.10.0.1/",
            "http://999.999.999.999/",
            "",
            "?query=1",
            "//",
            "./this:that",
        )
        reject(
            "uri-reference",
            "\\\\WINDOWS\\fileshare",
            "#frag\\ment",
            "/foobar\u00ae.txt",
            "https://example.org/foobar\\.txt",
            "/%zz",
            "/%A",
            "/%",
            "/a\"b",
            "/[::1]",
            "//example.com:abc/p",
            "//a@b@example.com/",
            "//[::ffff:192.168.0.01]/p",
            "1:b",
            "/p\n",
        )
    }

    @Test
    fun iriAllowsUnicodeAndRejectsRelativeForms() {
        accept(
            "iri",
            "http://\u0192\u00f8\u00f8.\u00df\u00e5r/?\u2202\u00e9\u0153=\u03c0\u00eex#\u03c0\u00ee\u00fcx",
            "http://\u0192\u00f8\u00f8.com/blah_(w\u00eek\u00efp\u00e9di\u00e5)_blah#\u00dfit\u00e9-1",
            "http://\u0192\u00f8\u00f8.\u00df\u00e5r/?q=Test%20URL-encoded%20stuff",
            "http://-.~_!\$&'()*+,;=:%40:80%2f::::::@example.com",
            "http://[2001:0db8:85a3:0000:0000:8a2e:0370:7334]",
            "http://[2001:db8::1]",
            "http://192.168.0.1/p",
            "urn:example:resource",
            "file:/etc/hosts",
            "http://\u0192\u00f8\u00f8.\u00df\u00e5r/\ud800\udf00",
            "http://\u0192\u00f8\u00f8.\u00df\u00e5r/?q=\udb80\udc00",
            "http://[v1.fe]/",
        )
        reject(
            "iri",
            "http://\u0192\u00f8\u00f8.\u00df\u00e5r/%6G",
            "http://\u0192\u00f8\u00f8.\u00df\u00e5r/%A",
            "http://\u0192\u00f8\u00f8.\u00df\u00e5r/%",
            "http://2001:0db8:85a3:0000:0000:8a2e:0370:7334",
            "/abc",
            "\\\\WINDOWS\\fil\u00eb\u00df\u00e5r\u00e9",
            "\u00e2\u03c0\u03c0",
            "http://[::ffff:192.168.0.01]",
            "http://\u0192\u00f8\u00f8.\u00df\u00e5r/\n",
            "http://087.10.0.1/",
            "http://example.com:65536",
        )
    }

    @Test
    fun iriReferenceAllowsRelativeUnicode() {
        accept(
            "iri-reference",
            "http://\u0192\u00f8\u00f8.\u00df\u00e5r/?\u2202\u00e9\u0153=\u03c0\u00eex#\u03c0\u00ee\u00fcx",
            "//\u0192\u00f8\u00f8.\u00df\u00e5r/?\u2202\u00e9\u0153=\u03c0\u00eex#\u03c0\u00ee\u00fcx",
            "/\u00e2\u03c0\u03c0",
            "\u00e2\u03c0\u03c0",
            "#\u0192r\u00e4gm\u00eant",
            "//[2001:db8::1]/p",
            "/\u00e2\u03c0\u03c0/\ud800\udf00",
            "?q=\udb80\udc00",
            "",
        )
        reject(
            "iri-reference",
            "\\\\WINDOWS\\fil\u00eb\u00df\u00e5r\u00e9",
            "#\u0192r\u00e4g\\m\u00eant",
            "//[::ffff:192.168.0.01]/p",
            "/\u00e2\u03c0\u03c0\n",
            "/%6G",
            "/%A",
            "/%",
            "httpx//example.com",
            "http://[v1.fe]/",
        )
    }

    @Test
    fun uriTemplateFollowsRfc6570Expressions() {
        accept(
            "uri-template",
            "http://example.com/dictionary/{term:1}/{term}",
            "http://example.com/dictionary",
            "dictionary/{term:1}/{term}",
            "",
            "a%41b",
            "a\ud83d\ude00b",
            "a\ue000b",
            "a\udb80\udc00b",
            "{+var}",
            "{#var}",
            "{.var}",
            "{/var}",
            "{;var}",
            "{?var}",
            "{&var}",
            "{var*}",
            "{x,y}",
            "{a.b}",
            "{%41}",
            "{v:1000}",
            "a'b",
        )
        reject(
            "uri-template",
            "http://example.com/dictionary/{term:1}/{term",
            "{}",
            "{a,,b}",
            "{v:0}",
            "{v:10000}",
            "foo}bar",
            "a%",
            "a%4",
            "a%GG",
            "{var:1*}",
            "{a.}",
            "{a..b}",
            "{%}",
            "{%4}",
            "{%GG}",
            "{v:01}",
            "a b",
            "a\u007fb",
            "{a,}",
            "{var=def}",
            "{,+var}",
        )
    }

    @Test
    fun urlFollowsWhatwgCanParseAndToolProbes() {
        accept(
            "url",
            "https://example.com/a?b=1",
            "http://example.com/foo bar",
            "http://example.com/%",
            " http://example.com",
            "mailto:John.Doe@example.com",
        )
        reject(
            "url",
            "not a url",
            "relative/path",
            "/abc",
            "http://example.com:65536",
            "http://[v1.fe]/",
            "http://087.10.0.1/",
        )
        assertTrue(matchesUriFormat("uri", "https://x.y/z"))
        assertFalse(matchesUriFormat("uri", "relative/path"))
        assertFalse(matchesUriFormat("unknown", "http://example.com"))
    }
}
