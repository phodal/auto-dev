import { test } from "node:test";
import assert from "node:assert/strict";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { createAgentSession, SessionManager } from "../coding-agent/js/index.mjs";
import { createExtensionResourceLoader } from "../coding-agent/js/extensions.mjs";
import { ModelRuntime } from "../coding-agent/js/model-runtime.mjs";
import { createAgentSessionFromServices, createAgentSessionServices } from "../coding-agent/js/runtime.mjs";
import {
  JsAgentSession, JsModelRuntime,
} from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

if (typeof JsAgentSession !== "function" || typeof JsModelRuntime !== "function") {
  throw new Error("Compiled Kotlin AgentSession and ModelRuntime are required");
}

const cwd = process.cwd();
const catalogRoot = fileURLToPath(new URL("../../build/generation-release-tests", import.meta.url));

function catalogCase() {
  mkdirSync(catalogRoot, { recursive: true });
  return mkdtempSync(join(catalogRoot, "case-"));
}

function streamOf(prefix) {
  return (selected, context) => {
    const input = context.messages.findLast(message => message.role === "user")?.content;
    const text = typeof input === "string" ? input : input?.[0]?.text ?? "";
    const message = {
      role: "assistant", api: selected.api, provider: selected.provider, model: selected.id,
      timestamp: Date.now(), stopReason: "stop", content: [{ type: "text", text: prefix + text }],
    };
    return {
      async *[Symbol.asyncIterator]() { yield { type: "done", reason: "stop", message }; },
      async result() { return message; },
    };
  };
}

function physical(provider, id = "echo") {
  return { id, name: id, provider, api: "memory", contextWindow: 16000, input: ["text"] };
}

function registerPhysical(pi, provider, prefix, id = "echo") {
  pi.registerProvider(provider, {
    api: "memory", apiKey: "lease-key", models: [physical(provider, id)], streamSimple: streamOf(prefix),
  });
}

function registerVirtual(pi, provider, id, targetProvider, targetId) {
  pi.registerVirtualModel({
    provider, id, name: id,
    route() {
      return { model: { provider: targetProvider, id: targetId }, thinkingLevel: "off" };
    },
  });
}

async function open(t, factories, options = {}) {
  const loader = await createExtensionResourceLoader({ cwd, factories });
  t.after(() => loader.dispose());
  const created = await createAgentSession({
    cwd, resourceLoader: loader, sessionManager: SessionManager.inMemory(cwd), ...options,
  });
  t.after(() => created.session.dispose());
  return { loader, ...created };
}

async function ask(session, text) {
  await session.prompt(text);
  const last = session.messages.at(-1);
  assert.equal(last.stopReason, "stop", last.errorMessage);
  return last.content[0].text;
}

function catalogIds(runtime) {
  return runtime.getModels().map(model => `${model.provider}/${model.id}`).sort();
}

test("bare reload reselects a remaining registered model and does not keep a retired transport", async t => {
  let generation = 0;
  const { session } = await open(t, [pi => {
    const current = ++generation;
    registerPhysical(pi, current === 1 ? "old" : "next", `g${current}:`);
  }]);
  assert.equal(session.model.provider, "old");
  await session.reload();
  assert.equal(session.model.provider, "next");
  assert.equal(session.model.id, "echo");
  assert.equal(await ask(session, "after"), "g2:after");
});

test("bare reload with no remaining model fails closed instead of using a default transport", async t => {
  let generation = 0;
  const { session } = await open(t, [pi => {
    if (++generation === 1) registerPhysical(pi, "old", "old:");
  }]);
  await session.reload();
  assert.equal(session.model ?? null, null);
  await assert.rejects(() => session.prompt("gone"), /No model selected|no longer registered/);
});

test("injected runtime reload drops retired virtual routes and recovers selection", async t => {
  const runtime = await ModelRuntime.create({ modelsPath: null, allowModelNetwork: false });
  t.after(() => runtime.dispose());
  runtime.registerProvider("host", {
    api: "memory", apiKey: "lease-key", models: [physical("host")], streamSimple: streamOf("host:"),
  });
  let generation = 0;
  const { session } = await open(t, [pi => {
    if (++generation === 1) {
      registerPhysical(pi, "host", "host:");
      registerVirtual(pi, "router", "auto", "host", "echo");
    } else registerPhysical(pi, "host", "host:");
  }], { modelRuntime: runtime });
  await session.setModel(runtime.getModel("router", "auto"));
  assert.equal(await ask(session, "one"), "host:one");
  await session.reload();
  assert.equal(runtime.getModel("router", "auto"), undefined);
  assert.notEqual(session.model?.provider, "router");
  assert.equal(await ask(session, "two"), "host:two");
});

test("injected runtime reload removes a retired physical provider and keeps host models", async t => {
  const runtime = await ModelRuntime.create({ modelsPath: null, allowModelNetwork: false });
  t.after(() => runtime.dispose());
  runtime.registerProvider("host", {
    api: "memory", apiKey: "lease-key", models: [physical("host")], streamSimple: streamOf("host:"),
  });
  let generation = 0;
  const { session } = await open(t, [pi => {
    registerPhysical(pi, "host", "host:");
    if (++generation === 1) registerPhysical(pi, "gone", "gone:");
  }], { modelRuntime: runtime, model: physical("host") });
  assert.equal(runtime.getModel("gone", "echo").id, "echo");
  await session.reload();
  assert.equal(runtime.getModel("gone", "echo"), undefined);
  assert.equal(runtime.getModel("host", "echo").id, "echo");
  await assert.rejects(() => session.setModel(physical("gone")), /API key|not registered|Unknown|No /);
  assert.equal(await ask(session, "kept"), "host:kept");
});

test("same-host overlapping sessions do not destroy each other or the host catalog", async t => {
  const runtime = await ModelRuntime.create({ modelsPath: null, allowModelNetwork: false });
  t.after(() => runtime.dispose());
  runtime.registerProvider("host", {
    api: "memory", apiKey: "lease-key", models: [physical("host")], streamSimple: streamOf("host:"),
  });
  const left = await open(t, [pi => registerPhysical(pi, "shared", "a:")], {
    modelRuntime: runtime, model: physical("host"),
  });
  const right = await open(t, [pi => registerPhysical(pi, "shared", "b:")], {
    modelRuntime: runtime, model: physical("host"),
  });
  await right.session.setModel(runtime.getModel("shared", "echo"));
  assert.equal(await ask(right.session, "b"), "b:b");
  left.session.dispose();
  await left.loader.dispose();
  assert.equal(runtime.getModel("host", "echo").id, "echo");
  assert.equal(runtime.getModel("shared", "echo").id, "echo");
  assert.equal(await ask(right.session, "still"), "b:still");
  right.session.dispose();
  await right.loader.dispose();
  assert.equal(runtime.getModel("shared", "echo"), undefined);
  assert.deepEqual(catalogIds(runtime), ["host/echo"]);
});

test("loader disposal releases registrations applied during service prebinding", async t => {
  const services = await createAgentSessionServices({
    cwd,
    agentDir: cwd,
    resourceLoaderOptions: {
      extensionFactories: [pi => registerPhysical(pi, "prebind", "pre:")],
    },
  });
  t.after(() => services.modelRuntime.dispose());
  assert.equal(services.modelRuntime.getModel("prebind", "echo").id, "echo");
  const { session } = await createAgentSessionFromServices({
    services, sessionManager: SessionManager.inMemory(cwd),
  });
  assert.equal(await ask(session, "ok"), "pre:ok");
  session.dispose();
  await services.resourceLoader.dispose();
  assert.equal(services.modelRuntime.getModel("prebind", "echo"), undefined);
});

test("an explicit model survives an unrelated extension catalog, reload and prompt", async t => {
  const model = physical("explicit");
  let fresh = true;
  const { session } = await open(t, [pi => {
    if (fresh) registerPhysical(pi, "unrelated", "extension:");
    fresh = false;
  }], { model, streamFn: streamOf("explicit:") });
  assert.equal(await ask(session, "before"), "explicit:before");
  await session.reload();
  assert.equal(session.model.provider, "explicit");
  assert.equal(await ask(session, "after"), "explicit:after");
});

test("model_select cannot mutate live options or inspect host auth headers", async t => {
  const model = { ...physical("host"), headers: { authorization: "fixture" } };
  const selected = { ...physical("other"), apiKey: "fixture", headers: { "x-token": "fixture" } };
  let event;
  const { session } = await open(t, [pi => {
    pi.on("model_select", e => {
      event = e;
      e.model.input.push("image");
      e.previousModel.name = "mutated";
    });
  }], { model, streamFn: streamOf("explicit:") });
  await session.setModel(selected);
  assert.ok(event);
  assert.equal(event.model.headers, undefined);
  assert.equal(event.model.apiKey, undefined);
  assert.equal(event.previousModel.headers, undefined);
  assert.equal(model.name, "echo");
  assert.deepEqual(session.model.input, ["text"]);
});

test("a registered extension router sees isolated models for both previous and failed attempts", async t => {
  const runtime = await ModelRuntime.create();
  t.after(() => runtime.dispose());
  const host = { ...physical("host"), headers: { "X-Token": "fixture" } };
  runtime.registerProvider("host", { api: "memory", models: [host], streamSimple: streamOf("") });
  let seen;
  await open(t, [pi => pi.registerVirtualModel({
    provider: "router", id: "auto", name: "Auto",
    route(request) {
      seen = request;
      request.previous.model.input.push("image");
      request.messages[0].content = "mutated";
      return { model: request.previous.model, thinkingLevel: "off" };
    },
  })], { modelRuntime: runtime });
  const previous = {
    role: "assistant", api: "memory", provider: "host", model: host.id, timestamp: 1,
    content: [{ type: "text", text: "ok" }], stopReason: "stop",
  };
  const messages = [{ role: "user", content: "hello", timestamp: 0 }, previous];
  const result = await runtime.resolveModel(runtime.getModel("router", "auto"), messages, {
    reason: "retry", thinkingLevel: "off", failed: { ...previous, stopReason: "error" },
    apiKey: "not-a-router-option", headers: { authorization: "fixture" },
  });
  assert.equal(seen.previous.model.headers, undefined);
  assert.equal(seen.failed.model.headers, undefined);
  assert.equal(seen.apiKey, undefined);
  assert.equal(seen.headers, undefined);
  assert.equal(messages[0].content, "hello");
  assert.deepEqual(runtime.getModel("host", host.id).input, ["text"]);
  assert.equal(result.model.headers["X-Token"], "fixture");
});

test("catalog-only modelsPath provider is restored after extension unregister and dispose", async t => {
  const dir = catalogCase();
  t.after(() => rmSync(dir, { recursive: true, force: true }));
  const modelsPath = join(dir, "models.json");
  writeFileSync(modelsPath, JSON.stringify({
    providers: {
      catalog: {
        api: "memory", apiKey: "lease-key", baseUrl: "https://catalog.test/v1",
        models: [{ id: "dir-model", name: "dir-model", api: "memory", contextWindow: 16000, input: ["text"] }],
      },
    },
  }));
  const runtime = await ModelRuntime.create({ modelsPath, allowModelNetwork: false });
  t.after(() => runtime.dispose());
  assert.equal(runtime.getModel("catalog", "dir-model").id, "dir-model");
  let api;
  const { session, loader } = await open(t, [pi => {
    api = pi;
    registerPhysical(pi, "catalog", "ext:");
  }], { modelRuntime: runtime, model: physical("catalog") });
  assert.equal(runtime.getModel("catalog", "echo").id, "echo");
  assert.equal(runtime.getModel("catalog", "dir-model"), undefined);
  api.unregisterProvider("catalog");
  assert.equal(runtime.getModel("catalog", "dir-model").id, "dir-model");
  assert.equal(runtime.getModel("catalog", "echo"), undefined);
  registerPhysical(api, "catalog", "ext:");
  session.dispose();
  await loader.dispose();
  assert.equal(runtime.getModel("catalog", "dir-model").id, "dir-model");
  assert.equal(runtime.getModel("catalog", "echo"), undefined);
});

test("host rewrite after a generation release is kept when the next generation releases", async t => {
  const runtime = await ModelRuntime.create({ modelsPath: null, allowModelNetwork: false });
  t.after(() => runtime.dispose());
  runtime.registerProvider("host", {
    api: "memory", apiKey: "lease-key", models: [physical("host")], streamSimple: streamOf("host:"),
  });
  const first = await open(t, [pi => registerPhysical(pi, "host", "g1:", "overlay")], {
    modelRuntime: runtime, model: physical("host"),
  });
  first.session.dispose();
  await first.loader.dispose();
  assert.equal(runtime.getModel("host", "echo").id, "echo");
  runtime.registerProvider("host", {
    api: "memory", apiKey: "lease-key", models: [physical("host", "rewritten")], streamSimple: streamOf("host2:"),
  });
  const second = await open(t, [pi => registerPhysical(pi, "host", "g2:", "overlay2")], {
    modelRuntime: runtime, model: physical("host", "rewritten"),
  });
  second.session.dispose();
  await second.loader.dispose();
  assert.equal(runtime.getModel("host", "rewritten").id, "rewritten");
  assert.equal(runtime.getModel("host", "echo"), undefined);
  assert.equal(runtime.getModel("host", "overlay2"), undefined);
});
