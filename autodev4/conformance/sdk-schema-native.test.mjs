import assert from "node:assert/strict";
import { test } from "node:test";
import { bigint, nullable } from "../schema/js/builders.mjs";
import { compile } from "../schema/js/validator.mjs";
import { Coercer, Compiler } from "./schema-internals.mjs";

test("JS bigint bounds reject numbers and keep TypeBox messages", () => {
  const metric = nullable(bigint({ minimum: 0n }));
  assert.equal(compile(metric).check(3n), true);
  assert.equal(compile(metric).check(-1n), false);
  assert.equal(compile(metric).check(3), false);
  assert.equal(compile({ type: "bigint", minimum: 0n }).check(5n), true);
  assert.equal(compile({ type: "bigint", minimum: 0n }).check(-1n), false);
  assert.equal(compile({ type: "bigint" }).check(5), false);
  assert.deepEqual(compile({ type: "bigint" }).errors(2), [
    { path: "", keyword: "type", message: "expected bigint, got integer" },
  ]);
  assert.deepEqual(compile({ type: "bigint", minimum: 0n }).errors(-2n), [
    { path: "", keyword: "minimum", message: "expected >= 0" },
  ]);
  assert.equal(compile({ type: "bigint", maximum: 10n, multipleOf: 5n }).check(10n), true);
  assert.equal(compile({ type: "bigint", multipleOf: 5n }).check(7n), false);
  assert.equal(compile({ type: "bigint", exclusiveMaximum: 3n }).check(3n), false);
});

test("bigint multipleOf stays exact for large values", () => {
  const five = compile({ type: "bigint", multipleOf: 5n });
  assert.equal(five.check(10n ** 400n), true);
  assert.equal(five.check(10n ** 400n + 1n), false);
  assert.equal(compile({ multipleOf: 0n }).check(4n), false);
  assert.equal(compile({ multipleOf: 0.5 }).check(3n), false);
});

test("undefined, required undefined and optional undefined follow TypeBox", () => {
  assert.equal(compile({ type: "undefined" }).check(undefined), true);
  assert.equal(compile({ type: "undefined" }).check(null), false);
  const required = compile({
    type: "object",
    properties: { selection: { const: "average" }, principalId: { type: "undefined" } },
    required: ["selection", "principalId"],
  });
  assert.equal(required.check({ selection: "average", principalId: undefined }), true);
  assert.equal(required.check({ selection: "average" }), false);
  assert.deepEqual(required.errors({ selection: "average" }), [
    { path: "/principalId", keyword: "required", message: "missing" },
  ]);
  const name = compile({
    type: "object",
    properties: { name: { type: "string" } },
    required: ["name"],
  });
  assert.equal(name.check({ name: undefined }), false);
  assert.deepEqual(name.errors({ name: undefined }), [
    { path: "/name", keyword: "required", message: "missing" },
  ]);
  const optional = compile({
    type: "object",
    properties: { path: { type: "string" }, offset: { type: "integer", minimum: 1 } },
    required: ["path"],
    additionalProperties: false,
  });
  assert.equal(optional.check({ path: "a.ts", offset: undefined }), true);
  assert.equal(optional.check({ path: undefined }), false);
  for (const property of [
    { anyOf: [{ type: "string" }, { type: "undefined" }] },
    {},
  ]) {
    const schema = { type: "object", properties: { a: property }, required: ["a"] };
    assert.equal(compile(schema).check({ a: undefined }), true);
    assert.equal(compile(schema).check({}), false);
  }
});

test("bytes are Uint8Array values, not objects, and keep length bounds", () => {
  const data = compile({ type: "object", properties: { data: { type: "bytes", maxLength: 4 } } });
  assert.equal(data.check({ data: new Uint8Array(4) }), true);
  assert.equal(data.check({ data: new Uint8Array(5) }), false);
  assert.equal(data.check({ data: [1, 2] }), false);
  assert.deepEqual(data.errors({ data: new Uint8Array(5) }), [
    { path: "/data", keyword: "maxLength", message: "expected at most 4 bytes" },
  ]);
  assert.equal(compile({ type: "object" }).check(new Uint8Array(1)), false);
  assert.equal(compile({ type: ["object", "bytes"] }).check(new Uint8Array(1)), true);
  const forged = { ["\u0000t"]: "bytes", ["\u0000d"]: [1] };
  assert.equal(compile({ type: "bytes" }).check(forged), false);
  assert.equal(compile({ type: "object" }).check(forged), true);
  assert.equal(compile({ type: "object" }).check(new Date(0)), true);
  assert.equal(compile({ type: "bytes" }).check(new Date(0)), false);
});

test("NaN and Infinity are not numbers or integers", () => {
  const schemas = [
    { type: "number" },
    { type: "integer" },
    { type: "number", minimum: 0 },
    { type: ["number", "string"] },
    { anyOf: [{ type: "number" }, { type: "null" }] },
    { type: "object", properties: { a: { type: "number" } } },
  ];
  for (const schema of schemas) {
    const check = compile(schema).check;
    for (const value of [Number.NaN, Number.POSITIVE_INFINITY, Number.NEGATIVE_INFINITY]) {
      const input = schema.type === "object" ? { a: value } : value;
      assert.equal(check(input), false);
    }
  }
  assert.deepEqual(compile({ type: "number" }).errors(Number.NaN), [
    { path: "", keyword: "type", message: "expected number, got NaN" },
  ]);
});

test("leaf object checks ignore key order and count code points", () => {
  const check = compile({
    type: "object",
    properties: { a: { const: 1 }, b: { type: "string" }, c: { type: "integer", minimum: 0 } },
    required: ["a", "c"],
    additionalProperties: false,
  }).check;
  assert.equal(check({ a: 1, b: "x", c: 0 }), true);
  assert.equal(check({ c: 0, b: "x", a: 1 }), true);
  assert.equal(check({ b: "x", c: 0, a: 1 }), true);
  assert.equal(check({ a: 1, c: 0, a2: 1 }), false);
  assert.equal(check({ c: -1, a: 1 }), false);
  assert.equal(check({ c: 0, b: 1, a: 1 }), false);
  assert.equal(check({ c: 0, b: undefined, a: 1 }), true);
  assert.equal(check({ c: 0, b: "x" }), false);
  assert.equal(compile({ type: "string", minLength: 2 }).check("\uD800A"), true);
  assert.equal(compile({ type: "string", maxLength: 1 }).check("\uD800A"), false);
  assert.equal(compile({ type: "string", maxLength: 1 }).check("\uD800"), true);
  assert.equal(compile({ type: "string", maxLength: 1 }).check("\uD83D\uDE00"), true);
  assert.equal(compile({ type: "string", minLength: 2 }).check("\uD83D\uDE00"), false);
  assert.equal(compile({ type: "string", minLength: 2 }).check("\uDC00\uD800"), true);
});

test("bigint convertOnly and coerce truncate finite numbers like BigInt(Math.trunc)", () => {
  const schema = { type: "bigint" };
  const kernel = new Coercer(new Compiler(schema, { coerce: true }));
  const validator = compile(schema, { coerce: true });
  const magnitudes = [0, 0.75, 1.25, 2 ** 53, 2 ** 63, 2 ** 64, 1e20, 1e23, Number.MAX_VALUE];
  for (const input of magnitudes.flatMap(value => [value, -value])) {
    const expected = BigInt(Math.trunc(input));
    assert.equal(kernel.convertOnly(input), expected);
    assert.equal(validator.coerce(input), expected);
    assert.equal(validator.parse(input).value, expected);
  }
});
