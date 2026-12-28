import assert from "node:assert/strict";
import { test } from "node:test";
import { compile as piCompile } from "../../build/pi-reference/packages/schema/src/index.ts";
import { compile as kotlinCompile } from "../schema/js/validator.mjs";

function thrown(run) {
  try {
    return { ok: true, value: run() };
  } catch (error) {
    return { ok: false, message: String(error?.message ?? error) };
  }
}

function compareValue(schema, value, options) {
  const pi = thrown(() => piCompile(schema, options));
  const kt = thrown(() => kotlinCompile(schema, options));
  assert.equal(kt.ok, pi.ok, (pi.ok ? "ok" : pi.message) + " vs " + (kt.ok ? "ok" : kt.message));
  if (!pi.ok) return;
  assert.equal(kt.value.check(value), pi.value.check(value));
  assert.deepEqual(kt.value.errors(value), pi.value.errors(value));
}

function countedDag(depth) {
  let reads = 0;
  const leaf = {};
  Object.defineProperty(leaf, "type", {
    enumerable: true,
    configurable: true,
    get() {
      reads += 1;
      return "string";
    },
  });
  let node = leaf;
  for (let i = 0; i < depth; i += 1) {
    const shared = node;
    const next = {};
    Object.defineProperty(next, "anyOf", {
      enumerable: true,
      configurable: true,
      get() {
        reads += 1;
        return [shared, shared];
      },
    });
    node = next;
  }
  return { schema: node, reads: () => reads };
}

function nestedSelf(id) {
  const inner = {
    $id: id,
    type: "object",
    properties: { n: { type: "integer" }, child: null },
    required: ["n"],
  };
  inner.properties.child = inner;
  return {
    $id: "https://example.com/outer.json",
    type: "object",
    properties: { nested: inner },
  };
}

function sameNode() {
  const node = {
    type: "object",
    properties: { n: { type: "integer" }, child: null },
    required: ["n"],
  };
  node.properties.child = node;
  return node;
}

test("bare type checks do not traverse shared or cyclic instance data", () => {
  let reads = 0;
  let value = { get field() { reads++; return "text"; } };
  for (let i = 0; i < 12; i++) value = { left: value, right: value };
  const numeric = kotlinCompile({ type: "number" });
  assert.equal(numeric.check(value), piCompile({ type: "number" }).check(value));
  assert.equal(reads, 0);
  value.loop = value;
  const cycle = [];
  cycle.push(cycle);
  for (const data of [value, cycle]) {
    for (const type of ["number", "object", "array", "bytes"]) compareValue({ type }, data);
  }
  assert.equal(reads, 0);
});

test("shared values with constraints are converted once and reject true cycles", () => {
  let reads = 0;
  const shared = { get count() { reads++; return 1; } };
  const data = { a: shared, b: shared };
  const schema = kotlinCompile({ type: "object", required: ["a", "b"] });
  assert.ok(schema.check(data));
  assert.equal(reads, 1);
  data.loop = data;
  assert.throws(() => schema.check(data), /circular/i);
});

test("shared schema DAG compile stays linear and matches Pi", () => {
  const reads = [];
  for (const depth of [6, 8, 10]) {
    const item = countedDag(depth);
    const compiled = kotlinCompile(item.schema);
    reads.push(item.reads());
    assert.equal(compiled.check("ok"), piCompile(item.schema).check("ok"));
    assert.equal(compiled.check(1), piCompile(item.schema).check(1));
    assert.deepEqual(compiled.errors(1), piCompile(item.schema).errors(1));
  }
  assert.equal(reads[0] < 80, true, "depth 6 reads " + reads[0]);
  assert.equal(reads[1] < 80, true, "depth 8 reads " + reads[1]);
  assert.equal(reads[2] < 80, true, "depth 10 reads " + reads[2]);
  assert.equal(reads[2] < reads[0] * 3, true, reads.join(","));
});

test("bare type check does not expand a shared DAG in $defs", () => {
  const item = countedDag(8);
  const schema = { type: "string", title: "leaf", $defs: { dag: item.schema } };
  const compiled = kotlinCompile(schema);
  assert.equal(item.reads() < 80, true, "bare defs reads " + item.reads());
  assert.equal(compiled.check("ok"), true);
  assert.equal(compiled.check(1), false);
  compareValue(schema, "ok");
  compareValue(schema, 1);
});

test("shared subschemas keep validation and errors", () => {
  const shared = { type: "integer", minimum: 1 };
  const schema = { type: "object", properties: { a: shared, b: shared }, required: ["a", "b"] };
  compareValue(schema, { a: 1, b: 2 });
  compareValue(schema, { a: 0, b: 2 });
  const dag = countedDag(4);
  compareValue({ anyOf: [dag.schema, { type: "boolean" }] }, "x");
  compareValue({ anyOf: [dag.schema, { type: "boolean" }] }, 1);
});

test("nested $id self-reference uses the schema resource when embedded", () => {
  for (const id of ["https://example.com/inner.json", "inner.json", "schemas/inner.json"]) {
    const schema = nestedSelf(id);
    compareValue(schema, { nested: { n: 1, child: { n: 2 } } });
    compareValue(schema, { nested: { n: 1, child: { n: "x" } } });
    compareValue(schema, { nested: { n: 1, child: { n: 2 } } }, { draft: "7" });
    compareValue(schema, { nested: { n: 1, child: { n: "x" } } }, { draft: "7" });
  }
});

test("same-node nesting and root $id cycles keep errors", () => {
  compareValue(sameNode(), { n: 1, child: { n: 2 } });
  compareValue(sameNode(), { n: 1, child: { n: "x" } });
  const rooted = {
    $id: "https://example.com/inner.json",
    type: "object",
    properties: { n: { type: "integer" }, child: null },
    required: ["n"],
  };
  rooted.properties.child = rooted;
  compareValue(rooted, { n: 1, child: { n: 2 } });
  compareValue(rooted, { n: 1, child: {} });
  const relative = {
    $id: "schemas/tool.json",
    type: "object",
    properties: { n: { type: "integer" }, child: null },
    required: ["n"],
  };
  relative.properties.child = relative;
  compareValue(relative, { n: 1, child: { n: 2 } });
  compareValue(relative, { n: 1, child: { n: false } });
});

test("shared nodes across nested resources and remote documents match Pi", () => {
  const shared = { type: "integer", minimum: 1 };
  const schema = {
    $id: "https://example.com/root.json",
    type: "object",
    properties: {
      a: { $id: "https://example.com/a.json", type: "object", properties: { x: shared } },
      b: { $id: "https://example.com/b.json", type: "object", properties: { y: shared } },
    },
  };
  compareValue(schema, { a: { x: 1 }, b: { y: 2 } });
  compareValue(schema, { a: { x: 0 }, b: { y: 2 } });
  const inner = {
    $id: "inner.json",
    type: "object",
    properties: { n: { type: "integer" }, child: null },
    required: ["n"],
  };
  inner.properties.child = inner;
  const remote = {
    $id: "https://example.com/remote.json",
    type: "object",
    properties: { nested: inner },
  };
  const options = { schemas: { "https://example.com/remote.json": remote } };
  compareValue({ $ref: "https://example.com/remote.json" }, { nested: { n: 1, child: { n: 2 } } }, options);
  compareValue({ $ref: "https://example.com/remote.json" }, { nested: { n: 1, child: { n: "x" } } }, options);
});

test("non-enumerable resource identifiers work for sharing, recursion and anchors", () => {
  for (const draft of ["7", "2020-12"]) {
    const inner = sameNode();
    Object.defineProperty(inner, "$id", { value: "inner.json" });
    const schema = { properties: { a: inner, b: inner, other: { $ref: "inner.json" } } };
    for (const name of ["a", "b", "other"]) {
      compareValue(schema, { [name]: { n: 1, child: { n: 2 } } }, { draft });
      compareValue(schema, { [name]: { n: 1, child: { n: "x" } } }, { draft });
    }
  }
  for (const anchor of ["$anchor", "$dynamicAnchor"]) {
    const item = Object.defineProperty({ type: "integer" }, anchor, { value: "item" });
    const schema = { $defs: { item }, $ref: "#item" };
    compareValue(schema, "not an integer");
    compareValue(schema, 1);
  }
});

test("shared enum objects stay data values", () => {
  const point = { a: 1 };
  compareValue({ enum: [point, point] }, { a: 1 });
  compareValue({ enum: [point, point] }, { a: 2 });
});

test("cyclic JS schemas still coerce and reject like Pi", () => {
  const node = { anyOf: [{ type: "number" }] };
  node.anyOf.push({ type: "array", items: node });
  compareValue(node, 42, { coerce: true });
  compareValue(node, ["1", ["2"]], { coerce: true });
  compareValue(node, {});
  const pi = piCompile(node, { coerce: true });
  const kt = kotlinCompile(node, { coerce: true });
  assert.deepEqual(kt.parse(["1", ["2"]]), pi.parse(["1", ["2"]]));
  assert.equal(kt.parse({}).ok, pi.parse({}).ok);
});
