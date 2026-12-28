import assert from "node:assert/strict";
import { test } from "node:test";
import { compile as piCompile } from "../../build/pi-reference/packages/schema/src/index.ts";

import { compile as kotlinCompile } from "../schema/js/validator.mjs";

function deepFreeze(value) {
  if (typeof value === "object" && value !== null && !Object.isFrozen(value)) {
    Object.freeze(value);
    for (const child of Object.values(value)) deepFreeze(child);
  }
  return value;
}

function thrown(run) {
  try {
    return { ok: true, value: run() };
  } catch (error) {
    return { ok: false, message: String(error?.message ?? error) };
  }
}

function compareCompile(schema, options) {
  const pi = thrown(() => piCompile(schema, options));
  const kt = thrown(() => kotlinCompile(schema, options));
  assert.equal(kt.ok, pi.ok, "compile " + (pi.ok ? "ok" : pi.message) + " vs " + (kt.ok ? "ok" : kt.message));
  return pi.ok ? { pi: pi.value, kt: kt.value } : null;
}

function compareValue(schema, value, options) {
  const compiled = compareCompile(schema, options);
  if (!compiled) return;
  const { pi, kt } = compiled;
  assert.equal(kt.check(value), pi.check(value));
  assert.deepEqual(kt.errors(value), pi.errors(value));
  const piValid = pi.validate(value);
  const ktValid = kt.validate(value);
  assert.equal(ktValid.ok, piValid.ok);
  if (piValid.ok) {
    assert.equal(ktValid.value, value);
    assert.equal(piValid.value, value);
  } else {
    assert.deepEqual(ktValid.errors, piValid.errors);
  }
  if (options?.coerce === true) {
    sameJs(kt.coerce(value), pi.coerce(value));
    const piParsed = pi.parse(value);
    const ktParsed = kt.parse(value);
    assert.equal(ktParsed.ok, piParsed.ok);
    if (piParsed.ok) sameJs(ktParsed.value, piParsed.value);
    else assert.deepEqual(ktParsed.errors, piParsed.errors);
  } else {
    assert.equal("coerce" in kt, false);
    assert.equal("parse" in kt, false);
  }
}

function sameJs(actual, expected) {
  if (typeof expected === "bigint" || typeof expected === "undefined" || expected === null) {
    assert.equal(actual, expected);
    return;
  }
  if (typeof expected === "number" && Number.isNaN(expected)) {
    assert.equal(Number.isNaN(actual), true);
    return;
  }
  if (expected instanceof Uint8Array) {
    assert.equal(actual instanceof Uint8Array, true);
    assert.deepEqual(Array.from(actual), Array.from(expected));
    return;
  }
  if (Array.isArray(expected)) {
    assert.equal(Array.isArray(actual), true);
    assert.equal(actual.length, expected.length);
    for (let i = 0; i < expected.length; i++) sameJs(actual[i], expected[i]);
    return;
  }
  if (expected && typeof expected === "object") {
    assert.equal(actual && typeof actual === "object", true);
    assert.deepEqual(Object.keys(actual), Object.keys(expected));
    for (const key of Object.keys(expected)) sameJs(actual[key], expected[key]);
    return;
  }
  assert.equal(actual, expected);
}

const read = {
  type: "object",
  properties: { path: { type: "string" }, offset: { type: "integer", minimum: 1 } },
  required: ["path"],
  additionalProperties: false,
};

const emailFormats = {
  email: (value) => value.includes("@") && !value.includes(" "),
};

test("strict check, errors, pointer escape and detached check match Pi", () => {
  compareValue(read, { path: "a.ts" });
  compareValue(read, { offset: 0, extra: true });
  compareValue({ type: "object", properties: { "a/b~c": { type: "string" } } }, { "a/b~c": 1 });
  const compiled = compareCompile(read);
  const { check } = compiled.kt;
  assert.deepEqual([{ path: "a" }, { path: 1 }].filter(check), [{ path: "a" }]);
  assert.equal(compiled.pi.check({ path: "a" }), true);
});

test("format stays annotation unless formats are explicit", () => {
  const schema = { type: "string", format: "email" };
  compareValue(schema, "not an email");
  compareValue(schema, "not an email", { formats: emailFormats });
  compareValue(schema, "a@example.com", { formats: emailFormats });
});

test("draft, schemas, unresolved refs and frozen input match Pi", () => {
  const draft7 = { definitions: { s: { type: "string" } }, $ref: "#/definitions/s", maxLength: 1 };
  compareValue(draft7, "ab", { draft: "7" });
  compareValue(draft7, "ab");
  const point = { type: "object", properties: { x: { type: "number" } }, required: ["x"] };
  compareValue({ $ref: "https://example.com/point.json" }, { x: 1 }, {
    schemas: { "https://example.com/point.json": point },
  });
  compareCompile({ $ref: "https://example.com/missing.json" });
  compareCompile({ properties: { a: 1 } });
  const frozen = deepFreeze(structuredClone({ type: "object", properties: { n: { type: "integer" } } }));
  const before = JSON.stringify(frozen);
  compareValue(frozen, { n: 1 });
  assert.equal(JSON.stringify(frozen), before);
  const dangling = { type: "object", properties: { t: { $ref: "#/definitions/Missing" } } };
  compareValue(dangling, { t: 1 }, { unresolvedRefs: "reject" });
  compareValue(dangling, {}, { unresolvedRefs: "reject" });
});

test("coerce identity, clone, parse and validate match Pi", () => {
  const schema = {
    type: "object",
    properties: { count: { type: "number" }, tags: { type: "array", items: { type: "string" } } },
    required: ["count", "tags"],
  };
  const input = { count: "42", tags: "a" };
  compareValue(schema, input, { coerce: true });
  const compiled = compareCompile(schema, { coerce: true });
  const unchanged = { count: 42, tags: ["a"] };
  assert.equal(compiled.kt.coerce(unchanged), unchanged);
  assert.equal(compiled.pi.coerce(unchanged), unchanged);
  const nested = { a: { b: [1, 2] }, c: { d: "1" } };
  const nestedSchema = {
    type: "object",
    properties: {
      a: { type: "object", properties: { b: { type: "array", items: { type: "number" } } } },
      c: { type: "object", properties: { d: { type: "number" } } },
    },
  };
  const coerced = compiled.kt.coerce(input);
  assert.notEqual(coerced, input);
  assert.deepEqual(input, { count: "42", tags: "a" });
  const nestedCompiled = compareCompile(nestedSchema, { coerce: true });
  const nestedCoerced = nestedCompiled.kt.coerce(nested);
  assert.equal(nestedCoerced.a, nested.a);
  compareValue(nestedSchema, nested, { coerce: true });
  compareValue(schema, { count: 42, tags: ["a"] }, { coerce: true });
  compareValue(schema, { count: "42", tags: "a" });
});

test("byte length bounds apply to bytes alternatives in type arrays", () => {
  for (const type of ["bytes", ["bytes"]]) {
    compareValue({ type, minLength: 2 }, new Uint8Array(1));
    compareValue({ type, maxLength: 4 }, new Uint8Array(5));
  }
  const union = kotlinCompile({ type: ["bytes", "null"], minLength: 2, maxLength: 4 });
  assert.equal(union.check(new Uint8Array(1)), false);
  assert.equal(union.check(new Uint8Array(5)), false);
  assert.equal(union.check(null), true);
});

test("JS bigint, undefined, bytes, NaN and required undefined match Pi", () => {
  compareValue({ type: "bigint", minimum: 0n }, 5n);
  compareValue({ type: "bigint", minimum: 0n }, -1n);
  compareValue({ type: "bigint" }, 5);
  compareValue({ type: "undefined" }, undefined);
  compareValue({ type: "undefined" }, null);
  compareValue({
    type: "object",
    properties: { selection: { const: "average" }, principalId: { type: "undefined" } },
    required: ["selection", "principalId"],
  }, { selection: "average", principalId: undefined });
  compareValue({
    type: "object",
    properties: { name: { type: "string" } },
    required: ["name"],
  }, { name: undefined });
  compareValue({
    type: "object",
    properties: { path: { type: "string" }, offset: { type: "integer" } },
    required: ["path"],
  }, { path: "a.ts", offset: undefined });
  compareValue({ type: "bytes", maxLength: 4 }, new Uint8Array(4));
  compareValue({ type: "object", properties: { data: { type: "bytes", maxLength: 4 } } }, { data: new Uint8Array(5) });
  compareValue({ type: "object" }, new Uint8Array(1));
  compareValue({ type: "number" }, Number.NaN);
  compareValue({ type: "number" }, Number.POSITIVE_INFINITY);
  compareValue({ type: ["object", "bytes"] }, new Uint8Array(1));
});

test("cyclic schema objects and recursive refs match Pi", () => {
  const node = { anyOf: [{ type: "number" }] };
  node.anyOf.push({ type: "array", items: node });
  compareValue(node, 42, { coerce: true });
  compareValue(node, ["1", ["2"]], { coerce: true });
  const tree = {
    type: "object",
    properties: { value: { type: "number" }, children: { type: "array", items: { $ref: "#" } } },
    required: ["value"],
  };
  compareValue(tree, { value: 1, children: [{ value: 2, children: [{ value: 3 }] }] });
  compareValue(tree, { value: 1, children: [{ value: 2, children: [{}] }] });
});

test("inherited schema keywords and enumerable properties are checked", () => {
  const closed = {
    type: "object", required: ["path"], properties: { path: { type: "string" } }, additionalProperties: false,
  };
  for (const compile of [piCompile, kotlinCompile]) {
    const check = compile(closed).check;
    assert.equal(check(Object.assign(Object.create({ other: 1 }), { path: "a.ts" })), false);
    assert.equal(check(Object.create({ path: "a.ts" })), true);
    assert.equal(compile(Object.create({ type: "string", minLength: 2 })).check("a"), false);
  }
});

test("a literal __proto__ input key stays an own property throughout conversion", () => {
  const schema = { type: "object", properties: { ["__proto__"]: { type: "integer" }, n: { type: "number" } } };
  const input = JSON.parse('{"__proto__":"12","n":"3"}');
  const parsed = kotlinCompile(schema, { coerce: true }).parse(input);
  assert.deepEqual(parsed, piCompile(schema, { coerce: true }).parse(input));
  assert.equal(Object.hasOwn(parsed.value, "__proto__"), true);
  assert.equal(Object.getPrototypeOf(parsed.value), Object.prototype);
  assert.equal(parsed.value["__proto__"], 12);
  assert.equal(input["__proto__"], "12");
});

test("a custom format may recursively call the same compiled validator", () => {
  const validator = kotlinCompile({ type: "string", format: "checked" }, {
    formats: { checked: text => text === "check" && !validator.check(1) },
  });
  assert.equal(validator.check("check"), true);
  assert.equal(validator.check("other"), false);
  assert.deepEqual(validator.errors("check"), []);
});
