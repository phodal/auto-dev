import assert from "node:assert/strict";
import { test } from "node:test";
import { compile as piCompile } from "../../build/pi-reference/packages/schema/src/index.ts";
import { jsCompileSchema } from "../schema/build/dist/js/developmentLibrary/autodev3-schema.mjs";
import { compile as kotlinCompile } from "../schema/js/validator.mjs";

function compare(schema, value) {
  const pi = piCompile(schema);
  const kt = kotlinCompile(schema);
  assert.equal(kt.check(value), pi.check(value));
  assert.deepEqual(kt.errors(value), pi.errors(value));
}

test("const NaN, enum scan versus Set, uniqueItems NaN, nesting and references match Pi", () => {
  const nan = NaN;
  const eight = [nan, 1, 2, 3, 4, 5, 6, 7];
  const shared = { n: nan };
  const boxed = { n: 1 };
  compare({ const: nan }, nan);
  compare({ const: nan }, 1);
  compare({ const: { n: nan } }, { n: nan });
  compare({ const: [nan] }, [nan]);
  compare({ const: shared }, shared);
  compare({ enum: [shared] }, shared);
  compare({ const: { x: shared } }, { x: shared });
  compare({ enum: eight }, nan);
  compare({ enum: eight }, 3);
  compare({ enum: [...eight, 8] }, nan);
  compare({ enum: [nan, { a: 1 }] }, nan);
  compare({ enum: [{ n: nan }] }, { n: nan });
  compare({ uniqueItems: true }, [nan, nan]);
  compare({ uniqueItems: true }, [[nan], [nan]]);
  compare({ uniqueItems: true }, [{ n: nan }, { n: nan }]);
  compare({ uniqueItems: true }, [shared, shared]);
  compare({ uniqueItems: true }, [{ x: shared }, { x: shared }]);
  compare({ uniqueItems: true }, [{ x: { n: nan } }, { x: { n: nan } }]);
  compare({ uniqueItems: true }, [boxed, boxed]);
  compare({ uniqueItems: true }, [{ n: 1 }, { n: 1 }]);
});

test("Infinity, -0, non-finite diagnostics, error order and truncation match Pi", () => {
  const nan = NaN;
  const inf = Infinity;
  const ninf = -Infinity;
  const nz = -0;
  const many = [nan, ...Array.from({ length: 20 }, (_, i) => i)];
  compare({ const: 0 }, nz);
  compare({ const: nz }, 0);
  compare({ const: inf }, inf);
  compare({ const: inf }, 1);
  compare({ const: ninf }, 1);
  compare({ const: nz }, 1);
  compare({ uniqueItems: true }, [0, nz]);
  compare({ uniqueItems: true }, [inf, inf]);
  compare({ uniqueItems: true }, [{ n: inf }, { n: inf }]);
  compare({ type: "string" }, nan);
  compare({ type: "string" }, inf);
  compare({ type: "string" }, ninf);
  compare({ type: "number" }, nan);
  compare({ type: "integer" }, inf);
  compare({ minimum: 0 }, nan);
  compare({ minimum: 0 }, inf);
  compare({ minimum: 0 }, ninf);
  compare({ maximum: 0 }, inf);
  compare({ multipleOf: 2 }, nan);
  compare({ enum: [1], const: 2 }, 3);
  compare({ type: "number", enum: [1], const: 2 }, 3);
  compare({ enum: [nan, inf, nz] }, 1);
  compare({ const: { n: nan, i: inf, z: nz } }, {});
  compare({ enum: many }, 99);
});

test("coerce and convertOnly preserve schema literals for identical input objects", () => {
  const payload = new Uint8Array([1, 2, 3]);
  const schema = { const: payload };
  const pi = piCompile(schema, { coerce: true });
  const kt = kotlinCompile(schema, { coerce: true });
  const kernel = jsCompileSchema(schema, { coerce: true });

  assert.deepEqual(kernel.convertOnly(payload), payload);
  assert.deepEqual(kt.coerce(payload), pi.coerce(payload));
});
