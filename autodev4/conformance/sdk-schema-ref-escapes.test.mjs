import assert from "node:assert/strict";
import { test } from "node:test";
import { compile as piCompile } from "../../build/pi-reference/packages/schema/src/index.ts";
import { compile as kotlinCompile } from "../schema/js/validator.mjs";

function compareValue(schema, value, options) {
  const pi = piCompile(schema, options);
  const kt = kotlinCompile(schema, options);
  assert.equal(kt.check(value), pi.check(value));
  assert.deepEqual(kt.errors(value), pi.errors(value));
}

function sharedObject(keys, item) {
  const properties = {};
  for (const key of keys) properties[key] = item;
  return { type: "object", properties, required: keys };
}

const reservedKeys = ["%", "%2F", "%25", "#", "a#b", "a b", "a~b", "a/b", "~", "/", "\u00e9", "\u4e2d \u6587", "100%", "\ud800", "\udc00%", "a/\ud800%2F", ""];

test("acyclic shared subschemas compile when property names need fragment encoding", () => {
  const item = { type: "number" };
  for (const key of reservedKeys) {
    const schema = sharedObject([key, "other"], item);
    compareValue(schema, { [key]: 1, other: 2 });
    compareValue(schema, { [key]: "x", other: 2 });
    compareValue(schema, { [key]: 1, other: 2 }, { draft: "7" });
  }
});

test("percent sequences stay distinct from decoded pointer tokens", () => {
  const slash = { type: "string", const: "slash" };
  const encoded = { type: "string", const: "pct" };
  const schema = {
    type: "object",
    properties: {
      "/": slash,
      "%2F": encoded,
      otherSlash: slash,
      otherPct: encoded,
    },
    required: ["/", "%2F", "otherSlash", "otherPct"],
  };
  compareValue(schema, { "/": "slash", "%2F": "pct", otherSlash: "slash", otherPct: "pct" });
  compareValue(schema, { "/": "pct", "%2F": "slash", otherSlash: "slash", otherPct: "pct" });
  const percent = { type: "string", const: "pct25" };
  const bare = { type: "string", const: "pct" };
  const mixed = {
    type: "object",
    properties: { "%": bare, "%25": percent, otherBare: bare, otherPct: percent },
    required: ["%", "%25", "otherBare", "otherPct"],
  };
  compareValue(mixed, { "%": "pct", "%25": "pct25", otherBare: "pct", otherPct: "pct25" });
  compareValue(mixed, { "%": "pct25", "%25": "pct", otherBare: "pct", otherPct: "pct25" });
});

test("multi-segment pointers encode every reserved token", () => {
  const item = { type: "integer", minimum: 1 };
  const schema = {
    type: "object",
    properties: {
      "wrap %": {
        type: "object",
        properties: { "a/b": item, "c~d": item, "%2F": item },
      },
      other: item,
    },
  };
  compareValue(schema, { "wrap %": { "a/b": 1, "c~d": 2, "%2F": 3 }, other: 4 });
  compareValue(schema, { "wrap %": { "a/b": 0, "c~d": 2, "%2F": 3 }, other: 4 });
});

test("shared $defs names and nested maps encode generated fragments", () => {
  const item = { type: "boolean" };
  compareValue({ $defs: { "%": item }, properties: { flag: item } }, { flag: true });
  compareValue({ $defs: { "%": item }, properties: { flag: item } }, { flag: "yes" });
  compareValue({ definitions: { "%25": item }, properties: { flag: item } }, { flag: false }, { draft: "7" });
  const nested = { type: "object", additionalProperties: item, properties: { "%": item } };
  compareValue(nested, { "%": true, more: false });
  compareValue(nested, { "%": true, more: 1 });
});

test("absolute $id resources keep encoded fragments on generated refs", () => {
  const item = { type: "number" };
  const rooted = {
    $id: "https://example.com/root.json",
    type: "object",
    properties: { "%": item, other: item },
  };
  compareValue(rooted, { "%": 1, other: 2 });
  compareValue(rooted, { "%": 1, other: "x" });

  const inner = {
    $id: "https://example.com/inner.json",
    type: "object",
    properties: { "%": item, "a b": item },
  };
  const outer = {
    $id: "https://example.com/outer.json",
    type: "object",
    properties: { nested: inner, copy: item },
  };
  compareValue(outer, { nested: { "%": 1, "a b": 2 }, copy: 3 });
  compareValue(outer, { nested: { "%": 1, "a b": 2 }, copy: false });

  const cross = {
    $id: "https://example.com/root.json",
    type: "object",
    properties: {
      a: { $id: "https://example.com/a.json", type: "object", properties: { "%": item } },
      b: { $id: "https://example.com/b.json", type: "object", properties: { y: item } },
    },
  };
  compareValue(cross, { a: { "%": 1 }, b: { y: 2 } });
  compareValue(cross, { a: { "%": 1 }, b: { y: "no" } });
});

test("cycles through reserved property names keep recursive refs", () => {
  for (const key of reservedKeys) {
    const node = {
      type: "object",
      properties: { n: { type: "integer" }, self: null },
      required: ["n"],
    };
    node.properties.self = node;
    const schema = { type: "object", properties: { [key]: node } };
    compareValue(schema, { [key]: { n: 1, self: { n: 2 } } });
    compareValue(schema, { [key]: { n: 1, self: { n: "x" } } });
    compareValue(schema, { [key]: { n: 1, self: { n: 2 } } }, { draft: "7" });
  }

  const shared = {
    type: "object",
    properties: { n: { type: "integer" }, child: null },
    required: ["n"],
  };
  shared.properties.child = shared;
  const dag = { type: "object", properties: { "%": shared, other: shared } };
  compareValue(dag, { "%": { n: 1, child: { n: 2 } }, other: { n: 3 } });
  compareValue(dag, { "%": { n: 1, child: { n: false } }, other: { n: 3 } });

  const rooted = {
    $id: "https://example.com/cycle.json",
    type: "object",
    properties: { n: { type: "integer" }, "%": null },
    required: ["n"],
  };
  rooted.properties["%"] = rooted;
  compareValue(rooted, { n: 1, "%": { n: 2 } });
  compareValue(rooted, { n: 1, "%": { n: "x" } });
});
