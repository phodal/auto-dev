import assert from "node:assert/strict";
import { test } from "node:test";
import {
  arr, bigint, bool, bytes, int, lit, map, nul, nullable, num, obj, oneOf, opt, Optional,
  recursive, str, tuple, union, unknown, unsafe,
} from "../schema/js/builders.mjs";

const json = (value) => JSON.parse(JSON.stringify(value));

test("builders emit plain JSON Schema for objects, leaves and markers", () => {
  const schema = obj({
    path: str({ description: "File path", minLength: 1 }),
    offset: opt(int({ minimum: 1 })),
    mode: oneOf(["read", "write"]),
  });
  assert.deepEqual(json(schema), {
    type: "object",
    properties: {
      path: { type: "string", description: "File path", minLength: 1 },
      offset: { type: "integer", minimum: 1 },
      mode: { enum: ["read", "write"] },
    },
    required: ["path", "mode"],
    additionalProperties: false,
  });
  assert.equal(opt(str()) instanceof Optional, true);
  assert.deepEqual(opt(str()).schema, { type: "string" });

  assert.deepEqual(
    [str(), num(), int(), bool(), nul(), unknown(), lit(3), bytes({ maxLength: 8 })],
    [
      { type: "string" },
      { type: "number" },
      { type: "integer" },
      { type: "boolean" },
      { type: "null" },
      {},
      { const: 3 },
      { type: "bytes", maxLength: 8 },
    ],
  );
  assert.deepEqual(arr(str(), { maxItems: 2 }), { type: "array", items: { type: "string" }, maxItems: 2 });
  assert.deepEqual(map(num()), { type: "object", additionalProperties: { type: "number" } });
  assert.deepEqual(tuple([str(), num()]), {
    type: "array",
    prefixItems: [{ type: "string" }, { type: "number" }],
    items: false,
    minItems: 2,
  });
  assert.deepEqual(nullable(str()), { anyOf: [{ type: "string" }, { type: "null" }] });
  assert.deepEqual(obj({ a: str() }, { open: true }), {
    type: "object",
    properties: { a: { type: "string" } },
    required: ["a"],
  });
  assert.deepEqual(union([str(), num()]), { anyOf: [{ type: "string" }, { type: "number" }] });
});

test("bigint bounds, unsafe identity and recursive ids stay on the produced objects", () => {
  const metric = nullable(bigint({ minimum: 0n }));
  assert.deepEqual(metric, { anyOf: [{ type: "bigint", minimum: 0n }, { type: "null" }] });

  const usage = unsafe();
  const level = unsafe({ type: "string", enum: ["low", "high"] });
  assert.deepEqual(usage, {});
  assert.deepEqual(level, { type: "string", enum: ["low", "high"] });
  assert.equal(unsafe(level), level);

  const tree = recursive("Tree", (self) => obj({ name: str(), children: arr(self) }));
  assert.deepEqual(tree, {
    type: "object",
    properties: { name: { type: "string" }, children: { type: "array", items: { $ref: "Tree" } } },
    required: ["name", "children"],
    additionalProperties: false,
    $id: "Tree",
  });

  const list = recursive("List", (self) => obj({ value: num(), next: nullable(self) }));
  const both = obj({ tree, list: opt(list) });
  assert.equal(both.properties.tree.$id, "Tree");
  assert.equal(both.properties.list.$id, "List");
  assert.deepEqual(both.required, ["tree"]);
});
