import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { JsAgentSession } from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { createAgentSession as portableSession } from "../coding-agent/js/index.mjs";
import { createAgentSession as trustedSession } from "../coding-agent/js/trusted-local.mjs";
import { createExtensionResourceLoader } from "../coding-agent/js/extensions.mjs";
import { SessionManager } from "../coding-agent/js/session.mjs";

if (typeof JsAgentSession !== "function") {
  throw new Error("Compiled Kotlin AgentSession is required");
}

const workspace = fileURLToPath(new URL("../../build/", import.meta.url));
const model = { provider: "local", id: "demo", api: "test", contextWindow: 4096 };
const usage = {
  input: 1, output: 1, cacheRead: 0, cacheWrite: 0, totalTokens: 2,
  cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0, total: 0 },
};
const hosts = [
  {
    name: "portable",
    create: portableSession,
    allow: names => ({ allowedToolNames: names }),
    exclude: names => ({ excludedToolNames: names }),
    catalog: tools => ({ tools }),
    resume: { usesDefaultTools: true },
  },
  {
    name: "trusted-local",
    create: trustedSession,
    allow: names => ({ tools: names, noTools: "all" }),
    exclude: names => ({ excludeTools: names }),
    catalog: tools => ({ customTools: tools, noTools: "all" }),
    resume: {},
  },
];

function tool(name, extra = {}) {
  return {
    name, label: name, description: name, parameters: { type: "object", properties: {} },
    async execute() { return { content: [{ type: "text", text: name }], details: {} }; },
    ...extra,
  };
}

function refs(names) {
  return names.map(name => ({ name, description: name, parameters: { type: "object" } }));
}

function declared(messages) {
  const names = [];
  for (const message of messages ?? []) {
    if (message.role !== "system") continue;
    for (const item of message.toolsRemoved ?? []) {
      const index = names.indexOf(item.name);
      if (index >= 0) names.splice(index, 1);
    }
    for (const item of message.toolsAdded ?? []) if (!names.includes(item.name)) names.push(item.name);
  }
  return names;
}

function streamOf(requests) {
  return (_model, context) => {
    requests.push({
      declared: declared(context.messages),
      descriptions: Object.fromEntries((context.messages ?? [])
        .filter(message => message.role === "system")
        .flatMap(message => message.toolsAdded ?? [])
        .map(item => [item.name, item.description])),
    });
    const message = {
      role: "assistant", api: model.api, provider: model.provider, model: model.id,
      content: [{ type: "text", text: "ok" }], stopReason: "stop", timestamp: Date.now(), usage,
    };
    return {
      async *[Symbol.asyncIterator]() { yield { type: "done", reason: "stop", message }; },
      result: async () => message,
    };
  };
}

async function fixture(t) {
  await mkdir(workspace, { recursive: true });
  const cwd = await mkdtemp(join(workspace, "sdk-session-tool-selection-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  return cwd;
}

async function load(t, cwd, factories) {
  const loader = await createExtensionResourceLoader({ cwd, factories });
  t.after(() => loader.dispose());
  return loader;
}

async function open(t, host, options = {}) {
  const cwd = options.cwd ?? await fixture(t);
  const sessionManager = options.sessionManager ?? SessionManager.inMemory(cwd);
  const { session } = await host.create({
    cwd, model, sessionManager,
    ...(host.name === "trusted-local" ? { agentDir: cwd } : {}),
    ...options, sessionManager,
  });
  t.after(() => session.dispose());
  assert.equal(session instanceof JsAgentSession, true);
  if (options.resourceLoader) await session.bindExtensions({});
  return { session, sessionManager, cwd };
}

function record(sessionManager, added, removed = []) {
  return sessionManager.appendMessage({
    role: "system", content: "", toolsAdded: refs(added), toolsRemoved: refs(removed), timestamp: Date.now(),
  });
}

for (const host of hosts) {
  test(`${host.name}: allowlist wildcards declare matching direct tools and keep deferred callable`, async t => {
    const { session } = await open(t, host, {
      ...host.allow(["local*"]),
      ...host.catalog([
        tool("local_direct", { defaultActive: false }),
        tool("local_nested", { exposure: "deferred" }),
        tool("other"),
      ]),
    });
    assert.deepEqual(session.getAllTools().map(item => item.name).sort(), ["local_direct", "local_nested"]);
    assert.deepEqual([...session.getActiveToolNames()], ["local_direct"]);
    assert.deepEqual([...session.getCallableToolNames()].sort(), ["local_direct", "local_nested"]);
  });

  test(`${host.name}: unnamed MCP tools stay registered for codemode and deferred, not declared`, async t => {
    const { session } = await open(t, host, {
      ...host.allow(["read", "codemode"]),
      ...host.catalog([
        tool("read"), tool("codemode"), tool("bash"),
        tool("mcp__docs__search", { exposure: "deferred" }),
        tool("mcp__docs__fail", { exposure: "codemode" }),
        tool("mcp__docs__shot", { exposure: "direct" }),
        tool("list_mcp_resources", { exposure: "deferred" }),
      ]),
    });
    const registered = session.getAllTools().map(item => item.name);
    assert.equal(registered.includes("bash"), false);
    assert.equal(registered.includes("mcp__docs__shot"), true);
    assert.equal(registered.includes("list_mcp_resources"), true);
    assert.deepEqual([...session.getActiveToolNames()], ["read", "codemode"]);
    assert.deepEqual([...session.getCallableToolNames()].sort(), [
      "codemode", "list_mcp_resources", "mcp__docs__fail", "mcp__docs__search", "read",
    ]);
    session.setActiveToolsByName(["read", "codemode", "mcp__docs__shot", "mcp__docs__search"]);
    assert.deepEqual([...session.getActiveToolNames()], ["read", "codemode"]);
  });

  test(`${host.name}: mcp allowlist patterns filter registration and exclude wins`, async t => {
    const { session } = await open(t, host, {
      ...host.allow(["codemode", "mcp__docs__s*"]),
      ...host.exclude(["mcp__docs__fail"]),
      ...host.catalog([
        tool("codemode"),
        tool("mcp__docs__search", { exposure: "codemode" }),
        tool("mcp__docs__fail", { exposure: "codemode" }),
        tool("mcp__docs__shot"),
        tool("list_mcp_resources"),
      ]),
    });
    const registered = session.getAllTools().map(item => item.name).sort();
    assert.deepEqual(registered, ["codemode", "mcp__docs__search", "mcp__docs__shot"]);
    assert.deepEqual([...session.getActiveToolNames()], ["codemode", "mcp__docs__shot"]);
    assert.equal(session.getCallableToolNames().includes("mcp__docs__search"), true);
  });

  test(`${host.name}: tool_search can declare unnamed deferred MCP tools only`, async t => {
    const { session } = await open(t, host, {
      ...host.allow(["tool_search"]),
      ...host.catalog([
        tool("tool_search"),
        tool("mcp__docs__search", { exposure: "deferred", defaultActive: false }),
        tool("mcp__docs__fail", { exposure: "direct" }),
      ]),
    });
    assert.deepEqual([...session.getActiveToolNames()], ["tool_search"]);
    session.setActiveToolsByName(["tool_search", "mcp__docs__search", "mcp__docs__fail"]);
    assert.deepEqual([...session.getActiveToolNames()], ["tool_search", "mcp__docs__search"]);
  });

  test(`${host.name}: exclude-tools cannot be revived by late register`, async t => {
    const cwd = await fixture(t);
    let api;
    const resourceLoader = await load(t, cwd, [pi => {
      api = pi;
      pi.on("session_start", () => {
        pi.registerTool(tool("ask_question"));
        pi.registerTool(tool("late"));
      });
    }]);
    const { session } = await open(t, host, {
      cwd, resourceLoader,
      ...host.exclude(["ask_question", "late", "mcp__docs__f*"]),
      ...(host.name === "portable"
        ? { tools: [tool("keep"), tool("mcp__docs__search", { exposure: "deferred" })] }
        : { customTools: [tool("keep"), tool("mcp__docs__search", { exposure: "deferred" })] }),
    });
    api.registerTool(tool("mcp__docs__fail", { exposure: "codemode" }));
    api.registerTool(tool("late"));
    session.setActiveToolsByName(["keep", "late", "ask_question", "mcp__docs__fail"]);
    const registered = session.getAllTools().map(item => item.name);
    assert.equal(registered.includes("keep"), true);
    assert.equal(registered.includes("mcp__docs__search"), true);
    for (const name of ["ask_question", "late", "mcp__docs__fail"]) {
      assert.equal(registered.includes(name), false);
      assert.equal(session.getActiveToolNames().includes(name), false);
    }
  });

  test(`${host.name}: restored pending tools activate on late register and drop after the next prompt`, async t => {
    const cwd = await fixture(t);
    const sessionManager = SessionManager.inMemory(cwd);
    record(sessionManager, ["tool_search", "mcp__docs__search"]);
    let api;
    const resourceLoader = await load(t, cwd, [pi => {
      api = pi;
      pi.registerTool(tool("tool_search", { defaultActive: false }));
    }]);
    const first = await open(t, host, {
      cwd, sessionManager, resourceLoader, ...host.resume,
      ...(host.name === "portable" ? { tools: [] } : {}),
    });
    assert.equal(first.session.getActiveToolNames().includes("tool_search"), true);
    api.registerTool(tool("mcp__docs__search", { exposure: "deferred", defaultActive: false }));
    assert.equal(first.session.getActiveToolNames().includes("mcp__docs__search"), true);

    const replay = SessionManager.inMemory(cwd);
    record(replay, ["tool_search", "mcp__docs__search"]);
    let late;
    const delayed = await load(t, cwd, [pi => {
      late = pi;
      pi.registerTool(tool("tool_search", { defaultActive: false }));
    }]);
    const requests = [];
    const second = await open(t, host, {
      cwd, sessionManager: replay, resourceLoader: delayed, ...host.resume, streamFn: streamOf(requests),
      ...(host.name === "portable" ? { tools: [] } : {}),
    });
    await second.session.prompt("go");
    late.registerTool(tool("mcp__docs__search", { exposure: "deferred", defaultActive: false }));
    assert.equal(second.session.getAllTools().some(item => item.name === "mcp__docs__search"), true);
    assert.equal(second.session.getActiveToolNames().includes("mcp__docs__search"), false);
    assert.equal(requests[0].declared.includes("mcp__docs__search"), false);
  });

  test(`${host.name}: dropping a restored tool clears pending, dropping only a new tool does not`, async t => {
    const cwd = await fixture(t);
    const kept = SessionManager.inMemory(cwd);
    record(kept, ["tool_search", "mcp__docs__search"]);
    let keepApi;
    const keepLoader = await load(t, cwd, [pi => {
      keepApi = pi;
      pi.registerTool(tool("tool_search", { defaultActive: false }));
      pi.registerTool(tool("loader"));
      pi.on("session_start", () => pi.setActiveTools(pi.getActiveTools().filter(name => name !== "loader")));
    }]);
    const keep = await open(t, host, {
      cwd, sessionManager: kept, resourceLoader: keepLoader, ...host.resume,
      ...(host.name === "portable" ? { tools: [] } : {}),
    });
    keepApi.registerTool(tool("mcp__docs__search", { exposure: "deferred", defaultActive: false }));
    assert.equal(keep.session.getActiveToolNames().includes("mcp__docs__search"), true);
    assert.equal(keep.session.getActiveToolNames().includes("loader"), false);

    const dropped = SessionManager.inMemory(cwd);
    record(dropped, ["tool_search", "mcp__docs__search"]);
    let dropApi;
    const dropLoader = await load(t, cwd, [pi => {
      dropApi = pi;
      pi.registerTool(tool("tool_search", { defaultActive: false }));
      pi.on("session_start", () => pi.setActiveTools([]));
    }]);
    const drop = await open(t, host, {
      cwd, sessionManager: dropped, resourceLoader: dropLoader, ...host.resume,
      ...(host.name === "portable" ? { tools: [] } : {}),
    });
    dropApi.registerTool(tool("mcp__docs__search", { exposure: "deferred", defaultActive: false }));
    assert.equal(drop.session.getActiveToolNames().includes("mcp__docs__search"), false);
    assert.equal(drop.session.getActiveToolNames().includes("tool_search"), false);
  });

  test(`${host.name}: navigateTree restores the real branch before session_tree handlers`, async t => {
    const cwd = await fixture(t);
    const sessionManager = SessionManager.inMemory(cwd);
    record(sessionManager, ["echo"]);
    const first = sessionManager.appendMessage({ role: "user", content: "first", timestamp: Date.now() });
    record(sessionManager, ["late"]);
    const last = sessionManager.appendMessage({ role: "user", content: "second", timestamp: Date.now() });
    const seen = [];
    const resourceLoader = await load(t, cwd, [pi => {
      pi.on("session_tree", () => seen.push([...session.getActiveToolNames()].sort()));
    }]);
    var session;
    ({ session } = await open(t, host, {
      cwd, sessionManager, resourceLoader, ...host.resume,
      ...(host.name === "portable"
        ? { tools: [tool("echo")], customTools: [tool("late", { defaultActive: false })] }
        : { customTools: [tool("echo"), tool("late", { defaultActive: false })] }),
    }));
    assert.deepEqual([...session.getActiveToolNames()].sort(), ["echo", "late"]);
    await session.navigateTree(first, { summarize: false });
    assert.deepEqual([...session.getActiveToolNames()], ["echo"]);
    await session.navigateTree(last, { summarize: false });
    assert.deepEqual([...session.getActiveToolNames()].sort(), ["echo", "late"]);
    assert.deepEqual(seen, [["echo"], ["echo", "late"]]);
  });

  test(`${host.name}: navigateTree keeps unnamed MCP inactive and codemode tools callable`, async t => {
    const cwd = await fixture(t);
    const sessionManager = SessionManager.inMemory(cwd);
    record(sessionManager, ["mcp__docs__search", "codemode"]);
    const first = sessionManager.appendMessage({ role: "user", content: "first", timestamp: Date.now() });
    sessionManager.appendMessage({ role: "user", content: "second", timestamp: Date.now() });
    const { session } = await open(t, host, {
      cwd, sessionManager,
      ...host.allow(["read", "codemode"]),
      ...host.catalog([
        tool("read"), tool("codemode"),
        tool("mcp__docs__search", { exposure: "codemode" }),
      ]),
    });
    session.setActiveToolsByName(["read", "codemode"]);
    await session.navigateTree(first, { summarize: false });
    assert.equal(session.getActiveToolNames().includes("mcp__docs__search"), false);
    assert.equal(session.getAllTools().some(item => item.name === "mcp__docs__search"), true);
    assert.equal(session.getCallableToolNames().includes("mcp__docs__search"), true);
    assert.equal(session.getActiveToolNames().includes("codemode"), true);
  });

  test(`${host.name}: before_agent_start loadout changes apply prepareLoadout on the same request`, async t => {
    const cwd = await fixture(t);
    const requests = [];
    const resourceLoader = await load(t, cwd, [pi => {
      pi.registerTool(tool("echo"));
      pi.registerTool({
        ...tool("runner"), exposure: "model-only", defaultActive: false,
        prepareLoadout: loadout => ({
          hiddenDeclarations: ["echo"],
          descriptions: { runner: "run:" + loadout.callable.map(item => item.name).join(",") },
        }),
      });
      let turn = 0;
      pi.on("before_agent_start", event => {
        if (turn++ === 0) pi.setActiveTools(["echo", "runner"]);
        else event.systemPromptOptions.selectedTools = ["echo"];
      });
    }]);
    const { session } = await open(t, host, {
      cwd, resourceLoader, streamFn: streamOf(requests),
      ...host.allow(["echo", "runner"]),
      ...host.catalog([tool("echo")]),
      initialActiveToolNames: ["echo"],
    });
    session.setActiveToolsByName(["echo"]);
    await session.prompt("first");
    assert.deepEqual([...session.getActiveToolNames()], ["echo", "runner"]);
    assert.equal(session.agent.state.tools.find(item => item.name === "runner")?.description, "run:echo");
    assert.deepEqual(requests[0].declared, ["runner"]);
    await session.prompt("second");
    assert.deepEqual([...session.getActiveToolNames()], ["echo"]);
    assert.equal(session.agent.state.tools.find(item => item.name === "echo")?.description, "echo");
    assert.deepEqual(requests[1].declared, ["echo"]);
  });
}
