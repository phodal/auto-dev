import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import {
  JsExtensionLoader, jsCreateExtensionRuntime, jsLoadExtensionFromFactory,
} from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

if (typeof JsExtensionLoader !== "function" || typeof jsLoadExtensionFromFactory !== "function") {
  throw new Error("Compiled Kotlin extension loader is required");
}

const workspace = fileURLToPath(new URL("../../build/", import.meta.url));

async function fixture(t) {
  await mkdir(workspace, { recursive: true });
  const cwd = await mkdtemp(join(workspace, "sdk-extension-flags-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  return cwd;
}

async function load(options) {
  const loader = new JsExtensionLoader(options);
  await loader.reload();
  return loader;
}

test("flag defaults, ownership and first registration match Pi shared flagValues", async t => {
  const cwd = await fixture(t);
  let first;
  let second;
  let during;
  let duringSecond;
  const loader = await load({
    cwd,
    factories: [
      pi => {
        first = pi;
        pi.registerFlag("off", { type: "boolean", default: false });
        pi.registerFlag("empty", { type: "string", default: "" });
        pi.registerFlag("shared", { type: "boolean", default: true, description: "first" });
        during = [pi.getFlag("off"), pi.getFlag("empty")];
      },
      pi => {
        second = pi;
        pi.registerFlag("shared", { type: "boolean", default: false, description: "second" });
        duringSecond = pi.getFlag("shared");
        pi.registerFlag("own", { type: "string", default: "x" });
        pi.registerFlag("own", { type: "string", default: "y" });
      },
    ],
  });
  t.after(() => loader.dispose());
  const result = loader.getExtensions();
  assert.deepEqual(result.errors, []);
  assert.deepEqual(during, [false, ""]);
  assert.equal(duringSecond, true);
  assert.equal(first.getFlag("shared"), true);
  assert.equal(first.getFlag("own"), undefined);
  assert.equal(second.getFlag("own"), "x");
  assert.equal(second.getFlag("missing"), undefined);
  assert.equal(result.extensions[0].flags.get("shared").description, "first");
  assert.deepEqual([...result.runtime.flagValues.entries()], [
    ["off", false], ["empty", ""], ["shared", true], ["own", "x"],
  ]);
});

test("pending defaults stay isolated until commit and disappear after a failed factory", async t => {
  const cwd = await fixture(t);
  const runtime = jsCreateExtensionRuntime();
  runtime.flagValues.set("cli", "from-cli");
  let duringCli;
  await jsLoadExtensionFromFactory(pi => {
    pi.registerFlag("cli", { type: "string", default: "from-default" });
    duringCli = pi.getFlag("cli");
  }, runtime, "<cli>", undefined);
  assert.equal(duringCli, "from-cli");
  assert.equal(runtime.flagValues.get("cli"), "from-cli");

  let captured;
  let duringLost;
  const loader = await load({
    cwd,
    factories: [
      pi => pi.registerFlag("kept", { type: "boolean", default: true }),
      pi => {
        captured = pi;
        pi.registerFlag("lost", { type: "string", default: "x" });
        duringLost = pi.getFlag("lost");
        pi.setFlag("lost", "y");
        throw new Error("factory failed");
      },
    ],
  });
  t.after(() => loader.dispose());
  const result = loader.getExtensions();
  assert.equal(duringLost, "x");
  assert.equal(result.runtime.flagValues.has("lost"), false);
  assert.equal(result.runtime.flagValues.get("kept"), true);
  assert.throws(() => captured.getFlag("lost"), /no longer active/);
  assert.throws(() => captured.setFlag("lost", "z"), /no longer active/);
});

test("commit clears pending flags and setFlag writes stay off a failed shared runtime", async () => {
  const runtime = jsCreateExtensionRuntime();
  let api;
  await jsLoadExtensionFromFactory(pi => {
    api = pi;
    pi.registerFlag("ready", { type: "boolean", default: false });
  }, runtime, "<ready>", undefined);
  runtime.flagValues.delete("ready");
  assert.equal(api.getFlag("ready"), undefined);

  await jsLoadExtensionFromFactory(pi => {
    pi.registerFlag("kept", { type: "boolean", default: false });
  }, runtime, "<kept>", undefined);
  await assert.rejects(jsLoadExtensionFromFactory(pi => {
    pi.registerFlag("kept", { type: "boolean", default: true });
    pi.setFlag("kept", true);
    throw new Error("factory failed");
  }, runtime, "<fail>", undefined), /factory failed/);
  assert.equal(runtime.flagValues.get("kept"), false);
});

test("setFlag during load commits over an earlier shared value and stays pending until then", async t => {
  const cwd = await fixture(t);
  let first;
  let second;
  let duringOwn;
  let duringLater;
  const loader = await load({
    cwd,
    factories: [
      pi => {
        first = pi;
        pi.registerFlag("mode", { type: "string", default: "first" });
        pi.setFlag("mode", "own");
        duringOwn = pi.getFlag("mode");
      },
      pi => {
        second = pi;
        pi.registerFlag("mode", { type: "string", default: "second" });
        pi.setFlag("mode", "later");
        duringLater = pi.getFlag("mode");
      },
    ],
  });
  t.after(() => loader.dispose());
  const result = loader.getExtensions();
  assert.equal(duringOwn, "own");
  assert.equal(duringLater, "later");
  assert.equal(first.getFlag("mode"), "later");
  assert.equal(second.getFlag("mode"), "later");
  assert.equal(result.runtime.flagValues.get("mode"), "later");
  first.setFlag("ready", true);
  assert.equal(result.runtime.flagValues.has("ready"), false);
  second.setFlag("mode", "after");
  assert.equal(first.getFlag("mode"), "after");
  assert.throws(() => first.setFlag("mode", true), /expected string/);
});

test("reload installs a new flag runtime and dispose or invalidate rejects flag access", async t => {
  const cwd = await fixture(t);
  let first;
  let pass = 0;
  const loader = await load({
    cwd,
    factories: [pi => {
      first ??= pi;
      pass += 1;
      pi.registerFlag("n", { type: "string", default: "v" + pass });
      if (pass === 1) pi.setFlag("n", "changed");
    }],
  });
  assert.equal(loader.getExtensions().runtime.flagValues.get("n"), "changed");
  const previous = loader.getExtensions().runtime;
  await loader.reload();
  assert.equal(previous.flagValues.get("n"), "changed");
  assert.equal(loader.getExtensions().runtime.flagValues.get("n"), "v2");
  assert.notEqual(loader.getExtensions().runtime, previous);
  assert.throws(() => first.getFlag("n"), /stale/);
  assert.throws(() => first.setFlag("n", "late"), /stale/);

  let live;
  const runtime = jsCreateExtensionRuntime();
  await jsLoadExtensionFromFactory(pi => {
    live = pi;
    pi.registerFlag("live", { type: "boolean", default: true });
    pi.registerFlag("late", { type: "boolean" });
  }, runtime, "<live>", undefined);
  live.registerFlag("after", { type: "boolean", default: false });
  assert.equal(live.getFlag("after"), false);
  live.setFlag("late", true);
  assert.equal(runtime.flagValues.get("late"), true);
  runtime.invalidate();
  assert.throws(() => live.getFlag("live"), /stale/);
  await loader.dispose();
  assert.equal(loader.getExtensions().extensions.length, 0);
  await assert.rejects(loader.reload(), /disposed/);
});

test("invalid defaults fail closed and concurrent factories keep the first committed value", async () => {
  const runtime = jsCreateExtensionRuntime();
  await assert.rejects(
    jsLoadExtensionFromFactory(pi => pi.registerFlag("nil", { type: "boolean", default: null }), runtime, "<nil>", undefined),
    /Invalid default for flag "nil": expected boolean, got object/,
  );
  assert.equal(runtime.flagValues.has("nil"), false);
  await assert.rejects(
    jsLoadExtensionFromFactory(pi => pi.registerFlag("safe", { type: "boolean", default: "false" }), runtime, "<safe>", undefined),
    /Invalid default for flag "safe": expected boolean, got string/,
  );

  let release;
  const wait = new Promise(resolve => { release = resolve; });
  let firstDuring;
  let secondDuring;
  const first = jsLoadExtensionFromFactory(async pi => {
    pi.registerFlag("race", { type: "string", default: "one" });
    firstDuring = pi.getFlag("race");
    await wait;
  }, runtime, "<one>", undefined);
  const second = jsLoadExtensionFromFactory(async pi => {
    pi.registerFlag("race", { type: "string", default: "two" });
    secondDuring = pi.getFlag("race");
    await wait;
  }, runtime, "<two>", undefined);
  await Promise.resolve();
  release();
  await Promise.all([first, second]);
  assert.equal(firstDuring, "one");
  assert.equal(secondDuring, "two");
  assert.equal(runtime.flagValues.get("race"), "one");
});
