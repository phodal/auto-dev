import assert from "node:assert/strict";
import { test } from "node:test";
import { compile as piCompile } from "../../build/pi-reference/packages/schema/src/index.ts";
import { compile as kotlinCompile } from "../schema/js/validator.mjs";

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

function compareValue(schema, value, options) {
  const pi = piCompile(schema, options);
  const kt = kotlinCompile(schema, options);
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
  }
}

const nul = "\u0000x";
const soh = "\u0001x";
const tagged = "\u0000t";
const closed = (key, property) => ({
  type: "object",
  properties: { [key]: property },
  required: [key],
  additionalProperties: false,
});

test("NUL, SOH and sentinel property names match Pi for check, errors and paths", () => {
  for (const key of [nul, soh, tagged, "\u0000d", "\u0001\u0000x", "a/\u0000~b"]) {
    const schema = closed(key, { type: "string" });
    compareValue(schema, { [key]: "ok" });
    compareValue(schema, {});
    compareValue(schema, { [key]: 1 });
    compareValue(schema, { [key]: "ok", extra: true });
  }
  compareValue(
    {
      type: "object",
      properties: {
        a: {
          type: "object",
          properties: { [nul]: { type: "string" } },
          required: [nul],
          additionalProperties: false,
        },
      },
    },
    { a: { [nul]: "ok" } },
  );
});

test("propertyNames, patternProperties, dependentRequired and boolean schemas keep original keys", () => {
  compareValue({ type: "object", propertyNames: { maxLength: 2 } }, { [nul]: 1 });
  compareValue({ type: "object", propertyNames: { minLength: 3 } }, { [nul]: 1 });
  compareValue({ type: "object", propertyNames: { maxLength: 2 } }, { [soh]: 1 });
  compareValue(
    { type: "object", patternProperties: { "^\u0000": { type: "string" } }, additionalProperties: false },
    { [nul]: "ok" },
  );
  compareValue(
    { type: "object", patternProperties: { "^\u0000": { type: "string" } }, additionalProperties: false },
    { [nul]: 1 },
  );
  compareValue({ type: "object", dependentRequired: { [nul]: ["y"] } }, { [nul]: 1 });
  compareValue({ type: "object", dependentRequired: { [nul]: ["y"] } }, { [nul]: 1, y: 2 });
  compareValue(closed(nul, true), { [nul]: "ok" });
  compareValue({ type: "object", properties: { [nul]: false } }, { [nul]: "ok" });
  compareValue({ const: { [nul]: 1 } }, { [nul]: 1 });
  compareValue({ enum: [{ [nul]: 1 }] }, { [nul]: 1 });
});

test("coerce and parse keep special keys and still convert declared fields", () => {
  const schema = closed(nul, { type: "number" });
  compareValue(schema, { [nul]: "3" }, { coerce: true });
  compareValue(schema, { [nul]: 3 }, { coerce: true });
  compareValue(closed(soh, { type: "integer" }), { [soh]: "4" }, { coerce: true });
  compareValue(
    {
      type: "object",
      properties: { [tagged]: { type: "bytes", maxLength: 2 } },
      required: [tagged],
      additionalProperties: false,
    },
    { [tagged]: new Uint8Array([1, 2]) },
    { coerce: true },
  );
});

test("bytes stay distinct from objects whose keys copy the sentinel names", () => {
  const forged = { ["\u0000t"]: "bytes", ["\u0000d"]: [1] };
  compareValue({ type: "bytes" }, forged);
  compareValue({ type: "object" }, forged);
  compareValue({ type: "object" }, new Uint8Array([1]));
  compareValue({ type: "bytes", maxLength: 4 }, new Uint8Array(4));
  compareValue({ type: ["object", "bytes"] }, new Uint8Array([1]));
  compareValue(closed(tagged, { type: "string" }), { [tagged]: "bytes" });
  compareValue(
    { type: "object", properties: { data: { type: "bytes" } }, required: ["data"] },
    { data: forged },
  );
});
