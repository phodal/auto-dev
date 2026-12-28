import assert from "node:assert/strict";
import { test } from "node:test";
import { compile as piCompile } from "../../build/pi-reference/packages/schema/src/index.ts";
import { compile as kotlinCompile } from "../schema/js/validator.mjs";

function compareCoerce(schema, value, options = { coerce: true }) {
  const pi = piCompile(schema, options);
  const kt = kotlinCompile(schema, options);
  assert.deepEqual(kt.coerce(value), pi.coerce(value));
  const piParsed = pi.parse(value);
  const ktParsed = kt.parse(value);
  assert.equal(ktParsed.ok, piParsed.ok);
  if (piParsed.ok) assert.deepEqual(ktParsed.value, piParsed.value);
  else assert.deepEqual(ktParsed.errors, piParsed.errors);
  assert.equal(kt.check(value), pi.check(value));
}

function compareCheck(schema, value, options) {
  const pi = piCompile(schema, options);
  const kt = kotlinCompile(schema, options);
  assert.equal(kt.check(value), pi.check(value));
  assert.deepEqual(kt.errors(value), pi.errors(value));
}

test("shared property aliases drop optional nulls like equivalent inline schemas", () => {
  const item = { type: "number" };
  const schema = { type: "object", properties: { a: item, b: item } };
  compareCoerce(schema, { a: null, b: null });
  compareCoerce(schema, { a: "1", b: "2" });
  assert.deepEqual(kotlinCompile(schema, { coerce: true }).coerce({ a: null, b: null }), {});
});

test("shared nested aliases drop nested optional nulls", () => {
  const item = { type: "object", properties: { x: { type: "number" }, y: { type: "string" } } };
  const schema = { type: "object", properties: { a: item, b: item } };
  compareCoerce(schema, { a: { x: null, y: "ok" }, b: { x: null, y: null } });
});

test("required and nullable shared aliases keep convertible or accepted nulls", () => {
  const item = { type: "number" };
  compareCoerce(
    { type: "object", properties: { a: item, b: item }, required: ["a", "b"] },
    { a: null, b: null },
  );
  const nullable = { type: ["number", "null"] };
  compareCoerce(
    { type: "object", properties: { a: nullable, b: nullable } },
    { a: null, b: null },
  );
});

test("user-declared $ref keeps optional nulls for later conversion", () => {
  const schema = {
    type: "object",
    properties: { a: { type: "number" }, b: { $ref: "#/properties/a" } },
  };
  compareCoerce(schema, { a: null, b: null });
  assert.deepEqual(kotlinCompile(schema, { coerce: true }).coerce({ a: null, b: null }), { b: 0 });
});

test("a shared user $ref object keeps user $ref optional-null behavior", () => {
  const item = { $ref: "#/$defs/n" };
  const schema = {
    type: "object",
    properties: { a: item, b: item },
    $defs: { n: { type: "number" } },
  };
  compareCoerce(schema, { a: null, b: null });
});

test("user annotations cannot turn explicit references into generated aliases", () => {
  const item = { $ref: "#/$defs/n", $comment: "shared schema reference", $alias: true };
  compareCoerce({
    type: "object", properties: { a: item, b: item }, $defs: { n: { type: "number" } },
  }, { a: null, b: null });
});

test("user-declared recursive $ref does not drop nested optional nulls", () => {
  const schema = {
    type: "object",
    properties: { n: { type: "number" }, child: { $ref: "#" } },
  };
  const value = { n: null, child: { n: null, child: null } };
  compareCoerce(schema, value);
  compareCheck(schema, { n: 1, child: { n: 2, child: { n: 3 } } });
});

test("cyclic shared schema objects drop optional nulls like Pi", () => {
  const node = { type: "object", properties: { n: { type: "number" }, child: null } };
  node.properties.child = node;
  compareCoerce(node, { n: null, child: { n: null, child: null } });
  compareCheck(node, { n: 1, child: { n: 2 } });
  compareCheck(node, { n: 1, child: { n: "x" } });
});

test("shared prefixItems and pattern aliases drop nested optional nulls", () => {
  const item = { type: "object", properties: { x: { type: "number" } } };
  compareCoerce({ type: "array", prefixItems: [item, item] }, [{ x: null }, { x: null }]);
  compareCoerce(
    { type: "object", patternProperties: { "^a": item, "^b": item } },
    { a1: { x: null }, b1: { x: null } },
  );
});

test("shared aliases still coerce declared union types", () => {
  const item = { type: ["number", "boolean"] };
  compareCoerce({ type: "object", properties: { a: item, b: item } }, { a: "1", b: "1" });
});

test("shared DAG aliases match Pi on valid and invalid inputs", () => {
  const leaf = { type: "string" };
  let node = leaf;
  for (let i = 0; i < 6; i += 1) node = { anyOf: [node, node] };
  compareCheck(node, "ok");
  compareCheck(node, 1);
  compareCoerce(node, "ok");
});

test("draft 7 shared aliases drop optional nulls and keep user $ref behavior", () => {
  const item = { type: "string" };
  compareCoerce(
    { type: "object", properties: { a: item, b: item } },
    { a: null, b: null },
    { coerce: true, draft: "7" },
  );
  compareCoerce(
    { type: "object", properties: { a: { type: "string" }, b: { $ref: "#/properties/a" } } },
    { a: null, b: null },
    { coerce: true, draft: "7" },
  );
});
