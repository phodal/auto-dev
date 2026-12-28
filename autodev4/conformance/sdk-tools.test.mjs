import assert from "node:assert/strict";
import { mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { createAgentSession as portableSession, createBashTool, SessionManager } from "../coding-agent/js/index.mjs";
import { SettingsManager } from "../coding-agent/js/settings.mjs";
import {
  createAgentSession, createAgentSessionFromServices, createAgentSessionServices,
  createAllToolDefinitions, createAllTools, wrapToolDefinition,
} from "../coding-agent/js/trusted-local.mjs";

const builtins = ["bash", "edit", "find", "grep", "ls", "powershell", "read", "write"];
const strict = ["read", "bash", "powershell", "edit", "write"];
const names = session => session.getAllTools().map(tool => tool.name).sort();
const active = session => session.getActiveToolNames().sort();

async function workspace(t) {
  const cwd = await mkdtemp(join(tmpdir(), "autodev3-sdk-tools-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  return cwd;
}

function tool(name, defaultActive = true) {
  return {
    name, label: name, description: name, promptSnippet: "Run " + name, defaultActive,
    parameters: { type: "object", properties: {} },
    async execute(id, args, signal, onUpdate, context) {
      return { content: [{ type: "text", text: context.cwd }], details: { id } };
    },
  };
}

// A host-loaded extension. Registration and all session lifecycle callbacks run through the SDK.
function loader(definitions, start) {
  const runtime = {};
  const tools = new Map();
  function register(definition) {
    tools.set(definition.name, { definition, sourceInfo: { source: "extension", path: "local" } });
    runtime.refreshTools?.();
  }
  definitions.forEach(register);
  const handlers = new Map([["session_start", [event => start?.(register, runtime, event)]]]);
  return {
    getExtensions: () => ({ runtime, extensions: [{ tools, handlers }] }),
    getSystemPrompt: () => undefined, getAppendSystemPrompt: () => [],
    getSkills: () => ({ skills: [] }), getAgentsFiles: () => ({ agentsFiles: [] }),
    getPrompts: () => ({ prompts: [] }), reload() {},
  };
}

async function open(t, cwd, options = {}) {
  const { session } = await createAgentSession({
    cwd, agentDir: cwd, sessionManager: SessionManager.inMemory(cwd), ...options,
  });
  t.after(() => session.dispose());
  return session;
}

test("trusted defaults select a prompt without reducing the catalog or granting the portable host a shell", async t => {
  const cwd = await workspace(t);
  const session = await open(t, cwd, {
    settingsManager: SettingsManager.inMemory({ defaultTools: ["read", "powershell", "edit", "write"] }),
  });
  assert.deepEqual(names(session), builtins);
  assert.deepEqual(session.getActiveToolNames(), ["read", "powershell", "edit", "write"]);
  assert.match(session.systemPrompt, /- powershell: Execute PowerShell commands/);
  assert.doesNotMatch(session.systemPrompt, /- bash:/);
  const { session: portable } = await portableSession({ cwd, model: { id: "offline", provider: "local", api: "test" } });
  t.after(() => portable.dispose());
  assert.deepEqual(names(portable), []);
  await assert.rejects(createBashTool(cwd).execute("check", { command: "exit 0" }), /trustedShell/);
});

test("builtin suppression keeps static, SDK and late registrations while all suppresses the registry", async t => {
  const cwd = await workspace(t);
  for (const noTools of ["builtin", "all"]) {
    const session = await open(t, cwd, {
      noTools, customTools: [tool("custom")],
      resourceLoader: loader([tool("static")], register => register(tool("late"))),
    });
    await session.bindExtensions({});
    if (noTools === "all") {
      assert.deepEqual(names(session), []);
      assert.deepEqual(active(session), []);
      assert.match(session.systemPrompt, /<tools>\n\(none\)\n/);
    } else {
      assert.deepEqual(names(session), [...builtins, "custom", "static", "late"].sort());
      assert.deepEqual(active(session), ["custom", "late", "static"]);
      assert.match(session.systemPrompt, /- late: Run late/);
      assert.doesNotMatch(session.systemPrompt, /- (read|bash):/);
      const late = session.agent.state.tools.find(item => item.name === "late");
      assert.equal((await late.execute("call", {})).content[0].text, cwd);
    }
  }
});

test("ordered modifiers, allowlists and exclusions apply to inactive and dynamically registered tools", async t => {
  const cwd = await workspace(t);
  const options = () => ({
    settingsManager: SettingsManager.inMemory({ defaultTools: ["+grep", "-read"] }),
    resourceLoader: loader([tool("quiet", false)], register => register(tool("late", false))),
    customTools: [tool("custom")],
  });
  const session = await open(t, cwd, { ...options(), tools: ["+quiet", "-write"], excludeTools: ["ba*"] });
  assert.deepEqual(active(session), ["custom", "edit", "grep", "quiet"]);
  assert.equal(session.getToolDefinition("bash"), undefined);
  const added = await open(t, cwd, { ...options(), noTools: "all", tools: ["+quiet"] });
  assert.deepEqual(names(added), ["quiet"]);
  assert.deepEqual(active(added), ["quiet"]);
  for (const key of ["tools", "allowedToolNames"]) {
    const limited = await open(t, cwd, {
      ...options(), [key]: ["read", "l*", "quiet", "custom"], excludeTools: ["cu*", "ls"],
    });
    await limited.bindExtensions({});
    assert.deepEqual(names(limited), ["late", "quiet", "read"]);
    assert.deepEqual(active(limited), ["late", "quiet", "read"]);
  }
  await assert.rejects(open(t, cwd, { tools: ["read", "+grep"] }), /Invalid tools option: tool names cannot be mixed/);
  await assert.rejects(open(t, cwd, { tools: ["-g*"] }), /exact tool names, not patterns: -g\*/);
});

test("service creation preserves settings, explicit tools and suppression", async t => {
  const cwd = await workspace(t);
  const services = await createAgentSessionServices({
    cwd, agentDir: cwd, settingsManager: SettingsManager.inMemory({ defaultTools: ["ls"] }),
  });
  for (const [options, expected] of [[{}, ["ls"]], [{ noTools: "builtin" }, []], [{ tools: ["read"] }, ["read"]]]) {
    const { session } = await createAgentSessionFromServices({ services, sessionManager: SessionManager.inMemory(cwd), ...options });
    t.after(() => session.dispose());
    assert.deepEqual(session.getActiveToolNames(), expected);
  }
});

test("re-registering strict tools preserves the prompt, opt-out, execution schema and real file read", async t => {
  const cwd = await workspace(t);
  await writeFile(join(cwd, "data.txt"), "local content");
  const originals = createAllToolDefinitions(cwd);
  const tools = createAllTools(cwd);
  for (const name of builtins) {
    const expected = strict.includes(name) ? { type: "json_schema", strict: "prefer" } : undefined;
    assert.deepEqual(originals[name].constrainedSampling, expected);
    assert.deepEqual(tools[name].constrainedSampling, expected);
    const override = { ...originals[name], constrainedSampling: false };
    const wrapped = wrapToolDefinition(override);
    assert.equal(wrapped.constrainedSampling, false);
    assert.equal(override.execute, originals[name].execute);
    assert.equal(wrapped.prepareArguments, originals[name].prepareArguments);
  }
  assert.deepEqual(originals.read.parameters.required, ["path"]);
  assert.deepEqual(originals.bash.parameters.required, ["command"]);
  assert.deepEqual(originals.powershell.parameters.required, ["command"]);
  for (const selected of [[], ["read"], strict]) {
    const session = await open(t, cwd, {
      settingsManager: SettingsManager.inMemory({ defaultTools: selected }),
      resourceLoader: loader([], (register, runtime) => {
        for (const name of strict) register({ ...originals[name], constrainedSampling: false });
        runtime.setActiveTools(selected);
      }),
    });
    const prompt = session.systemPrompt;
    await session.bindExtensions({});
    assert.deepEqual(session.getActiveToolNames(), selected);
    assert.equal(session.systemPrompt, prompt);
    for (const name of strict) assert.equal(session.getToolDefinition(name).constrainedSampling, false);
    for (const item of session.agent.state.tools) assert.equal(item.constrainedSampling, false);
    if (selected.includes("read")) {
      const read = session.agent.state.tools.find(item => item.name === "read");
      assert.deepEqual((await read.execute("open", { path: "data.txt" })).content, [{ type: "text", text: "local content" }]);
    }
  }
});

test("reload adds newly configured tools without undoing manual changes, exclusions or modifiers", async t => {
  const cwd = await workspace(t);
  await writeFile(join(cwd, "settings.json"), JSON.stringify({ defaultTools: ["-bash"] }));
  const session = await open(t, cwd, {
    tools: ["-write"], excludeTools: ["find"],
    resourceLoader: loader([tool("quiet", false)]),
  });
  assert.deepEqual(active(session), ["edit", "read"]);
  session.setActiveToolsByName(["read", "edit"]);
  const change = async defaultTools => {
    await writeFile(join(cwd, "settings.json"), JSON.stringify({ defaultTools }));
    await session.reload();
  };
  await change(["-bash", "+quiet", "+grep", "+find", "+write"]);
  assert.deepEqual(active(session), ["edit", "grep", "quiet", "read"]);
  session.setActiveToolsByName(["edit", "grep", "quiet"]);
  await change(["-bash"]);
  assert.deepEqual(active(session), ["edit", "grep", "quiet"]);
  await change(["+read"]);
  assert.deepEqual(active(session), ["bash", "edit", "grep", "quiet"]);
});

test("reload keeps manually enabled tools pending until a fresh extension registers them", async t => {
  const cwd = await workspace(t);
  const late = tool("late", false);
  const resourceLoader = loader([late]);
  const session = await open(t, cwd, { resourceLoader });
  await session.bindExtensions({});
  session.setActiveToolsByName(["read", "late"]);
  const oldRuntime = resourceLoader.getExtensions().runtime;
  resourceLoader.reload = () => Object.assign(resourceLoader, loader([], register => register(late)));
  await session.reload();
  assert.deepEqual(active(session), ["late", "read"]);
  assert.throws(() => oldRuntime.refreshTools(), /stale/);
});

test("wildcards retain deferred tools without declaring them and never widen an explicit host allowlist", async t => {
  const cwd = await workspace(t);
  const session = await open(t, cwd, {
    tools: ["local*"], allowedToolNames: ["read", "local_nested", "local_direct"],
    customTools: [{ ...tool("local_nested"), exposure: "deferred" }, tool("local_direct", false), tool("local_other")],
  });
  assert.deepEqual(names(session), ["local_direct", "local_nested"]);
  assert.deepEqual(active(session), ["local_direct"]);
  assert.deepEqual(session.getCallableToolNames().sort(), ["local_direct", "local_nested"]);
});

test("the default setting reloads independently of explicit choices and manual deactivation", async t => {
  const cwd = await workspace(t);
  const session = await open(t, cwd, { customTools: [tool("quiet", false)] });
  session.setActiveToolsByName(["read", "edit", "write"]);
  await writeFile(join(cwd, "settings.json"), JSON.stringify({ defaultTools: ["+quiet", "+grep"] }));
  await session.reload();
  assert.deepEqual(active(session), ["edit", "grep", "quiet", "read", "write"]);
  await writeFile(join(cwd, "settings.json"), JSON.stringify({ defaultTools: ["-read"] }));
  await session.reload();
  assert.deepEqual(active(session), ["edit", "grep", "quiet", "read", "write"]);
});

test("resume and navigation replay the entire branch and keep unnamed MCP tools inactive", async t => {
  const cwd = await workspace(t);
  const sessionManager = SessionManager.inMemory(cwd);
  const refs = names => names.map(name => ({ name, description: name, parameters: { type: "object" } }));
  const change = (add, remove) => sessionManager.appendMessage({
    role: "system", content: "", toolsAdded: refs(add), toolsRemoved: refs(remove), timestamp: Date.now(),
  });
  change(["read", "grep"], []);
  change([], ["grep"]);
  const target = sessionManager.appendMessage({ role: "user", content: "first", timestamp: Date.now() });
  change(["grep", "quiet"], ["custom"]);
  const kept = sessionManager.appendMessage({ role: "user", content: "second", timestamp: Date.now() });
  sessionManager.appendCompaction("summary", kept, 1000);
  const customTools = [tool("custom"), tool("quiet", false)];
  const session = await open(t, cwd, { sessionManager, customTools, tools: ["-grep", "+write"] });
  assert.deepEqual(active(session), ["quiet", "read", "write"]);
  await session.navigateTree(target, { summarize: false });
  assert.deepEqual(active(session), ["custom", "read"]);
  const mcp = "mcp__local__lookup";
  const limited = await open(t, cwd, { sessionManager, tools: ["read"], customTools: [tool(mcp)] });
  assert.deepEqual(names(limited), [mcp, "read"]);
  limited.setActiveToolsByName(["read", mcp]);
  await limited.navigateTree(target, { summarize: false });
  assert.deepEqual(active(limited), ["read"]);
});
