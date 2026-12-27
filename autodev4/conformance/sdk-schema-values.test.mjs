import assert from "node:assert/strict";
import { test } from "node:test";
import { deepEqual as piEqual } from "../../build/pi-reference/packages/schema/src/checks.ts";
import { formats as piFormats } from "../../build/pi-reference/packages/schema/src/formats/index.ts";
import { equal, formats } from "../schema/js/values.mjs";

const equalCases = [
  [1, 1],
  ["a", "b"],
  [null, null],
  [null, undefined],
  [{ a: 1, b: [1, { c: 2 }] }, { b: [1, { c: 2 }], a: 1 }],
  [{ a: 1 }, { a: 1, b: 2 }],
  [[1, 2], [2, 1]],
  [[1], { 0: 1 }],
  [{}, []],
  [{ a: undefined }, {}],
];

function protoOwn() {
  const child = Object.create({ inherited: 1 });
  child.own = 2;
  return child;
}

function hiddenKey() {
  const value = {};
  Object.defineProperty(value, "secret", { value: 1, enumerable: false });
  return value;
}

function symbolKey() {
  const value = { a: 1 };
  value[Symbol("s")] = 2;
  return value;
}

const edgeCases = [
  ["NaN vs NaN", NaN, NaN],
  ["NaN nested", { n: NaN }, { n: NaN }],
  ["+0 vs -0", 0, -0],
  ["1 vs 1.0", 1, 1.0],
  ["float precision", 0.1 + 0.2, 0.3],
  ["nested arrays", [[1, [2, 3]], 4], [[1, [2, 3]], 4]],
  ["nested arrays mismatch", [[1, [2, 3]], 4], [[1, [2, 4]], 4]],
  ["prototype own keys only", protoOwn(), { own: 2 }],
  ["inherited key is not own", protoOwn(), { own: 2, inherited: 1 }],
  ["null prototype", Object.assign(Object.create(null), { a: 1 }), { a: 1 }],
  ["non-enumerable ignored", hiddenKey(), {}],
  ["symbol keys ignored", symbolKey(), { a: 1 }],
  ["Date vs Date", new Date(0), new Date(1)],
  ["Date vs empty object", new Date(0), {}],
  ["bytes equal content", new Uint8Array([1, 2, 3]), new Uint8Array([1, 2, 3])],
  ["bytes mismatch", new Uint8Array([1, 2, 3]), new Uint8Array([1, 2, 4])],
  ["bytes vs index object", new Uint8Array([1, 2, 3]), { 0: 1, 1: 2, 2: 3 }],
  ["bytes vs array", new Uint8Array([1, 2, 3]), [1, 2, 3]],
  ["undefined vs undefined", undefined, undefined],
  ["bigint vs bigint", 1n, 1n],
  ["bigint vs number", 1n, 1],
  ["undefined property", { a: undefined }, { a: undefined }],
  ["array hole", [1, , 3], [1, undefined, 3]],
  ["Infinity", Infinity, Infinity],
];

const formatSamples = {
  date: ["2020-01-02", "2020-13-01", "2020-02-30", "2020-1-02"],
  "date-time": ["2020-01-02T03:04:05Z", "2020-01-02t03:04:05z", "2020-01-02 03:04:05Z", "not"],
  duration: ["P1Y", "P", "1Y", "PT1H"],
  email: ["a@example.com", "not an email", "a@b", "A@Example.COM"],
  hostname: ["example.com", "-bad.com", "a", "example.com."],
  "idn-email": ["a@example.com", "not", "user@xn--fsq.com"],
  "idn-hostname": ["example.com", "-x", "xn--fsq.com"],
  ipv4: ["127.0.0.1", "256.0.0.1", "01.0.0.1", "0.0.0.0"],
  ipv6: ["::1", "2001:db8::1", "not", "https://example.com"],
  iri: ["https://example.com", "not a uri"],
  "iri-reference": ["/a", "http://x", ":", "#f"],
  "json-pointer": ["", "/a/b", "a", "/~0", "/~2"],
  "json-pointer-uri-fragment": ["#/a/b~1c", "#/a b", "/a", "#"],
  regex: ["^[a-z]+$", "[", "\\u{1F600}", "\\a", "{", "\\p{L}"],
  "relative-json-pointer": ["0", "1/foo", "-1", "0#"],
  time: ["03:04:05Z", "03:04:05", "25:00:00Z", "03:04:05+00:00"],
  uri: ["https://example.com/a", "not a uri", "https://example.com/%zz"],
  "uri-reference": ["/a/b", "http://x", ":", "#f"],
  "uri-template": ["http://example.com/{id}", "{unclosed", "http://[::1]"],
  url: ["https://example.com/a?b=1", "not a url", "https://"],
  uuid: [
    "123e4567-e89b-12d3-a456-426614174000",
    "not-a-uuid",
    "123E4567-E89B-12D3-A456-426614174000",
  ],
};

test("equal matches Pi for the TypeBox Equal cases", () => {
  for (const [left, right] of equalCases) {
    assert.equal(equal(left, right), piEqual(left, right));
  }
});

test("equal matches Pi for prototype, NaN, Date, bytes, arrays and numbers", () => {
  for (const [name, left, right] of edgeCases) {
    assert.equal(equal(left, right), piEqual(left, right), name);
  }
});

test("formats exports the same frozen names as Pi", () => {
  assert.equal(Object.isFrozen(formats), true);
  assert.deepEqual(Object.keys(formats).sort(), Object.keys(piFormats).sort());
});

test("each format check matches Pi on the sample strings", () => {
  for (const [name, values] of Object.entries(formatSamples)) {
    assert.equal(typeof formats[name], "function", name);
    for (const value of values) {
      assert.equal(formats[name](value), piFormats[name](value), name + " " + JSON.stringify(value));
    }
  }
});

test("regex format uses ECMAScript unicode mode", () => {
  assert.equal(formats.regex("\\a"), false);
  assert.equal(formats.regex("{"), false);
  assert.equal(formats.regex("\\u{1F600}"), true);
  assert.equal(formats.regex("["), false);
});
