import assert from "node:assert/strict";
import { test } from "node:test";
import {
  JsExtensionLoader, jsCreateExtensionRuntime, jsLoadExtensionFromFactory,
} from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { createExtensionResourceLoader } from "../coding-agent/js/extensions.mjs";

if (typeof JsExtensionLoader !== "function" || typeof jsLoadExtensionFromFactory !== "function") {
  throw new Error("Compiled Kotlin extension loader is required");
}

const stale = /stale|disposed|no longer active/;

function fakeExec(calls) {
  return async (command, args, cwd) => {
    calls.push({ command, args, cwd });
    return { stdout: command, stderr: "", code: 0, killed: false, truncated: false };
  };
}

async function load(options) {
  const loader = new JsExtensionLoader(options);
  await loader.reload();
  return loader;
}

test("a failed nested reload retires the aborted generation and owned runtime", { timeout: 5000 }, async t => {
  const calls = [];
  let api;
  let fail = false;
  const loader = await load({
    execCommand: fakeExec(calls),
    factories: [pi => { api = pi; }],
    resourceLoader: { async reload() { if (fail) throw new Error("nested reload failed"); } },
  });
  t.after(() => loader.dispose());
  assert.equal((await api.exec("ok", [])).stdout, "ok");
  const runtime = loader.getExtensions().runtime;
  fail = true;
  await assert.rejects(() => loader.reload(), /nested reload failed/);
  const snapshot = loader.getExtensions();
  assert.equal(snapshot.extensions.length, 0);
  assert.equal(snapshot.errors.length, 0);
  assert.throws(() => runtime.assertActive(), stale);
  await assert.rejects(() => api.exec("late", []), stale);
  await assert.rejects(
    () => jsLoadExtensionFromFactory(pi => pi.exec("revived", []), runtime, "<revive>", undefined, {
      execCommand: fakeExec(calls),
    }),
    stale,
  );
  fail = false;
  await loader.reload();
  assert.equal(loader.getExtensions().extensions.length, 1);
  loader.getExtensions().runtime.assertActive();
  assert.equal((await api.exec("again", [])).stdout, "again");
});

test("a failed discoverPaths reload does not leave a listed but dead generation", { timeout: 5000 }, async t => {
  const calls = [];
  let api;
  let fail = false;
  const loader = await load({
    execCommand: fakeExec(calls),
    factories: [pi => { api = pi; }],
    discoverPaths: async () => {
      if (fail) throw new Error("discover failed");
      return [];
    },
  });
  t.after(() => loader.dispose());
  fail = true;
  await assert.rejects(() => loader.reload(), /discover failed/);
  assert.equal(loader.getExtensions().extensions.length, 0);
  await assert.rejects(() => api.exec("late", []), stale);
  fail = false;
  await loader.reload();
  assert.equal(loader.getExtensions().extensions.length, 1);
  assert.equal((await api.exec("again", [])).stdout, "again");
});

test("a borrowed runtime stays usable after this loader fails to reload", { timeout: 5000 }, async t => {
  const calls = [];
  const runtime = jsCreateExtensionRuntime();
  runtime.execCommand = fakeExec(calls);
  let owned;
  let fail = false;
  const loader = await load({
    runtime,
    factories: [pi => { owned = pi; }],
    resourceLoader: { async reload() { if (fail) throw new Error("borrowed reload failed"); } },
  });
  t.after(() => loader.dispose());
  let shared;
  await jsLoadExtensionFromFactory(pi => { shared = pi; }, runtime, "<shared>", undefined);
  fail = true;
  await assert.rejects(() => loader.reload(), /borrowed reload failed/);
  runtime.assertActive();
  assert.equal(loader.getExtensions().extensions.length, 0);
  await assert.rejects(() => owned.exec("late", []), stale);
  assert.equal((await shared.exec("keep", [])).stdout, "keep");
  fail = false;
  await loader.reload();
  assert.equal(loader.getExtensions().extensions.length, 1);
  assert.equal((await owned.exec("again", [])).stdout, "again");
  runtime.invalidate();
});

test("command rights freeze at generation start and revoke immediately", { timeout: 5000 }, async t => {
  const first = [];
  const second = [];
  let api;
  const options = { factories: [pi => { api = pi; }] };
  const loader = await load(options);
  t.after(() => loader.dispose());
  await assert.rejects(() => api.exec("no", []), /not authorized/);
  options.execCommand = fakeExec(first);
  await assert.rejects(() => api.exec("late", []), /not authorized/);
  assert.equal(first.length, 0);
  await loader.reload();
  assert.equal((await api.exec("granted", [])).stdout, "granted");
  options.execCommand = fakeExec(second);
  assert.equal((await api.exec("still-first", [])).stdout, "still-first");
  assert.deepEqual(first.map(call => call.command), ["granted", "still-first"]);
  assert.equal(second.length, 0);
  delete options.execCommand;
  await assert.rejects(() => api.exec("gone", []), /not authorized/);
  options.execCommand = fakeExec(second);
  await assert.rejects(() => api.exec("regrant", []), /not authorized/);
  await loader.reload();
  assert.equal((await api.exec("after-reload", [])).stdout, "after-reload");
  assert.equal(second.at(-1).command, "after-reload");
});

test("removing a loader grant cannot fall back to a different borrowed runtime command", async t => {
  const runtime = jsCreateExtensionRuntime();
  const local = [], shared = [];
  runtime.execCommand = fakeExec(shared);
  let api;
  const options = { runtime, factories: [pi => { api = pi; }], execCommand: fakeExec(local) };
  const loader = await load(options);
  t.after(() => loader.dispose());
  await api.exec("local", []);
  delete options.execCommand;
  await assert.rejects(() => api.exec("escalate", []), /not authorized/);
  assert.deepEqual(local.map(call => call.command), ["local"]);
  assert.deepEqual(shared, []);
  await loader.reload();
  await api.exec("shared", []);
  assert.deepEqual(shared.map(call => call.command), ["shared"]);
});

test("borrowed runtime capability cannot be added after load and revoke stays closed", { timeout: 5000 }, async t => {
  const calls = [];
  const runtime = jsCreateExtensionRuntime();
  let api;
  const loader = await load({ runtime, factories: [pi => { api = pi; }] });
  t.after(() => loader.dispose());
  await assert.rejects(() => api.exec("no", []), /not authorized/);
  runtime.execCommand = fakeExec(calls);
  await assert.rejects(() => api.exec("late", []), /not authorized/);
  assert.equal(calls.length, 0);
  await loader.reload();
  assert.equal((await api.exec("cap", [])).stdout, "cap");
  delete runtime.execCommand;
  await assert.rejects(() => api.exec("gone", []), /not authorized/);
  runtime.execCommand = fakeExec(calls);
  await assert.rejects(() => api.exec("regrant", []), /not authorized/);
  runtime.invalidate();
});

test("per-factory load freezes capability and copied SDK options cannot widen a live grant", { timeout: 5000 }, async t => {
  const calls = [];
  const runtime = jsCreateExtensionRuntime();
  const options = { runtime, extensionPath: "<factory>" };
  let api;
  await jsLoadExtensionFromFactory(pi => { api = pi; }, runtime, "<factory>", undefined, options);
  t.after(() => runtime.invalidate());
  await assert.rejects(() => api.exec("no", []), /not authorized/);
  options.execCommand = fakeExec(calls);
  runtime.execCommand = fakeExec(calls);
  await assert.rejects(() => api.exec("late", []), /not authorized/);
  assert.equal(calls.length, 0);

  const host = { factories: [pi => { api = pi; }] };
  const sdk = await createExtensionResourceLoader(host);
  t.after(() => sdk.dispose());
  host.execCommand = fakeExec(calls);
  await assert.rejects(() => api.exec("copied", []), /not authorized/);
});

function holdUntilAbort(calls, onAbort) {
  return async (command, args, cwd, options) => {
    calls.push(command);
    if (!String(command).startsWith("hold")) {
      return { stdout: command, stderr: "", code: 0, killed: false, truncated: false };
    }
    await new Promise(resolve => {
      const finish = () => {
        onAbort(command);
        resolve();
      };
      if (options?.signal?.aborted) finish();
      else options.signal.addEventListener("abort", finish, { once: true });
    });
    return { stdout: "", stderr: "", code: 143, killed: true, truncated: false };
  };
}

test("invalidate abort listeners cannot reenter a captured factory exec", { timeout: 5000 }, async () => {
  const calls = [];
  const runtime = jsCreateExtensionRuntime();
  let api;
  let nested;
  runtime.execCommand = holdUntilAbort(calls, () => { nested = api.exec("reenter", []); });
  await jsLoadExtensionFromFactory(pi => { api = pi; }, runtime, "<reenter>", undefined);
  const running = api.exec("hold", []);
  runtime.invalidate();
  runtime.invalidate();
  assert.equal((await running).killed, true);
  await assert.rejects(() => nested, stale);
  await assert.rejects(() => api.exec("late", []), stale);
  assert.deepEqual(calls, ["hold"]);
});

test("owned reload cannot reenter captured exec while retiring the previous generation", { timeout: 5000 }, async t => {
  const calls = [];
  let loaderApi;
  let factoryApi;
  let nestedLoader;
  let nestedFactory;
  const execCommand = holdUntilAbort(calls, command => {
    if (command === "hold-loader") nestedLoader = loaderApi.exec("reenter-loader", []);
    if (command === "hold-factory") nestedFactory = factoryApi.exec("reenter-factory", []);
  });
  const loader = await load({ execCommand, factories: [pi => { loaderApi = pi; }] });
  t.after(() => loader.dispose());
  const runtime = loader.getExtensions().runtime;
  await jsLoadExtensionFromFactory(pi => { factoryApi = pi; }, runtime, "<owned>", undefined, { execCommand });
  const loaderHold = loaderApi.exec("hold-loader", []);
  const factoryHold = factoryApi.exec("hold-factory", []);
  await loader.reload();
  assert.equal((await loaderHold).killed, true);
  assert.equal((await factoryHold).killed, true);
  await assert.rejects(() => nestedLoader, stale);
  await assert.rejects(() => nestedFactory, stale);
  assert.equal(calls.includes("reenter-loader"), false);
  assert.equal(calls.includes("reenter-factory"), false);
  runtime.invalidate();
});
