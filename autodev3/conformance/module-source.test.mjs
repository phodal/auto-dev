import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm, stat, symlink, utimes, writeFile } from "node:fs/promises";
import { join, relative } from "node:path";
import test from "node:test";
import { fileURLToPath, pathToFileURL } from "node:url";
import { createExtensionImporter, loadExtensionModule } from "../coding-agent/js/extension-modules.mjs";

async function fixture(t) {
  const logs = fileURLToPath(new URL("../../build/pi-logs/", import.meta.url));
  await mkdir(logs, { recursive: true });
  const dir = await mkdtemp(join(logs, "extension-source-"));
  t.after(() => rm(dir, { recursive: true, force: true }));
  return dir;
}

test("validates the original specifier before resolving it against a supplied working directory", async t => {
  const dir = await fixture(t);
  for (const source of ["https://example.invalid/extension.mjs", "package:module.mjs", "//remote/plugin.mjs"]) {
    await assert.rejects(loadExtensionModule(source, {}, dir), /local extension file/);
  }
  await writeFile(join(dir, "relative.mjs"), "export default api => { api.loaded = true; }");
  const api = {};
  await loadExtensionModule("relative.mjs", api, dir);
  assert.equal(api.loaded, true);
});

test("awaits a single factory, passes the original API and hands cleanup to the host", async t => {
  const dir = await fixture(t);
  const path = join(dir, "extension #1%.mjs");
  await writeFile(path, `
    export default async function (pi) {
      if (this !== undefined) throw new Error("Unexpected receiver");
      pi.on("session_start", event => event.push("first"));
      await new Promise(resolve => setImmediate(resolve));
      pi.registerTool({ name: "probe", parameters: {}, execute: () => pi });
      pi.on("session_start", event => event.push("second"));
      pi.onDispose(() => "explicit");
      return () => "returned";
    }
  `);
  const calls = [], handlers = [], cleanup = [];
  let tool;
  const api = {
    on(name, handler) { calls.push(name); handlers.push(handler); },
    registerTool(def) { calls.push(def.name); tool = def; },
    onDispose(fn) { assert.equal(this, api); calls.push("dispose"); cleanup.push(fn); },
  };
  await loadExtensionModule(pathToFileURL(path), api);
  assert.deepEqual(calls, ["session_start", "probe", "session_start", "dispose", "dispose"]);
  assert.equal(tool.execute(), api);
  const seen = [];
  for (const handler of handlers) await handler(seen);
  assert.deepEqual(seen, ["first", "second"]);
  assert.deepEqual(cleanup.map(fn => fn()), ["explicit", "returned"]);
});

for (const suffix of ["mjs", "js"]) {
  test(`reloads .${suffix} entries at identical size and mtime, including concurrent imports`, async t => {
    const dir = await fixture(t);
    const path = join(dir, "plugin." + suffix);
    const source = version => `
      let runs = 0;
      export default pi => pi.registerTool({ name: "${version}", runs: ++runs });
    `;
    const tools = [];
    const api = { registerTool(def) { tools.push(def); } };
    const stamp = new Date(1700000000000);
    await writeFile(path, source("one"));
    await utimes(path, stamp, stamp);
    const before = await stat(path);
    await loadExtensionModule(relative(process.cwd(), path), api);
    await writeFile(path, source("two"));
    await utimes(path, stamp, stamp);
    assert.equal((await stat(path)).mtimeMs, before.mtimeMs);
    await Promise.all([loadExtensionModule(pathToFileURL(path).href, api), loadExtensionModule(path, api)]);
    assert.deepEqual(tools, [{ name: "one", runs: 1 }, { name: "two", runs: 1 }, { name: "two", runs: 1 }]);
  });
}

test("resolves linked entries at their real location and shares native dependencies", async t => {
  const dir = await fixture(t);
  const store = join(dir, "store");
  await mkdir(store);
  await writeFile(join(store, "helper.mjs"), "export const helper = {};");
  await writeFile(join(store, "index.mjs"), `
    import { helper } from "./helper.mjs";
    export default pi => pi.registerTool({ name: "linked", helper });
  `);
  const entry = join(dir, "linked.mjs");
  await symlink(join(store, "index.mjs"), entry);
  const tools = [];
  const api = { registerTool(def) { tools.push(def); } };
  await loadExtensionModule(entry, api);
  await loadExtensionModule(entry, api);
  assert.ok(tools[0].helper);
  assert.equal(tools[0].helper, tools[1].helper);
});

test("rejects non-local and malformed entries before importing", async () => {
  for (const entry of [
    null, {}, 42, "", " ", "a\0.mjs", "https://example.invalid/a.js", new URL("http://example.invalid/a.js"),
    "file://remote.invalid/share/a.mjs", "file:////remote/share/a.mjs", "//remote/a.js", "\\\\remote\\a.js",
    "file:relative.js", "file:///a.mjs?x=1", "file:///a.mjs#x", "node:fs", "data:text/javascript,throw 1",
  ]) {
    await assert.rejects(loadExtensionModule(entry, {}), /local extension/);
  }
});

test("does not search directories or follow aliases to unsupported formats", async t => {
  const dir = await fixture(t);
  const entry = join(dir, "folder.js");
  await mkdir(entry);
  await writeFile(join(entry, "index.js"), 'throw new Error("Must not run");');
  await assert.rejects(loadExtensionModule(entry, {}), /regular extension file/);
  for (const suffix of ["ts", "cjs", "json"]) {
    const file = join(dir, "entry." + suffix);
    await writeFile(file, 'throw new Error("Must not run");');
    await assert.rejects(loadExtensionModule(file, {}), /\.mjs or \.js/);
  }
  const link = join(dir, "alias.mjs");
  await symlink(join(dir, "entry.cjs"), link);
  await assert.rejects(loadExtensionModule(link, {}), /\.mjs or \.js/);
  await assert.rejects(loadExtensionModule(join(dir, "missing.mjs"), {}), { code: "ENOENT" });
});

test("does not evaluate a CommonJS .js entry or accept its synthetic default", async t => {
  const dir = await fixture(t);
  await writeFile(join(dir, "package.json"), '{"type":"commonjs"}');
  const path = join(dir, "entry.js");
  await writeFile(path, 'throw new Error("Must not run"); module.exports = () => {};');
  await assert.rejects(loadExtensionModule(path, {}), /Expected an ES module/);
});

test("reports the failing import and recovers after the same path is fixed", async t => {
  const path = join(await fixture(t), "broken.mjs");
  await writeFile(path, "export default (");
  await assert.rejects(loadExtensionModule(path, {}), error =>
    error.message.includes(path) && error.cause instanceof SyntaxError);
  await writeFile(path, 'import "./absent.mjs";');
  await assert.rejects(loadExtensionModule(path, {}), /broken\.mjs.*absent\.mjs/);
  for (const code of ["export const run = () => {};", "export default 1;"]) {
    await writeFile(path, code);
    await assert.rejects(loadExtensionModule(path, {}), /broken\.mjs.*default factory/);
  }
  await writeFile(path, "export default () => {};");
  await loadExtensionModule(path, {});
});

test("propagates factory and registration failures without taking over rollback", async t => {
  const path = join(await fixture(t), "failure.mjs");
  await writeFile(path, `
    export default async pi => {
      pi.onDispose(pi.cleanup);
      await Promise.resolve();
      pi.registerTool({ name: "probe" });
      throw pi.failure;
    }
  `);
  const failure = new Error("install failed");
  const denied = new Error("tool denied");
  const staged = [];
  const api = {
    failure, cleanup: () => assert.fail("Only the host can roll back"),
    onDispose(fn) { staged.push(fn); }, registerTool() {},
  };
  await assert.rejects(loadExtensionModule(path, api), error => error === failure);
  api.registerTool = () => { throw denied; };
  await assert.rejects(loadExtensionModule(path, api), error => error === denied);
  assert.deepEqual(staged, [api.cleanup, api.cleanup]);
});

test("a browser host supplies resolution and receives the same factory contract", async () => {
  const calls = [];
  const load = createExtensionImporter(async key => {
    calls.push(key);
    return { default: api => { api.on("start", () => {}); return () => "done"; } };
  });
  await load("bundled", { on(name) { calls.push(name); }, onDispose(fn) { calls.push(fn()); } });
  assert.deepEqual(calls, ["bundled", "start", "done"]);
});
