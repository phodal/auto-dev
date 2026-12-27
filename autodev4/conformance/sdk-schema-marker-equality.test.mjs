import assert from "node:assert/strict";
import { test } from "node:test";
import { compile as piCompile } from "../../build/pi-reference/packages/schema/src/index.ts";
import { compile as kotlinCompile } from "../schema/js/validator.mjs";

function compareValue(schema, value) {
  const pi = piCompile(schema);
  const kt = kotlinCompile(schema);
  assert.equal(kt.check(value), pi.check(value));
  assert.deepEqual(kt.errors(value), pi.errors(value));
}

const forged = { ["\u0000t"]: "bytes", ["\u0000d"]: [1] };
const forgedSame = { ["\u0000t"]: "bytes", ["\u0000d"]: [1] };
const forgedOther = { ["\u0000t"]: "bytes", ["\u0000d"]: [2] };
const bytes = new Uint8Array([1]);
const bytesSame = new Uint8Array([1]);
const bytesOther = new Uint8Array([2]);
const nul = "\u0000x";

test("uniqueItems keeps bytes distinct from ordinary objects with the same NUL keys", () => {
  const schema = { type: "array", uniqueItems: true };
  compareValue(schema, [bytes, forged]);
  compareValue(schema, [forged, bytes]);
  compareValue(schema, [bytes, bytesSame]);
  compareValue(schema, [forged, forgedSame]);
  compareValue(schema, [bytes, bytesOther]);
  compareValue(schema, [bytes, forgedOther]);
});

test("const and enum keep bytes distinct from ordinary objects with the same NUL keys", () => {
  compareValue({ const: forged }, forgedSame);
  compareValue({ const: forged }, bytes);
  compareValue({ enum: [forged, "ok"] }, forgedSame);
  compareValue({ enum: [forged, "ok"] }, bytes);
  compareValue({ enum: [forged, "ok"] }, "ok");
});

test("nested uniqueItems, const and enum stay marker-aware", () => {
  compareValue({ type: "array", uniqueItems: true }, [{ data: bytes }, { data: forged }]);
  compareValue({ type: "array", uniqueItems: true }, [{ data: bytes }, { data: bytesSame }]);
  compareValue({ type: "array", uniqueItems: true }, [[bytes], [forged]]);
  compareValue({ type: "array", uniqueItems: true }, [[bytes], [bytesSame]]);
  compareValue({ const: { data: forged } }, { data: forgedSame });
  compareValue({ const: { data: forged } }, { data: bytes });
  compareValue({ const: [forged] }, [forgedSame]);
  compareValue({ const: [forged] }, [bytes]);
  compareValue({ enum: [{ data: forged }] }, { data: forgedSame });
  compareValue({ enum: [{ data: forged }] }, { data: bytes });
});

test("Pi compares the enumerable index keys of Uint8Array values", () => {
  for (const [octets, indexed] of [[bytes, { 0: 1 }], [new Uint8Array(), {}]]) {
    compareValue({ const: octets }, octets);
    compareValue({ const: indexed }, octets);
    compareValue({ enum: [octets] }, indexed);
    compareValue({ uniqueItems: true }, [octets, indexed]);
    compareValue({ uniqueItems: true }, [indexed, octets]);
    compareValue({ uniqueItems: true }, [octets, [...octets]]);
    compareValue({ const: { payload: octets } }, { payload: octets });
  }
});

test("ordinary NUL keys stay comparable and usable", () => {
  compareValue({ type: "array", uniqueItems: true }, [{ [nul]: 1 }, { [nul]: 1 }]);
  compareValue({ type: "array", uniqueItems: true }, [{ [nul]: 1 }, { [nul]: 2 }]);
  compareValue({ const: { [nul]: 1 } }, { [nul]: 1 });
  compareValue({ enum: [{ [nul]: 1 }] }, { [nul]: 1 });
  compareValue(
    {
      type: "object",
      properties: { [nul]: { type: "string" } },
      required: [nul],
      additionalProperties: false,
    },
    { [nul]: "ok" },
  );
  compareValue({ const: { ["\u0000t"]: "bytes" } }, { ["\u0000t"]: "bytes" });
  compareValue({ const: { ["\u0000t"]: "bytes" } }, bytes);
});
