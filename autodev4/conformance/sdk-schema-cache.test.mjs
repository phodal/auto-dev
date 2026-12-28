import assert from "node:assert/strict";
import { setFlagsFromString } from "node:v8";
import { runInNewContext } from "node:vm";
import { test } from "node:test";
import { compile } from "../schema/js/validator.mjs";
import * as kotlin from "../schema/build/dist/js/developmentLibrary/autodev3-schema.mjs";

if (typeof kotlin.jsCompileSchema !== "function" || typeof kotlin.jsSharedRegexCount !== "function") {
  throw new Error("Compiled Kotlin schema cache is required");
}

const { jsSharedRegexCount } = kotlin;

setFlagsFromString("--expose-gc");
const gc = runInNewContext("gc");

async function collectGarbage() {
  for (let round = 0; round < 6; round++) {
    await new Promise((resolve) => setImmediate(resolve));
    gc();
  }
}

test("share a pattern regular expression and drop it with the last schema that uses it", async () => {
  await collectGarbage();
  const before = jsSharedRegexCount();
  let validators = Array.from({ length: 50 }, (_, i) =>
    compile({ type: "string", pattern: `^unique-${i}$` }),
  );
  const again = compile({ type: "string", pattern: "^unique-0$" });
  assert.equal(jsSharedRegexCount(), before + 50);
  assert.equal(again.check("unique-0"), true);
  const check = new WeakRef(validators[0].check);
  validators = undefined;
  await collectGarbage();
  assert.equal(check.deref(), undefined);
  assert.equal(jsSharedRegexCount(), before + 1);
  assert.equal(again.check("unique-0"), true);
  assert.equal(again.check("unique-1"), false);
});

test("keep a shared pattern while another instance still uses it", async () => {
  await collectGarbage();
  const before = jsSharedRegexCount();
  let first = compile({ type: "string", pattern: "^shared-keep$" });
  const second = compile({ type: "string", pattern: "^shared-keep$" });
  assert.equal(jsSharedRegexCount(), before + 1);
  first = undefined;
  await collectGarbage();
  assert.equal(jsSharedRegexCount(), before + 1);
  assert.equal(second.check("shared-keep"), true);
});

test("drop one instance without releasing another instance pattern", async () => {
  await collectGarbage();
  const before = jsSharedRegexCount();
  let left = compile({ type: "string", pattern: "^only-left$" });
  const right = compile({ type: "string", pattern: "^only-right$" });
  assert.equal(jsSharedRegexCount(), before + 2);
  left = undefined;
  await collectGarbage();
  assert.equal(jsSharedRegexCount(), before + 1);
  assert.equal(right.check("only-right"), true);
  assert.equal(right.check("only-left"), false);
});

test("share patternProperties keys and keep unicode fallback matching", async () => {
  await collectGarbage();
  const before = jsSharedRegexCount();
  const first = compile({
    type: "object",
    patternProperties: { "^n_": { type: "number" } },
  });
  const second = compile({
    type: "object",
    patternProperties: { "^n_": { type: "integer" } },
  });
  assert.equal(jsSharedRegexCount(), before + 1);
  assert.equal(first.check({ n_1: 1.5 }), true);
  assert.equal(second.check({ n_1: 1.5 }), false);
  const legacy = compile({ type: "string", pattern: "\\-" });
  assert.equal(legacy.check("-"), true);
  assert.equal(jsSharedRegexCount(), before + 2);
});
