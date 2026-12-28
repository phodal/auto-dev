import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import * as buffer from "node:buffer";
import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { constants as osConstants } from "node:os";
import { join } from "node:path";
import { StringDecoder } from "node:string_decoder";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import {
  JsDefaultResourceLoader, jsCreateAgentSessionServices,
} from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { createExecCommand, execCommand } from "../coding-agent/js/exec.mjs";
import { createAgentSessionServices } from "../coding-agent/js/runtime.mjs";
import { DefaultResourceLoader } from "../coding-agent/js/trusted-resources.mjs";
import { loadExtensions } from "../coding-agent/js/trusted-extensions.mjs";

if (typeof JsDefaultResourceLoader !== "function" || typeof jsCreateAgentSessionServices !== "function") {
  throw new Error("Compiled Kotlin resource loader and session services are required");
}
if (typeof execCommand !== "function") {
  throw new Error("Compiled Kotlin exec host is required");
}

const workspace = fileURLToPath(new URL("../../build/", import.meta.url));
const quiet = {
  projectTrusted: true, noSkills: true, noPromptTemplates: true, noThemes: true, noContextFiles: true,
};

async function fixture(t, prefix = "sdk-exec-trusted-host-") {
  await mkdir(workspace, { recursive: true });
  const root = await mkdtemp(join(workspace, prefix));
  t.after(() => rm(root, { recursive: true, force: true }));
  const cwd = join(root, "project");
  const agentDir = join(root, "agent");
  await mkdir(cwd, { recursive: true });
  await mkdir(agentDir, { recursive: true });
  await writeFile(join(cwd, "package.json"), JSON.stringify({ type: "module" }));
  return { root, cwd, agentDir };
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

function captureFactory(seen) {
  return pi => { seen.push(pi); };
}

async function writeCapture(dir, name, key) {
  await mkdir(dir, { recursive: true });
  const file = join(dir, name);
  await writeFile(file, `export default pi => { globalThis[${JSON.stringify(key)}] = pi; };\n`);
  return file;
}

function nodeHost() {
  return { spawn, buffer, StringDecoder, signals: osConstants.signals };
}

test("trusted resource loader refuses pi.exec until exec is explicitly authorized", { timeout: 8000 }, async t => {
  const { cwd, agentDir } = await fixture(t);
  const seen = [];
  const loader = new DefaultResourceLoader({
    cwd, agentDir, ...quiet, extensionFactories: [captureFactory(seen)],
  });
  t.after(() => loader.dispose());
  await loader.reload();
  assert.equal(typeof seen[0]?.exec, "function");
  await assert.rejects(() => seen[0].exec(process.execPath, ["denied"]), /not authorized/);
});

test("authorized inline factory runs explicit execCommand and stays isolated", { timeout: 8000 }, async t => {
  const { cwd, agentDir } = await fixture(t);
  const allowed = [];
  const denied = [];
  const calls = [];
  const open = new DefaultResourceLoader({
    cwd, agentDir, ...quiet, execCommand: fakeExec(calls),
    extensionFactories: [captureFactory(allowed)],
  });
  const closed = new DefaultResourceLoader({
    cwd, agentDir, ...quiet, extensionFactories: [captureFactory(denied)],
  });
  t.after(() => open.dispose());
  t.after(() => closed.dispose());
  await open.reload();
  await closed.reload();
  assert.equal((await allowed[0].exec("inline-ok", ["x"])).stdout, "inline-ok");
  assert.equal(calls.length, 1);
  await assert.rejects(() => denied[0].exec("inline-ok", ["x"]), /not authorized/);
  const previous = allowed[0];
  await open.reload();
  await assert.rejects(() => previous.exec("inline-ok", ["x"]), /stale|disposed|no longer active/);
  assert.equal((await allowed[1].exec("inline-reload", [])).stdout, "inline-reload");
});

test("unauthorized explicit ESM still refuses pi.exec", { timeout: 8000 }, async t => {
  const { cwd, agentDir } = await fixture(t, "sdk-exec-trusted-esm-denied-");
  const key = "__sdkExecTrustedHostEsmDenied";
  t.after(() => { delete globalThis[key]; });
  const file = await writeCapture(agentDir, "exec-denied.mjs", key);
  const loader = new DefaultResourceLoader({
    cwd, agentDir, ...quiet, additionalExtensionPaths: [file],
  });
  t.after(() => loader.dispose());
  await loader.reload();
  assert.equal(typeof globalThis[key]?.exec, "function");
  await assert.rejects(() => globalThis[key].exec(process.execPath, ["denied"]), /not authorized/);
});

test("authorized explicit ESM uses exec.mjs and reload or dispose expires the old api", { timeout: 15000 }, async t => {
  const { cwd, agentDir } = await fixture(t, "sdk-exec-trusted-esm-");
  const key = "__sdkExecTrustedHostEsm";
  t.after(() => { delete globalThis[key]; });
  const file = await writeCapture(agentDir, "exec-probe.mjs", key);
  const loader = new DefaultResourceLoader({
    cwd, agentDir, ...quiet, additionalExtensionPaths: [file], execCommand,
  });
  t.after(() => loader.dispose());
  await loader.reload();
  const first = globalThis[key];
  const echoed = await first.exec(process.execPath, ["-e", "process.stdout.write('trusted-esm-ok')"]);
  assert.equal(echoed.stdout, "trusted-esm-ok");
  assert.equal(echoed.code, 0);
  await loader.reload();
  await assert.rejects(() => first.exec(process.execPath, ["stale"]), /stale|disposed|no longer active/);
  const second = globalThis[key];
  const again = await second.exec(process.execPath, ["-e", "process.stdout.write('trusted-reload-ok')"]);
  assert.match(again.stdout, /trusted-reload-ok/);
  await loader.dispose();
  await assert.rejects(() => second.exec(process.execPath, ["gone"]), /stale|disposed|no longer active/);
});

test("host injects a custom command runner into ESM without a default runner", { timeout: 15000 }, async t => {
  const { cwd, agentDir } = await fixture(t);
  const key = "__sdkExecTrustedHostSpawn";
  t.after(() => { delete globalThis[key]; });
  const file = await writeCapture(agentDir, "exec-spawn.mjs", key);
  const loader = new DefaultResourceLoader({
    cwd, agentDir, ...quiet, additionalExtensionPaths: [file],
  }, { execCommand: createExecCommand(nodeHost()) });
  t.after(() => loader.dispose());
  await loader.reload();
  const result = await globalThis[key].exec(process.execPath, ["-e", "process.stdout.write('trusted-spawn-ok')"]);
  assert.equal(result.stdout, "trusted-spawn-ok");
});

test("dispose aborts in-flight authorized exec on the resource loader", { timeout: 8000 }, async t => {
  const { cwd, agentDir } = await fixture(t);
  const calls = [];
  const key = "__sdkExecTrustedHostHold";
  t.after(() => { delete globalThis[key]; });
  const file = await writeCapture(agentDir, "exec-hold.mjs", key);
  const loader = new DefaultResourceLoader({
    cwd, agentDir, ...quiet, additionalExtensionPaths: [file], execCommand: fakeExec(calls),
  });
  await loader.reload();
  const running = globalThis[key].exec("hold", [], { timeout: 5_000 });
  const start = Date.now();
  while (calls.length === 0) {
    if (Date.now() - start > 4000) throw new Error("authorized exec did not start");
    await new Promise(resolve => setTimeout(resolve, 10));
  }
  assert.equal(calls[0].options.signal.aborted, false);
  await loader.dispose();
  assert.equal(calls[0].options.signal.aborted, true);
  assert.equal((await running).killed, true);
});

test("trusted-extensions refuses exec by default and honors explicit host injection", { timeout: 15000 }, async t => {
  const { cwd, agentDir } = await fixture(t, "sdk-exec-trusted-ext-");
  const deniedKey = "__sdkExecTrustedExtDenied";
  const allowedKey = "__sdkExecTrustedExtAllowed";
  t.after(() => { delete globalThis[deniedKey]; delete globalThis[allowedKey]; });
  const deniedFile = await writeCapture(agentDir, "denied.mjs", deniedKey);
  const allowedFile = await writeCapture(agentDir, "allowed.mjs", allowedKey);
  const denied = await loadExtensions([deniedFile], cwd);
  t.after(() => denied.dispose());
  await assert.rejects(() => globalThis[deniedKey].exec(process.execPath, ["no"]), /not authorized/);

  const allowed = await loadExtensions([allowedFile], cwd, { execCommand: createExecCommand(nodeHost()) });
  t.after(() => allowed.dispose());
  const result = await globalThis[allowedKey].exec(process.execPath, ["-e", "process.stdout.write('trusted-ext-ok')"]);
  assert.equal(result.stdout, "trusted-ext-ok");
  const previous = globalThis[allowedKey];
  await allowed.reload();
  await assert.rejects(() => previous.exec(process.execPath, ["stale"]), /stale|disposed|no longer active/);
  const next = await globalThis[allowedKey].exec(process.execPath, ["-e", "process.stdout.write('trusted-ext-reload')"]);
  assert.match(next.stdout, /trusted-ext-reload/);
  await allowed.dispose();
  await assert.rejects(() => globalThis[allowedKey].exec(process.execPath, ["gone"]), /stale|disposed|no longer active/);
});

test("createAgentSessionServices keeps unauthorized exec closed and isolates explicit authorization", { timeout: 8000 }, async t => {
  const { cwd, agentDir } = await fixture(t);
  const denied = [];
  const allowed = [];
  const calls = [];
  const closed = await createAgentSessionServices({
    cwd, agentDir, resourceLoaderOptions: { extensionFactories: [captureFactory(denied)] },
  });
  t.after(() => closed.modelRuntime.dispose());
  t.after(() => closed.resourceLoader.dispose());
  await assert.rejects(() => denied[0].exec(process.execPath, ["no"]), /not authorized/);

  const open = await createAgentSessionServices({
    cwd, agentDir, execCommand: fakeExec(calls),
    resourceLoaderOptions: { extensionFactories: [captureFactory(allowed)] },
  });
  t.after(() => open.modelRuntime.dispose());
  t.after(() => open.resourceLoader.dispose());
  assert.equal((await allowed[0].exec("runtime-ok", [])).stdout, "runtime-ok");
  await assert.rejects(() => denied[0].exec("runtime-ok", []), /not authorized/);
  await open.resourceLoader.reload();
  await assert.rejects(() => allowed[0].exec("runtime-ok", []), /stale|disposed|no longer active/);
});
