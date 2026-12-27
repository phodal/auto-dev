import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import {
  JsExtensionLoader, jsCreateExtensionRuntime, jsLoadExtensionFromFactory,
} from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import {
  createExtensionResourceLoader, createExtensionRuntime, loadExtensionFromFactory,
} from "../coding-agent/js/extensions.mjs";

if (typeof JsExtensionLoader !== "function" || typeof jsLoadExtensionFromFactory !== "function") {
  throw new Error("Compiled Kotlin extension loader is required");
}

async function requireExecApi() {
  let api;
  const loader = new JsExtensionLoader({ factories: [pi => { api = pi; }] });
  await loader.reload();
  await loader.dispose();
  if (typeof api?.exec !== "function") {
    throw new Error("Compiled Kotlin factory pi.exec is required");
  }
}

const workspace = fileURLToPath(new URL("../../build/", import.meta.url));

async function fixture(t) {
  await mkdir(workspace, { recursive: true });
  const cwd = await mkdtemp(join(workspace, "sdk-extension-exec-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  return cwd;
}

function fakeExec(calls) {
  return async (command, args, cwd, options) => {
    calls.push({ command, args, cwd, options });
    if (options?.signal?.aborted) {
      return { stdout: "", stderr: "", code: 143, killed: true, truncated: false };
    }
    if (command === "hold") {
      await new Promise(resolve => {
        const timer = setTimeout(resolve, options?.timeout ?? 5_000);
        options?.signal?.addEventListener("abort", () => {
          clearTimeout(timer);
          resolve();
        }, { once: true });
      });
      if (options?.signal?.aborted) {
        return { stdout: "", stderr: "", code: 143, killed: true, truncated: false };
      }
    }
    return { stdout: command, stderr: "", code: 0, killed: false, truncated: false };
  };
}

async function load(options) {
  const loader = new JsExtensionLoader(options);
  await loader.reload();
  return loader;
}

test("factory pi.exec refuses to run until the host injects execCommand", { timeout: 5000 }, async t => {
  await requireExecApi();
  const cwd = await fixture(t);
  let api;
  const loader = await load({
    cwd,
    factories: [pi => { api = pi; }],
  });
  t.after(() => loader.dispose());
  assert.equal(typeof api.exec, "function");
  await assert.rejects(() => api.exec("echo", ["no-host"]), /not authorized/);
});

test("injected execCommand receives Pi cwd timeout signal and maxBuffer mapping", { timeout: 5000 }, async t => {
  await requireExecApi();
  const cwd = await fixture(t);
  const calls = [];
  const controller = new AbortController();
  let api;
  const loader = await createExtensionResourceLoader({
    cwd,
    execCommand: fakeExec(calls),
    factories: [pi => { api = pi; }],
  });
  t.after(() => loader.dispose());
  const result = await api.exec("tool", ["a"], {
    timeout: 25, maxBuffer: 8, signal: controller.signal,
  });
  assert.deepEqual(result, { stdout: "tool", stderr: "", code: 0, killed: false, truncated: false });
  assert.equal(calls.length, 1);
  assert.equal(calls[0].command, "tool");
  assert.deepEqual(calls[0].args, ["a"]);
  assert.equal(calls[0].cwd, cwd);
  assert.equal(calls[0].options.timeout, 25);
  assert.equal(calls[0].options.maxBuffer, 8);
  assert.equal(calls[0].options.cwd, cwd);
  assert.equal(typeof calls[0].options.signal?.addEventListener, "function");
  const other = join(cwd, "other");
  await api.exec("tool", [], { cwd: other });
  assert.equal(calls[1].cwd, other);
  assert.equal(calls[1].options.cwd, other);
});

test("runtime capability authorizes loadExtensionFromFactory and expires after invalidate", { timeout: 5000 }, async () => {
  await requireExecApi();
  const calls = [];
  const runtime = createExtensionRuntime();
  runtime.execCommand = fakeExec(calls);
  runtime.cwd = "/runtime-cwd";
  let api;
  await loadExtensionFromFactory(pi => { api = pi; }, { runtime, extensionPath: "<exec>" });
  const result = await api.exec("cap", ["x"]);
  assert.equal(result.stdout, "cap");
  assert.equal(calls[0].cwd, "/runtime-cwd");
  runtime.invalidate();
  await assert.rejects(() => api.exec("cap", ["x"]), /stale|disposed|no longer active/);
  assert.equal(calls.length, 1);
});

test("a per-factory command capability is never copied to a shared runtime", async () => {
  const runtime = createExtensionRuntime();
  const calls = [];
  let first, second;
  await loadExtensionFromFactory(pi => { first = pi; }, { runtime, execCommand: fakeExec(calls) });
  await loadExtensionFromFactory(pi => { second = pi; }, { runtime });
  await first.exec("one", []);
  await assert.rejects(second.exec("two", []), /not authorized/);
  assert.equal(runtime.execCommand, undefined);
  assert.deepEqual(calls.map(call => call.command), ["one"]);
  runtime.invalidate();
});

test("pending factory may exec, failed factory loses exec, dispose aborts in-flight signal", { timeout: 5000 }, async t => {
  await requireExecApi();
  const cwd = await fixture(t);
  const calls = [];
  const entered = Promise.withResolvers();
  const hold = Promise.withResolvers();
  let pendingApi;
  let failedApi;
  const loader = new JsExtensionLoader({
    cwd,
    execCommand: fakeExec(calls),
    factories: [
      async pi => {
        pendingApi = pi;
        const running = pi.exec("hold", [], { timeout: 5_000 });
        entered.resolve({ running });
        await hold.promise;
      },
    ],
  });
  const pending = loader.reload();
  const { running } = await entered.promise;
  assert.equal(calls.length, 1);
  assert.equal(calls[0].options.signal.aborted, false);
  const closing = loader.dispose();
  assert.equal(calls[0].options.signal.aborted, true);
  hold.resolve();
  await pending;
  await closing;
  const held = await running;
  assert.equal(held.killed, true);

  const failed = await load({
    cwd,
    execCommand: fakeExec(calls),
    factories: [pi => {
      failedApi = pi;
      throw new Error("factory failed");
    }],
  });
  t.after(() => failed.dispose());
  await assert.rejects(() => failedApi.exec("late", []), /no longer active|stale|disposed/);
});

test("borrowed runtime keeps host capability and reload expires the previous factory api", { timeout: 5000 }, async t => {
  await requireExecApi();
  const cwd = await fixture(t);
  const calls = [];
  const runtime = jsCreateExtensionRuntime();
  runtime.execCommand = fakeExec(calls);
  let first;
  const loader = await load({
    cwd,
    runtime,
    factories: [pi => { first ??= pi; }],
  });
  t.after(() => loader.dispose());
  assert.equal((await first.exec("one", [])).stdout, "one");
  await loader.reload();
  await assert.rejects(() => first.exec("one", []), /disposed|stale|no longer active/);
  const next = [];
  const second = await loadExtensionFromFactory(pi => { next.push(pi); }, {
    runtime, cwd, execCommand: fakeExec(calls), extensionPath: "<reload>",
  });
  assert.equal(second.path, "<reload>");
  assert.equal((await next[0].exec("two", [])).stdout, "two");
  runtime.invalidate();
});

test("a pending resource reload revokes the previous command scope before discovery", async t => {
  const gate = Promise.withResolvers();
  const calls = [];
  let previous, round = 0;
  const loader = await load({
    factories: [pi => { previous ??= pi; }],
    resourceLoader: { async reload() { if (round++ > 0) await gate.promise; } },
    execCommand: fakeExec(calls),
  });
  t.after(() => loader.dispose());
  const running = previous.exec("hold", [], { timeout: 1500 });
  const reload = loader.reload();
  try {
    assert.equal(calls[0].options.signal.aborted, true);
    await assert.rejects(previous.exec("late", []), /disposed|stale|no longer active/);
    assert.equal((await running).killed, true);
  } finally {
    gate.resolve();
    await reload;
  }
});

test("pi.exec preserves the original synchronous and asynchronous host errors", async t => {
  for (const asyncFailure of [true, false]) {
    let api;
    const failure = Object.assign(new Error("denied by host"), { code: "EACCES" });
    const loader = await load({
      factories: [pi => { api = pi; }],
      execCommand() {
        if (asyncFailure) return Promise.reject(failure);
        throw failure;
      },
    });
    t.after(() => loader.dispose());
    await assert.rejects(api.exec("denied", []), error => error === failure);
  }
});
