import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { randomBytes } from "node:crypto";
import { once } from "node:events";
import { existsSync } from "node:fs";
import { mkdir, mkdtemp, readdir, readFile, realpath, rm, stat } from "node:fs/promises";
import { createServer } from "node:http";
import { extname, join, sep } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

const library = fileURLToPath(new URL("..", import.meta.url));
const workspaceRoot = fileURLToPath(new URL("../..", import.meta.url));
const developmentLibrary = join(library, "host/build/dist/js/developmentLibrary");
const codingAgentLibrary = join(library, "coding-agent/build/dist/js/developmentLibrary");
const servedExtensions = new Set([".mjs", ".js", ".map", ".json"]);
const reportLimit = 32 * 1024;
const nodeOnlyEntries = [
  "/coding-agent/js/trusted-extensions.mjs",
  "/coding-agent/js/session.mjs",
  "/coding-agent/js/files.mjs",
  "/coding-agent/js/process.mjs",
];
const browserAllowedHits = [
  "/harness.html", "/", "/coding-agent/js/extension-modules.mjs", "/coding-agent/js/extensions.mjs",
  "/examples/plugins/workspace.mjs", ...nodeOnlyEntries,
];

function mime(file) {
  const ext = extname(file);
  if (ext === ".mjs" || ext === ".js") return "text/javascript; charset=utf-8";
  return ext === ".json" || ext === ".map" ? "application/json; charset=utf-8" : "application/octet-stream";
}

function requestPath(raw) {
  let parsed;
  try { parsed = new URL(raw ?? "/", "http://127.0.0.1"); } catch { return null; }
  if (parsed.username || parsed.password || parsed.hash) return null;
  let pathname;
  try { pathname = decodeURIComponent(parsed.pathname); } catch { return null; }
  if (!pathname.startsWith("/") || pathname.includes("\0") || pathname.includes("\\")) return null;
  if (pathname.split("/").includes("..") || pathname.includes("//")) return null;
  return pathname;
}

async function collectFiles(directory, urlPrefix, allowed) {
  const root = await realpath(directory);
  for (const name of await readdir(root)) {
    if (!servedExtensions.has(extname(name))) continue;
    const file = await realpath(join(root, name));
    if (file !== root && !file.startsWith(root + sep)) continue;
    if (!(await stat(file)).isFile()) continue;
    allowed.set(urlPrefix + "/" + name, file);
  }
}

async function allowFile(allowed, urlPath, relative) {
  allowed.set(urlPath, await realpath(join(library, relative)));
}

async function allowList() {
  const allowed = new Map();
  await collectFiles(join(library, "host/js"), "/host/js", allowed);
  await collectFiles(developmentLibrary, "/host/build/dist/js/developmentLibrary", allowed);
  await collectFiles(codingAgentLibrary, "/coding-agent/build/dist/js/developmentLibrary", allowed);
  await allowFile(allowed, "/coding-agent/js/extension-modules.mjs", "coding-agent/js/extension-modules.mjs");
  await allowFile(allowed, "/coding-agent/js/extensions.mjs", "coding-agent/js/extensions.mjs");
  await allowFile(allowed, "/examples/plugins/workspace.mjs", "examples/plugins/workspace.mjs");
  for (const path of nodeOnlyEntries) await allowFile(allowed, path, path.slice(1));
  return allowed;
}

function harnessHtml(reportPath) {
  return `<!doctype html><meta charset="utf-8"><title>browser extensions</title>
<script type="module">
const reportPath = ${JSON.stringify(reportPath)};
let posted = false;
const report = value => {
  posted = true;
  fetch(reportPath, { method: "POST", headers: { "content-type": "application/json" }, body: JSON.stringify(value) });
};
const fail = (stage, error, suggestion) => report({
  ok: false, stage, error: String(error?.stack ?? error), suggestion: suggestion ?? null,
});
const stale = /stale|disposed/;
try {
  if (globalThis.process?.versions?.node) throw new Error("Node runtime leaked into the browser page");
  if (typeof require === "function") throw new Error("CommonJS require is present");
  if (typeof module === "object" && module?.exports) throw new Error("CommonJS module is present");
  const nodeDenied = [];
  const denyImport = async specifier => {
    try { await import(specifier); }
    catch (error) {
      const text = String(error?.message ?? error);
      if (specifier.startsWith("/") && /404|not found/i.test(text)) {
        throw new Error(specifier + " was missing instead of denied: " + text);
      }
      nodeDenied.push(specifier);
      return;
    }
    throw new Error("Browser resolved Node module: " + specifier);
  };
  for (const specifier of ["node:fs", "node:fs/promises", "node:module", "fs", "fs/promises", "child_process"]) {
    await denyImport(specifier);
  }
  for (const specifier of ${JSON.stringify(nodeOnlyEntries)}) await denyImport(specifier);
  let hostModule;
  try { hostModule = await import("/host/js/index.mjs"); }
  catch (error) {
    fail("import", error, "Serve host/js and the JS development library as browser ESM with a JavaScript MIME type. Keep relative imports intact. If the Kotlin/JS output needs Node builtins, publish a browser-compatible library instead of adding polyfills.");
    throw error;
  }
  const { ExtensionHost, loadExtensionModule } = hostModule;
  if (typeof ExtensionHost !== "function") throw new Error("ExtensionHost export is missing");
  let nodeLoaderBlocked = false;
  try { await loadExtensionModule("/examples/plugins/workspace.mjs", {}); } catch { nodeLoaderBlocked = true; }
  if (!nodeLoaderBlocked) throw new Error("Default Node file importer ran in the browser");
  const imported = [];
  const trusted = new Map([["workspace", "/examples/plugins/workspace.mjs"]]);
  const importer = async source => {
    const key = source instanceof URL ? source.pathname : String(source);
    const path = trusted.get(key);
    if (!path) throw new Error("Untrusted extension module: " + key);
    imported.push(key);
    return import(path);
  };
  const model = { id: "fixture", api: "in-memory", provider: "local" };
  let calls = 0;
  const streamFn = (model, context, options) => {
    if (!(options.signal instanceof AbortSignal)) throw new Error("Missing abort signal");
    const done = context.messages.at(-1).role === "toolResult";
    const message = {
      role: "assistant", model: model.id, api: model.api, provider: model.provider, timestamp: Date.now(),
      content: done ? [{ type: "text", text: "finished" }] : [{ type: "toolCall", name: "workspace_name", id: "call" + ++calls, arguments: {} }],
      stopReason: done ? "stop" : "toolUse",
    };
    return { async *[Symbol.asyncIterator]() { yield { type: "done", reason: message.stopReason, message }; }, result: async () => message };
  };
  const host = new ExtensionHost({
    principal: "operator", target: "browser", cwd: "/tmp/browser-workspace", model, streamFn, importer,
    pluginGrants: [{ id: "workspace", tools: { workspace_name: "read" } }],
  });
  const events = [];
  host.subscribe(event => events.push(event));
  try {
    await host.reload([{ id: "other", version: "1.0", path: "workspace" }]).then(
      () => { throw new Error("Ungranted plugin was accepted"); },
      error => { if (!/not granted/.test(String(error))) throw error; });
    if (imported.length) throw new Error("Ungranted plan imported a module");
    await host.reload([{ id: "workspace", version: "1.0", path: "https://example.invalid/plugin.mjs" }]).then(
      () => { throw new Error("Untrusted module was imported"); },
      error => { if (!/Untrusted extension module/.test(String(error))) throw error; });
    const handle = await host.reload([{ id: "workspace", version: "1.0", path: "workspace" }]);
    if (JSON.stringify(host.plugins) !== JSON.stringify([{ id: "workspace", version: "1.0", format: "js_module" }])) {
      throw new Error("Unexpected plugins: " + JSON.stringify(host.plugins));
    }
    if (!host.tools.some(tool => tool.name === "workspace_name")) throw new Error("workspace_name was not registered: " + JSON.stringify(host.tools));
    const run = await host.prompt("Name this workspace");
    if (run.aborted) throw new Error("Prompt aborted");
    const result = run.messages.find(message => message.role === "toolResult");
    if (!result) throw new Error("Missing tool result: " + JSON.stringify(run.messages));
    if (result.content?.[0]?.text !== "browser-workspace") throw new Error("Unexpected tool result: " + JSON.stringify(result));
    const updates = events.filter(event => event.type === "tool_execution_update").map(event => event.partialResult?.content?.[0]?.text);
    if (!updates.includes("Reading workspace name")) throw new Error("Missing tool update: " + JSON.stringify(events.map(event => event.type)));
    if (await handle.dispose() !== true) throw new Error("Active plugin handle did not dispose");
    if (await handle.dispose() !== false) throw new Error("Disposed plugin handle stayed live");
    if (host.tools.length || host.plugins.length) throw new Error("Unload left plugins or tools: " + JSON.stringify({ plugins: host.plugins, tools: host.tools }));
    const after = await host.prompt("Name this workspace again");
    const missing = after.messages.find(message => message.role === "toolResult");
    if (!missing || missing.isError !== true) throw new Error("Unloaded tool still ran: " + JSON.stringify(after.messages));
    const reloaded = await host.reload([{ id: "workspace", version: "1.1", path: "workspace" }]);
    if (host.plugins[0]?.version !== "1.1") throw new Error("Reload did not install the new version");
    const again = await host.prompt("Name this workspace");
    const second = again.messages.find(message => message.role === "toolResult");
    if (second?.content?.[0]?.text !== "browser-workspace") throw new Error("Reloaded tool failed: " + JSON.stringify(again.messages));
    await host.reload([]);
    if (await reloaded.dispose() !== false) throw new Error("Stale handle unloaded a later generation");
    if (host.tools.length || host.plugins.length) throw new Error("Final reload left plugins active");

    let sdk;
    try { sdk = await import("/coding-agent/js/extensions.mjs"); }
    catch (error) {
      fail("import-runner", error, "Serve coding-agent/js/extensions.mjs and the coding-agent JS development library as browser ESM. Do not add Node polyfills.");
      throw error;
    }
    const compiled = await import("/coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs");
    if (typeof compiled.jsCreateExtensionRunner !== "function") throw new Error("Compiled Kotlin jsCreateExtensionRunner is required");
    if (typeof sdk.ExtensionRunner !== "function" || typeof sdk.createExtensionResourceLoader !== "function") {
      throw new Error("ExtensionRunner must be a thin adapter over compiled Kotlin");
    }
    const tool = (name, description = name) => ({
      name, label: name, description, parameters: { type: "object", properties: {} },
      async execute() { return { content: [{ type: "text", text: "ok" }], details: {} }; },
    });
    const actions = {
      sendMessage() {}, sendUserMessage() {}, appendEntry() {}, appendUsage() {},
      setSessionName() {}, getSessionName() { return undefined; }, setLabel() {},
      getActiveTools() { return []; }, getAllTools() { return []; }, getSettings() { return {}; },
      setActiveTools() {}, refreshTools() {}, getCommands() { return []; },
      async setModel() { return false; }, getThinkingLevel() { return "off"; }, setThinkingLevel() {},
    };
    const contextActions = {
      getModel() { return undefined; }, getScopedModels() { return []; },
      isIdle() { return true; }, isProjectTrusted() { return true; }, getSignal() { return undefined; },
      abort() {}, hasPendingMessages() { return false; }, shutdown() {},
      getContextUsage() { return undefined; }, compact() {}, getSystemPrompt() { return ""; },
    };
    const openRunner = async factories => {
      const loader = await sdk.createExtensionResourceLoader({ cwd: "/tmp/browser-workspace", factories });
      const loaded = loader.getExtensions();
      if (loaded.errors.length) throw new Error("Factory load errors: " + JSON.stringify(loaded.errors));
      const runner = new sdk.ExtensionRunner(loaded.extensions, loaded.runtime, "/tmp/browser-workspace", {}, {});
      runner.bindCore(actions, contextActions);
      return { loader, runner };
    };
    const registered = await openRunner([
      pi => {
        pi.registerTool(tool("tool_a"));
        pi.registerCommand("cmd-a", { description: "A", handler() {} });
        pi.on("input", async event => ({ action: "transform", text: event.text + "[1]" }));
      },
      pi => {
        pi.registerTool(tool("tool_b"));
        pi.registerTool(tool("shared", "first"));
        pi.registerCommand("cmd-b", { description: "B", handler() {} });
        pi.on("input", async event => ({ action: "transform", text: event.text + "[2]" }));
      },
      pi => { pi.registerTool(tool("shared", "second")); },
    ]);
    const tools = registered.runner.getAllRegisteredTools();
    const toolNames = tools.map(item => item.definition.name).sort();
    if (JSON.stringify(toolNames) !== JSON.stringify(["shared", "tool_a", "tool_b"])) {
      throw new Error("Independent runner missed registered tools: " + JSON.stringify(toolNames));
    }
    if (tools.find(item => item.definition.name === "shared")?.definition.description !== "first") {
      throw new Error("Duplicate tool did not keep the first registration");
    }
    const commands = registered.runner.getRegisteredCommands().map(item => item.name).sort();
    if (JSON.stringify(commands) !== JSON.stringify(["cmd-a", "cmd-b"])) {
      throw new Error("Independent runner missed registered commands: " + JSON.stringify(commands));
    }
    if (registered.runner.getCommand("cmd-a")?.description !== "A") throw new Error("Command lookup failed");
    if (registered.runner.hasHandlers("input") !== true) throw new Error("hasHandlers(input) was false after registration");
    const chained = await registered.runner.emitInput("X", undefined, "interactive");
    if (chained.action !== "transform" || chained.text !== "X[1][2]") {
      throw new Error("Input transforms did not chain: " + JSON.stringify(chained));
    }
    const held = registered.runner.createContext();
    registered.runner.dispose();
    let released = false;
    try { held.isIdle(); } catch (error) { released = stale.test(String(error?.message ?? error)); }
    if (!released) throw new Error("Released runner context stayed live");
    try {
      await registered.runner.emitInput("x", undefined, "interactive");
      throw new Error("Disposed runner still emitted input");
    } catch (error) {
      if (!stale.test(String(error?.message ?? error))) throw error;
    }
    try {
      registered.runner.hasHandlers("input");
      throw new Error("Disposed runner still reported handlers");
    } catch (error) {
      if (!stale.test(String(error?.message ?? error))) throw error;
    }
    await registered.loader.dispose();

    const empty = await openRunner([]);
    if (empty.runner.hasHandlers("input") !== false) throw new Error("Empty runner reported input handlers");
    if ((await empty.runner.emitInput("x", undefined, "interactive")).action !== "continue") {
      throw new Error("Empty runner did not continue input");
    }
    empty.runner.dispose();
    await empty.loader.dispose();

    const png = { type: "image", data: "orig", mimeType: "image/png" };
    const images = [png];
    const preserved = await openRunner([
      pi => pi.on("input", async event => ({ action: "transform", text: "T:" + event.text })),
    ]);
    const kept = await preserved.runner.emitInput("hi", images, "interactive");
    if (kept.action !== "transform" || kept.text !== "T:hi" || kept.images !== images) {
      throw new Error("Transform omitted images: " + JSON.stringify(kept));
    }
    preserved.runner.dispose();
    await preserved.loader.dispose();

    let later = false;
    const handled = await openRunner([
      pi => pi.on("input", async () => ({ action: "handled" })),
      pi => pi.on("input", async () => { later = true; }),
    ]);
    const stopped = await handled.runner.emitInput("X", undefined, "interactive");
    if (stopped.action !== "handled" || later) throw new Error("Handled input did not short-circuit");
    handled.runner.dispose();
    await handled.loader.dispose();

    const seen = [];
    const delivery = [];
    const sourced = await openRunner([
      pi => pi.on("input", async event => {
        seen.push(event.source);
        delivery.push(event.streamingBehavior);
        return { action: "continue" };
      }),
    ]);
    for (const source of ["interactive", "rpc", "extension"]) await sourced.runner.emitInput("x", undefined, source);
    if (JSON.stringify(seen) !== JSON.stringify(["interactive", "rpc", "extension"])) {
      throw new Error("Input source was not preserved: " + JSON.stringify(seen));
    }
    delivery.length = 0;
    await sourced.runner.emitInput("x", undefined, "interactive", "steer");
    await sourced.runner.emitInput("x", undefined, "interactive", "followUp");
    await sourced.runner.emitInput("x", undefined, "interactive");
    if (JSON.stringify(delivery) !== JSON.stringify(["steer", "followUp", null])) {
      throw new Error("streamingBehavior was not preserved: " + JSON.stringify(delivery));
    }
    sourced.runner.dispose();
    await sourced.loader.dispose();

    const errors = [];
    const recovered = await openRunner([
      pi => pi.on("input", async () => { throw new Error("boom"); }),
      pi => pi.on("input", async event => ({ action: "transform", text: event.text + "!" })),
    ]);
    recovered.runner.onError(event => errors.push(event.error));
    const continued = await recovered.runner.emitInput("x", undefined, "interactive");
    if (continued.action !== "transform" || continued.text !== "x!" || !errors.includes("boom")) {
      throw new Error("Input handler error was not isolated: " + JSON.stringify({ continued, errors }));
    }
    recovered.runner.dispose();
    await recovered.loader.dispose();

    report({
      ok: true, imported, nodeLoaderBlocked, tool: result.content[0].text, updates, unloaded: true,
      nodeDenied, runnerTools: toolNames, inputChain: chained.text, inputHandled: true, released: true,
    });
  } finally { host.close(); }
} catch (error) { if (!posted) fail("run", error); }
</script>`;
}

async function readLimited(req, limit) {
  const chunks = [];
  let size = 0;
  for await (const chunk of req) {
    size += chunk.length;
    if (size > limit) throw Object.assign(new Error("payload too large"), { status: 413 });
    chunks.push(chunk);
  }
  return Buffer.concat(chunks);
}

async function startServer(t, reportPath) {
  const allowed = await allowList();
  const hits = [];
  let settle;
  const reported = new Promise(resolve => { settle = resolve; });
  const server = createServer(async (req, res) => {
    const pathname = requestPath(req.url);
    const hit = { method: req.method, path: pathname ?? req.url, status: 0 };
    hits.push(hit);
    const send = (status, headers, body) => {
      hit.status = status;
      res.writeHead(status, headers);
      res.end(req.method === "HEAD" ? undefined : body);
    };
    try {
      if (reportPath && pathname === reportPath) {
        if (req.method !== "POST") return send(405);
        const payload = JSON.parse((await readLimited(req, reportLimit)).toString("utf8"));
        if (!payload || typeof payload !== "object" || Array.isArray(payload)) return send(400, { "content-type": "text/plain; charset=utf-8" }, "invalid report");
        settle(payload);
        return send(204);
      }
      if (req.method !== "GET" && req.method !== "HEAD") return send(405);
      if (pathname === "/" || pathname === "/harness.html") {
        return send(200, { "content-type": "text/html; charset=utf-8", "cache-control": "no-store" }, harnessHtml(reportPath ?? ""));
      }
      const file = pathname == null ? undefined : allowed.get(pathname);
      if (!file) return send(404, { "content-type": "text/plain; charset=utf-8" }, "not found");
      return send(200, { "content-type": mime(file), "cache-control": "no-store" }, await readFile(file));
    } catch (error) {
      send(error.status ?? (error instanceof SyntaxError ? 400 : 500), { "content-type": "text/plain; charset=utf-8" }, String(error));
    }
  });
  server.listen(0, "127.0.0.1");
  await Promise.race([once(server, "listening"), once(server, "error").then(([error]) => { throw error; })]);
  t.after(() => { server.closeAllConnections(); server.close(); });
  return { origin: "http://127.0.0.1:" + server.address().port, hits, reported };
}

function findChrome() {
  const configured = process.env.CHROME_BIN;
  if (configured && !existsSync(configured)) throw new Error("CHROME_BIN does not exist: " + configured);
  if (configured) return configured;
  const candidates = process.platform === "darwin" ? [
    "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
    "/Applications/Chromium.app/Contents/MacOS/Chromium",
    "/Applications/Google Chrome Canary.app/Contents/MacOS/Google Chrome Canary",
  ] : process.platform === "win32" ? [
    "C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe",
    "C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe",
  ] : ["/usr/bin/google-chrome", "/usr/bin/google-chrome-stable", "/usr/bin/chromium", "/usr/bin/chromium-browser"];
  const found = candidates.find(existsSync);
  if (!found) throw new Error("No Chrome found. Install Chrome or set CHROME_BIN. This file is optional and is not part of the default *.test.mjs glob.");
  return found;
}

const chromeStopped = child => child.exitCode != null || child.signalCode != null;
function delay(ms) {
  let id;
  return Object.assign(new Promise(resolve => { id = setTimeout(resolve, ms); }), { cancel: () => clearTimeout(id) });
}
function waitForExit(child) {
  if (chromeStopped(child)) return Promise.resolve();
  return new Promise(resolve => { child.once("exit", resolve); if (chromeStopped(child)) resolve(); });
}
async function stopChrome(child) {
  if (!child || chromeStopped(child)) return;
  child.kill("SIGTERM");
  let wait = delay(3000);
  if (await Promise.race([waitForExit(child).then(() => true), wait.then(() => false)])) return wait.cancel();
  wait.cancel();
  if (!chromeStopped(child)) child.kill("SIGKILL");
  wait = delay(2000);
  await Promise.race([waitForExit(child), wait]);
  wait.cancel();
}

function allowedBrowserHit(path) {
  return String(path).startsWith("/host/") || String(path).startsWith("/coding-agent/build/")
    || browserAllowedHits.includes(path);
}

test("development library is a browser-capable ESM export of JsExtensionHost", async () => {
  const compiled = await import("../host/build/dist/js/developmentLibrary/autodev3-host.mjs");
  const facade = await import("../host/js/index.mjs");
  const codingAgent = await import("../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs");
  const extensions = await import("../coding-agent/js/extensions.mjs");
  assert.equal(typeof compiled.JsExtensionHost, "function");
  assert.equal(typeof facade.ExtensionHost, "function");
  assert.equal(typeof codingAgent.jsCreateExtensionRunner, "function");
  assert.equal(typeof extensions.ExtensionRunner, "function");
  const hostSource = await readFile(join(developmentLibrary, "autodev3-host.mjs"), "utf8");
  assert.match(hostSource, /from '\.\/kotlin-kotlin-stdlib\.mjs'/);
  assert.doesNotMatch(hostSource, /from ['"]node:/);
  assert.doesNotMatch(hostSource, /from ['"](?!\.\/)/);
  const runnerSource = await readFile(join(codingAgentLibrary, "autodev3-coding-agent.mjs"), "utf8");
  assert.doesNotMatch(runnerSource, /from ['"]node:/);
  const adapterSource = await readFile(join(library, "coding-agent/js/extensions.mjs"), "utf8");
  assert.doesNotMatch(adapterSource, /from ['"]node:/);
  assert.doesNotMatch(adapterSource, /import\(['"]node:/);
  const trustedSource = await readFile(join(library, "coding-agent/js/trusted-extensions.mjs"), "utf8");
  assert.match(trustedSource, /from ["']node:fs["']/);
});

test("loopback server only serves the declared extension whitelist", async t => {
  const { origin } = await startServer(t);
  for (const path of ["/host/js/index.mjs", "/coding-agent/js/extension-modules.mjs", "/coding-agent/js/extensions.mjs",
    "/host/build/dist/js/developmentLibrary/autodev3-host.mjs",
    "/coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs",
    "/examples/plugins/workspace.mjs", "/harness.html", ...nodeOnlyEntries]) {
    assert.equal((await fetch(origin + path)).status, 200, path);
  }
  assert.match((await fetch(origin + "/host/js/index.mjs")).headers.get("content-type") ?? "", /javascript/);
  for (const path of ["/examples/plugins/plugins.json", "/host/js/../../README.md", "/host/js/%2e%2e/%2e%2e/README.md",
    "/host/build/dist/js/developmentLibrary/../../../../README.md", "/etc/passwd", "/autodev3/README.md", "/host/js/",
    "/package.json", "/coding-agent/js/trusted-sdk.mjs", "/coding-agent/js/index.mjs",
    "/coding-agent/js/trusted-native-import.cjs"]) assert.equal((await fetch(origin + path)).status, 404, path);
  assert.equal((await fetch(origin + "/host/js/index.mjs", { method: "POST" })).status, 405);
});

test("headless Chrome imports trusted modules and runs KMP plugin reload", { timeout: 90_000 }, async t => {
  const chrome = findChrome();
  const reportPath = "/result/" + randomBytes(16).toString("hex");
  const { origin, hits, reported } = await startServer(t, reportPath);
  await mkdir(join(workspaceRoot, "build"), { recursive: true });
  const profile = await mkdtemp(join(workspaceRoot, "build", "browser-extensions-"));
  const child = spawn(chrome, [
    "--headless=new", "--disable-gpu", "--no-first-run", "--no-default-browser-check", "--disable-extensions",
    "--disable-background-networking", "--disable-sync", "--disable-translate", "--disable-component-update",
    "--metrics-recording-only", "--mute-audio", "--hide-scrollbars", "--password-store=basic", "--use-mock-keychain",
    "--user-data-dir=" + profile, origin + "/harness.html",
  ], { stdio: ["ignore", "pipe", "pipe"] });
  let output = "";
  child.stdout?.on("data", chunk => { output += chunk; });
  child.stderr?.on("data", chunk => { output += chunk; });
  child.once("error", error => { output += String(error); });
  let timer;
  try {
    const outcome = await Promise.race([
      reported.then(report => ({ kind: "report", report })),
      waitForExit(child).then(() => ({ kind: "exit", code: child.exitCode, signal: child.signalCode })),
      once(child, "error").then(([error]) => ({ kind: "exit", code: String(error), signal: null })),
      new Promise(resolve => { timer = setTimeout(() => resolve({ kind: "timeout" }), 75_000); }),
    ]);
    const report = outcome.kind === "report" ? outcome.report : null;
    assert.ok(report, (outcome.kind === "exit" ? "Chrome exited " + outcome.code + " signal " + outcome.signal
      : "Browser harness produced no report") + "\n" + output);
    if (!report.ok) assert.fail(["Browser plugin harness failed at " + report.stage, report.error, report.suggestion ?? "",
      "served: " + hits.filter(hit => hit.status === 200).map(hit => hit.path).join(", ")].filter(Boolean).join("\n"));
    assert.equal(report.nodeLoaderBlocked, true);
    assert.deepEqual(report.imported, ["workspace", "workspace"]);
    assert.equal(report.tool, "browser-workspace");
    assert.equal(report.unloaded, true);
    assert.deepEqual(report.nodeDenied, [
      "node:fs", "node:fs/promises", "node:module", "fs", "fs/promises", "child_process", ...nodeOnlyEntries,
    ]);
    assert.deepEqual(report.runnerTools, ["shared", "tool_a", "tool_b"]);
    assert.equal(report.inputChain, "X[1][2]");
    assert.equal(report.inputHandled, true);
    assert.equal(report.released, true);
    assert.ok(hits.some(hit => hit.path === "/examples/plugins/workspace.mjs" && hit.status === 200));
    for (const path of nodeOnlyEntries) {
      assert.ok(hits.some(hit => hit.path === path && hit.status === 200), path + " was not served for deny check");
    }
    assert.equal(hits.some(hit => hit.status === 200 && !allowedBrowserHit(hit.path)), false);
  } finally {
    clearTimeout(timer);
    await stopChrome(child);
    await rm(profile, { recursive: true, force: true });
  }
});
