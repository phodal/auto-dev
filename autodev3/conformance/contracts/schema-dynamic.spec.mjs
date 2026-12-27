import { validateToolArguments as piValidate } from "../../../build/pi-reference/packages/ai/src/utils/validation.ts";
import { validateToolArguments as kotlinValidate } from "../../schema/js/validation.mjs";

function stable(value) {
  return JSON.stringify(value, (_key, item) => (typeof item === "bigint" ? `${item}n` : item));
}

function outcome(validate, schema, args) {
  const tool = { name: "dyn", description: "dynamic", parameters: schema };
  const call = { type: "toolCall", id: "dyn-1", name: "dyn", arguments: args };
  try {
    return { ok: true, value: validate(tool, call) };
  } catch (error) {
    return { ok: false, message: String(error?.message ?? error) };
  }
}

function compare(schema, args) {
  const expected = outcome(piValidate, schema, args);
  const actual = outcome(kotlinValidate, schema, args);
  expect(actual.ok, "Pi " + stable(expected.ok ? expected.value : expected.message) +
    " vs Kotlin " + stable(actual.ok ? actual.value : actual.message)).toBe(expected.ok);
  if (expected.ok) {
    expect(stable(actual.value)).toBe(stable(expected.value));
    expect(actual.value).not.toBe(args);
  } else {
    expect(actual.message.startsWith("Validation failed for tool \"dyn\":")).toBe(true);
    expect(expected.message.startsWith("Validation failed for tool \"dyn\":")).toBe(true);
  }
  return expected;
}

const nestedLocal = {
  $id: "https://example.com/root.json",
  type: "object",
  properties: {
    inner: {
      $id: "https://example.com/inner.json",
      type: "object",
      $defs: { X: { type: "integer" } },
      properties: { n: { $ref: "#/$defs/X" }, child: { $ref: "n.json" } },
    },
  },
  $defs: { n: { $id: "https://example.com/n.json", type: "integer" } },
};

const nestedRootPointer = {
  $id: "https://example.com/root.json",
  type: "object",
  $defs: { X: { type: "integer" } },
  properties: {
    inner: {
      $id: "https://example.com/inner.json",
      type: "object",
      properties: { n: { $ref: "#/$defs/X" } },
    },
  },
};

const anchored = {
  type: "object",
  properties: { n: { $ref: "#count" }, flag: { $ref: "#/$defs/Flag" } },
  $defs: {
    count: { $anchor: "count", type: "integer", minimum: 1 },
    Flag: { $id: "#flag", type: "boolean" },
  },
};

const combination = {
  type: "object",
  anyOf: [
    { type: "object", properties: { a: { type: "array", items: { type: "integer" } } }, required: ["a"] },
    { type: "object", properties: { b: { type: "boolean" } }, required: ["b"] },
  ],
  properties: { c: { type: "integer" } },
  required: ["c"],
};

const extra = {
  type: "object",
  properties: { a: { type: "string" } },
  unevaluatedProperties: { type: "integer" },
};

const extraClosed = {
  type: "object",
  allOf: [{ properties: { a: { type: "string" } } }, { properties: { b: { type: "integer" } } }],
  unevaluatedProperties: false,
};

const tuple = {
  type: "object",
  properties: {
    p: { type: "array", items: [{ type: "number" }], additionalItems: { type: "string" } },
    q: { type: "array", prefixItems: [{ type: "string" }], unevaluatedItems: false },
  },
};

const defaults = {
  type: "object",
  properties: {
    n: { type: "integer", default: 5 },
    s: { type: "string" },
    nested: { type: "object", properties: { limit: { type: "integer", default: 2 } } },
  },
};

const siblingRef = {
  type: "object",
  properties: {
    s: { $ref: "#/$defs/S", type: "integer" },
    n: { $ref: "#/$defs/N", minimum: 0 },
  },
  $defs: { S: { type: "string" }, N: { type: "integer" } },
};

const dynamic = {
  $id: "https://example.com/root.json",
  $dynamicAnchor: "node",
  type: "object",
  properties: { count: { $ref: "#/$defs/n" }, child: { $dynamicRef: "#node" } },
  $defs: { n: { type: "integer" } },
};

it("resolves nested $id bases, anchors and relative refs the same way as Pi", () => {
  compare(nestedLocal, { inner: { n: "3", child: "8" } });
  compare(nestedLocal, { inner: { n: "x" } });
  compare(nestedRootPointer, { inner: { n: "3" } });
  compare(anchored, { n: "3", flag: "true" });
  compare(anchored, { n: "0" });
  compare({
    type: "object",
    properties: { item: { $ref: "#/$defs/Item" } },
    $defs: { Item: { type: "object", properties: { id: { type: "integer" }, child: { $ref: "#/$defs/Item" } } } },
  }, { item: { id: "7", child: { id: "8" } } });
});

it("coerces combination schemas and sibling keywords on $ref nodes", () => {
  compare(combination, { a: "3", c: "2" });
  compare(combination, { b: "true", c: "2" });
  compare(siblingRef, { s: 4, n: "4" });
  compare(siblingRef, { n: "-1" });
  compare({
    type: "object",
    properties: { v: { anyOf: [{ $ref: "#/$defs/A" }, { $ref: "#/$defs/B" }] } },
    $defs: {
      A: { type: "object", properties: { k: { const: "x" }, n: { type: "number" } }, required: ["k"] },
      B: { type: "object", properties: { k: { const: "y" }, s: { type: "string" } }, required: ["k"] },
    },
  }, { v: { k: "x", n: "2" } });
});

it("keeps extra-field protection for unevaluated members and tuple tails", () => {
  compare(extra, { a: "x", b: 3 });
  compare(extra, { a: "x", b: "3" });
  compare(extraClosed, { a: "x", b: "2" });
  compare(extraClosed, { a: "x", b: 2, c: 1 });
  compare(tuple, { p: ["1", 2], q: ["x"] });
  compare(tuple, { p: ["1", "2"], q: ["x", 1] });
  compare({ type: "object", additionalProperties: { type: "integer" } }, { n: "4" });
  compare({ type: "object", properties: { a: { type: "string" } }, additionalProperties: false }, { a: "x", b: 1 });
});

it("treats defaults as annotations and still drops optional nulls", () => {
  const omitted = compare(defaults, { s: "x", nested: {} });
  expect(omitted.ok).toBe(true);
  expect(omitted.value).toEqual({ s: "x", nested: {} });
  compare(defaults, { n: null, s: "x" });
  compare(defaults, { n: "7", nested: { limit: null } });
  compare({
    type: "object",
    properties: { v: { anyOf: [{ type: "string" }, { type: "null" }], default: null } },
  }, { v: null });
});

it("applies $dynamicRef after coercion and still rejects invalid nested values", () => {
  compare(dynamic, { count: "2", child: { count: 3 } });
  compare(dynamic, { count: "2", child: { count: "3" } });
  compare(dynamic, { count: 1 });
});

const relativeCycle = {
  $id: "https://example.com/one/root.json",
  type: "object",
  properties: { n: { $ref: "item.json" } },
  $defs: {
    one: {
      $id: "https://example.com/one/item.json",
      allOf: [{ $id: "https://example.com/two/root.json", $ref: "item.json" }],
    },
    two: { $id: "https://example.com/two/item.json", type: "integer", minimum: 0 },
  },
};

const closedRef = {
  type: "object",
  $ref: "#/$defs/Closed",
  unevaluatedProperties: false,
  $defs: { Closed: { type: "object", properties: { a: { type: "string" } } } },
};

const nestedClosed = {
  type: "object",
  allOf: [{ $ref: "#/$defs/Closed" }],
  unevaluatedProperties: false,
  $defs: {
    Closed: { $ref: "#/$defs/Props", unevaluatedProperties: false },
    Props: { properties: { a: { type: "string" } } },
  },
};

it("isolates relative refs by base and follows $ref when collecting unevaluated keys", () => {
  compare(relativeCycle, { n: "3" });
  compare(relativeCycle, { n: -1 });
  compare(closedRef, { a: "x" });
  compare(closedRef, { a: "x", b: 1 });
  compare(nestedClosed, { a: "x" });
  compare(nestedClosed, { a: "x", b: 1 });
  compare({
    type: "object",
    properties: { node: { $ref: "#/$defs/Closed" } },
    $defs: {
      Closed: { type: "object", properties: { a: { type: "string" } }, unevaluatedProperties: { type: "integer" } },
    },
  }, { node: { a: "x", b: 2 } });
});
