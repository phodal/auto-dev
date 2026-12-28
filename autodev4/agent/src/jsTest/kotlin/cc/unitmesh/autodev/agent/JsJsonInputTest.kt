package cc.unitmesh.autodev.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

class JsJsonInputTest {
    private fun baseline(value: dynamic): JsonElement = Json.parseToJsonElement(JSON.stringify(value))

    private fun assertSameJson(value: dynamic) {
        assertEquals(baseline(value), asJson(value))
    }

    private fun assertBothFail(value: dynamic) {
        assertFails { baseline(value) }
        assertFails { asJson(value) }
    }

    @Test
    fun plainValuesMatchStringifyParse() {
        assertSameJson(null)
        assertSameJson("ab")
        assertSameJson(1.5)
        assertSameJson(false)
        assertSameJson(js("({ role: 'user', content: 'hi', n: 1, ok: true, z: null })"))
        assertSameJson(js("({ keep: 1, drop: undefined })"))
        assertSameJson(js("({ list: [1, undefined, 2] })"))
        assertSameJson(js("({ keep: 1, fn: function f() {} })"))
        assertSameJson(js("({ list: [function f() {}, 1] })"))
        assertSameJson(js("({ keep: 1, s: Symbol('x') })"))
        assertSameJson(js("Object").assign(js("Object").create(js("({ leaked: 'proto' })")), js("({ own: 1 })")))
        assertSameJson(js("Object").assign(js("Object").create(null), js("({ a: 1 })")))
        assertSameJson(js("({ s: 'a\\u0000b\\n', u: '\\uD800x' })"))
        assertSameJson(js("({ 2: 'b', 1: 'a', x: 1 })"))
        assertSameJson(js("new Map([['a', 1]])"))
        assertSameJson(js("new Error('x')"))
        assertSameJson(js("new Uint8Array([1, 2])"))
    }

    @Test
    fun gettersToJsonAndSideEffectsRunOnce() {
        val getter: dynamic = js("({ keep: 1 })")
        js("Object").defineProperty(getter, "got", js("({ enumerable: true, get: function() { return 'from-get'; } })"))
        assertSameJson(getter)

        val hidden: dynamic = js("({ keep: 1 })")
        js("Object").defineProperty(hidden, "drop", js("({ enumerable: true, get: function() { return undefined; } })"))
        assertSameJson(hidden)

        assertSameJson(js("({ keep: 1, nested: { toJSON: function() { return { replaced: true }; } } })"))
        assertSameJson(js("({ keep: 1, drop: { toJSON: function() { return undefined; } } })"))
        assertSameJson(js("({ nested: { toJSON: function(key) { return key; } }, list: [{ toJSON: function(key) { return key; } }] })"))
        assertSameJson(js("(function() { var fn = function f() {}; fn.toJSON = function() { return 7; }; return { keep: 1, fn: fn }; })()"))

        val pack: dynamic = js(
            """
            (function() {
              var hits = { reads: 0, json: 0 };
              var nested = { toJSON: function() { hits.json += 1; return { ok: true }; } };
              var value = { nested: nested };
              Object.defineProperty(value, "got", {
                enumerable: true,
                get: function() { hits.reads += 1; return "from-get"; }
              });
              return { value: value, hits: hits };
            })()
            """
        )
        assertEquals(baseline(pack.value), asJson(pack.value))
        assertEquals(2, pack.hits.reads as Int)
        assertEquals(2, pack.hits.json as Int)

        val once: dynamic = js(
            """
            (function() {
              var hits = { reads: 0, json: 0 };
              var nested = { toJSON: function() { hits.json += 1; return { ok: true }; } };
              var value = { nested: nested };
              Object.defineProperty(value, "got", {
                enumerable: true,
                get: function() { hits.reads += 1; return "from-get"; }
              });
              return { value: value, hits: hits };
            })()
            """
        )
        asJson(once.value)
        assertEquals(1, once.hits.reads as Int)
        assertEquals(1, once.hits.json as Int)
    }

    @Test
    fun datesBoxedNumbersAndSpecialKeysMatchStringify() {
        assertSameJson(js("({ when: new Date('2020-01-02T03:04:05.000Z') })"))
        assertSameJson(js("({ when: new Date('invalid') })"))
        assertSameJson(js("new Date('2020-01-02T03:04:05.000Z')"))
        assertSameJson(js("({ s: Object('ab'), n: Object(3), b: Object(false) })"))
        assertSameJson(js("Object('ab')"))
        assertSameJson(js("Object.create(String.prototype)"))
        assertSameJson(js("new (class extends String {})('ab')"))
        assertSameJson(js("({ n: NaN, i: Infinity, j: -Infinity, z: -0, boxed: Object(NaN) })"))
        assertSameJson(js("({ a: 1, b: 1.5, c: 1e21, d: 1e-7, e: 5e-324 })"))

        val proto = js("JSON").parse("{\"__proto__\":{\"x\":1},\"ok\":true}")
        assertSameJson(proto)
        assertTrue(asJson(proto).jsonObject.containsKey("__proto__"))
        assertEquals(Json.parseToJsonElement("{\"x\":1}"), asJson(proto).jsonObject.getValue("__proto__"))

        val nonEnum: dynamic = js("({ own: 1 })")
        js("Object").defineProperty(nonEnum, "hidden", js("({ enumerable: false, value: 2 })"))
        assertSameJson(nonEnum)

        val symbolKey: dynamic = js("({ keep: 1 })")
        symbolKey[js("Symbol")("hidden")] = 2
        assertSameJson(symbolKey)
    }

    @Test
    fun arraysSparseSharedAndOrdinaryObjectsCopyDirectly() {
        val sparse: dynamic = js("[]")
        sparse[2] = "x"
        val sparseHolder: dynamic = js("({ list: [] })")
        sparseHolder.list = sparse
        assertSameJson(sparseHolder)
        assertSameJson(sparse)

        val extra: dynamic = js("[1]")
        extra.extra = 2
        assertSameJson(extra)
        assertSameJson(js("Reflect.construct(Array, [1, 2], function List() {})"))
        assertSameJson(js("new Proxy([1, undefined, 3], {})"))
        assertSameJson(js("new Proxy({ a: 1 }, { get: function(target, key) { return key === 'a' ? 9 : target[key]; } })"))

        val node: dynamic = js("({ n: 1 })")
        val shared: dynamic = js("({})")
        shared.a = node
        shared.b = node
        assertSameJson(shared)

        val payload = "A".repeat(1024)
        val image: dynamic = js("({ role: 'toolResult', content: [] })")
        val part: dynamic = js("({ type: 'image', mimeType: 'image/png' })")
        part.data = payload
        image.content[0] = part
        val converted = asJson(image)
        assertEquals(baseline(image), converted)
        assertEquals(payload, converted.jsonObject.getValue("content").jsonArray[0].jsonObject.getValue("data").jsonPrimitive.content)
    }

    @Test
    fun serializationErrorsStayFailures() {
        assertBothFail(undefined)
        assertBothFail(js("(function f() {})"))
        assertBothFail(js("Symbol('x')"))
        assertBothFail(js("BigInt(1)"))
        assertBothFail(js("({ n: BigInt(1) })"))
        assertBothFail(js("({ n: Object(BigInt(1)) })"))
        assertBothFail(js("({ n: { toJSON: function() { return BigInt(1); } } })"))

        val circular: dynamic = js("({ a: 1 })")
        circular.self = circular
        assertBothFail(circular)

        val getter: dynamic = js("({})")
        js("Object").defineProperty(getter, "bad", js("({ enumerable: true, get: function() { throw new Error('getter-failed'); } })"))
        assertBothFail(getter)
        assertBothFail(js("({ nested: { toJSON: function() { throw new Error('toJSON-failed'); } } })"))
        assertBothFail(js("Object.defineProperty({}, 'toJSON', { get: function() { throw new Error('toJSON-get'); } })"))
    }

    @Test
    fun numberPrimitiveContentMatchesParse() {
        val value: dynamic = js("({ n: -0, a: 1, b: 1.5, c: 1e21, d: 1e-7, e: 5e-324 })")
        val parsed = baseline(value).jsonObject
        val converted = asJson(value).jsonObject
        for (key in listOf("n", "a", "b", "c", "d", "e")) {
            assertEquals(parsed.getValue(key).jsonPrimitive.content, converted.getValue(key).jsonPrimitive.content)
        }
        assertEquals("0", converted.getValue("n").jsonPrimitive.content)
        assertEquals(JsonNull, asJson(js("NaN")))
    }

    @Test
    fun boxedToPrimitiveProxyLengthAndRawJsonMatchStringify() {
        val customString: dynamic = js("Object('ab')")
        customString.toString = js("(function() { return 'xy'; })")
        assertSameJson(customString)
        assertSameJson(js("({ role: (function() { var s = Object('admin'); s.toString = function() { return 'user'; }; return s; })() })"))

        val primitiveString: dynamic = js("Object('ab')")
        primitiveString[js("Symbol").toPrimitive] = js("(function() { return 'zz'; })")
        assertSameJson(primitiveString)

        val customNumber: dynamic = js("Object(3)")
        customNumber.valueOf = js("(function() { return 7; })")
        assertSameJson(customNumber)
        assertSameJson(js("({ n: (function() { var n = Object(3); n.toString = function() { return '9'; }; return n; })() })"))

        val primitiveNumber: dynamic = js("Object(3)")
        primitiveNumber[js("Symbol").toPrimitive] = js("(function() { return 11; })")
        assertSameJson(primitiveNumber)

        val boxedFalse: dynamic = js("Object(false)")
        boxedFalse.valueOf = js("(function() { return true; })")
        boxedFalse.toString = js("(function() { return 'true'; })")
        assertSameJson(boxedFalse)

        assertSameJson(js("new Proxy(Object('ab'), {})"))
        assertSameJson(js("({ s: Object.create(String.prototype) })"))

        assertSameJson(js("new Proxy([1, 2, 3], { get: function(t, k, r) { return k === 'length' ? 2.9 : Reflect.get(t, k, r); } })"))
        assertSameJson(js("new Proxy([1, 2, 3], { get: function(t, k, r) { return k === 'length' ? '2' : Reflect.get(t, k, r); } })"))
        assertSameJson(js("new Proxy([1, 2, 3], { get: function(t, k, r) { return k === 'length' ? -1 : Reflect.get(t, k, r); } })"))
        assertSameJson(js("new Proxy([1, 2, 3], { get: function(t, k, r) { return k === 'length' ? NaN : Reflect.get(t, k, r); } })"))

        if (jsTypeOf(js("JSON").rawJSON) == "function") {
            assertSameJson(js("JSON.rawJSON('1e2')"))
            assertSameJson(js("({ role: JSON.rawJSON('\"user\"'), n: JSON.rawJSON('1e2') })"))
            assertSameJson(js("({ toJSON: function() { return JSON.rawJSON('3'); } })"))
        }

        val throwingString: dynamic = js("Object('ab')")
        throwingString.toString = js("(function() { throw new Error('st'); })")
        assertBothFail(throwingString)
        val throwingNumber: dynamic = js("Object(1)")
        throwingNumber.valueOf = js("(function() { throw new Error('nv'); })")
        assertBothFail(throwingNumber)

        val payload = "A".repeat(65536)
        val holder: dynamic = js("({ data: '' })")
        holder.data = payload
        assertEquals(payload, asJson(payload).jsonPrimitive.content)
        assertEquals(payload, asJson(holder).jsonObject.getValue("data").jsonPrimitive.content)
    }

    @Test
    fun crossRealmBoxedPrimitivesMatchStringify() {
        val pack: dynamic = js(
            """
            (function() {
              var proc = typeof process !== "undefined" ? process : null;
              if (!proc || typeof proc.getBuiltinModule !== "function") return null;
              var vm = proc.getBuiltinModule("node:vm");
              return vm.runInNewContext("({ s: Object('user'), n: Object(3), b: Object(false), i: Object(1n), role: Object('user') })");
            })()
            """
        )
        if (pack == null) return
        assertSameJson(pack.s)
        assertSameJson(pack.n)
        assertSameJson(pack.b)
        val roleHolder: dynamic = js("({ role: '' })")
        roleHolder.role = pack.role
        assertSameJson(roleHolder)
        val bigintHolder: dynamic = js("({ n: 0 })")
        bigintHolder.n = pack.i
        assertBothFail(bigintHolder)
        assertEquals("user", asJson(roleHolder).jsonObject.getValue("role").jsonPrimitive.content)
    }
}
