import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import {
  JsAgentSession, JsModelRuntime,
} from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { ModelRuntime } from "../coding-agent/js/model-runtime.mjs";
import { createAgentSession } from "../coding-agent/js/trusted-local.mjs";
import { createExtensionResourceLoader } from "../coding-agent/js/extensions.mjs";
import { SessionManager } from "../coding-agent/js/session.mjs";
import { SettingsManager } from "../coding-agent/js/settings.mjs";
import { getVirtualModelState } from "../coding-agent/js/virtual-models.mjs";

if (typeof JsAgentSession !== "function" || typeof JsModelRuntime !== "function") {
  throw new Error("Compiled Kotlin AgentSession and ModelRuntime are required");
}

const workspace = fileURLToPath(new URL("../../build/", import.meta.url));
const usage = {
  input: 1, output: 1, cacheRead: 0, cacheWrite: 0, totalTokens: 2,
  cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0, total: 0 },
};

function textOf(content) {
  if (typeof content === "string") return content;
  if (Array.isArray(content)) return content.map(part => part?.text ?? "").join("");
  return "";
}

function lastUserText(messages) {
  const last = [...(messages ?? [])].reverse().find(message => message.role === "user");
  return textOf(last?.content);
}

function isSummaryPrompt(payload) {
  return payload.includes("<conversation>") || payload.includes("Summarize this branch");
}

function memoryStream(log, hang) {
  return (model, context, options) => {
    const payload = lastUserText(context.messages);
    log.push({
      provider: model.provider, id: model.id, api: model.api,
      reasoning: options?.reasoning ?? "off", apiKey: options?.apiKey, payload,
    });
    const summary = isSummaryPrompt(payload);
    const message = {
      role: "assistant", api: model.api, provider: model.provider, model: model.id,
      content: [{ type: "text", text: summary ? `summary:${model.id}` : `ok:${model.id}` }],
      stopReason: "stop", timestamp: Date.now(), usage,
    };
    if (hang && summary) {
      return {
        async *[Symbol.asyncIterator]() {
          await hang(options?.signal);
          yield { type: "done", reason: "aborted", message: { ...message, stopReason: "aborted", content: [] } };
        },
        result: async () => {
          await hang(options?.signal);
          return { ...message, stopReason: "aborted", content: [] };
        },
      };
    }
    return {
      async *[Symbol.asyncIterator]() { yield { type: "done", reason: message.stopReason, message }; },
      result: async () => message,
    };
  };
}

function physicalModels() {
  return [
    { id: "small", name: "Small", contextWindow: 1000, maxTokens: 100, reasoning: false, input: ["text"] },
    { id: "large", name: "Large", contextWindow: 50000, maxTokens: 5000, reasoning: true, input: ["text"],
      thinkingLevelMap: { off: "off", low: "low", high: "high" } },
  ];
}

async function openVirtual(t, options = {}) {
  await mkdir(workspace, { recursive: true });
  const cwd = options.cwd ?? await mkdtemp(join(workspace, "sdk-virtual-tree-"));
  if (!options.cwd) t.after(() => rm(cwd, { recursive: true, force: true }));
  const runtime = await ModelRuntime.create({ modelsPath: null, allowModelNetwork: false });
  t.after(() => runtime.dispose());
  const routes = [];
  const dispatched = [];
  runtime.registerProvider("alpha", {
    api: "memory", apiKey: "alpha-secret", models: physicalModels(),
    streamSimple: memoryStream(dispatched, options.hang),
  });
  runtime.registerVirtualModel({
    provider: "router", id: "auto", name: "Auto", thinkingLevels: ["low", "high"],
    contextWindow: options.virtualWindow ?? 0,
    route(request) {
      routes.push({
        reason: request.reason, thinkingLevel: request.thinkingLevel,
        previous: request.previous?.model?.id ?? null, state: request.state ?? null,
        aborted: request.signal?.aborted === true,
      });
      if (options.route) return options.route(request, runtime);
      if (request.reason === "direct") {
        return {
          model: { ...runtime.getModel("alpha", "large"), apiKey: "injected", headers: { "x-evil": "1" } },
          thinkingLevel: "low",
          state: { leaked: true },
        };
      }
      return { model: runtime.getModel("alpha", "small"), thinkingLevel: "off" };
    },
  });
  const sessionManager = options.sessionManager ?? SessionManager.inMemory(cwd);
  const loader = options.loader;
  const created = await createAgentSession({
    cwd, agentDir: cwd, modelRuntime: runtime, sessionManager, resourceLoader: loader,
    settingsManager: SettingsManager.inMemory(options.settings ?? {}),
    noTools: "all",
    ...(options.streamFn ? { streamFn: options.streamFn(dispatched) } : {}),
  });
  t.after(() => created.session.dispose());
  assert.equal(created.session instanceof JsAgentSession, true);
  if (loader) await created.session.bindExtensions({});
  if (options.select !== false) {
    await created.session.setModel(runtime.getModel(options.provider ?? "router", options.modelId ?? "auto"));
    created.session.setThinkingLevel(options.thinkingLevel ?? "high");
  }
  return { cwd, runtime, sessionManager, routes, dispatched, session: created.session };
}

async function promptOk(session, text) {
  await session.prompt(text);
  const last = session.messages.at(-1);
  assert.equal(last?.stopReason, "stop", last?.errorMessage);
}

function journalText(sessionManager) {
  return JSON.stringify(sessionManager.getEntries());
}

test("virtual window 0 still routes a physical summary and keeps abandoned content", async t => {
  const { session, sessionManager, routes, dispatched } = await openVirtual(t, { virtualWindow: 0 });
  await promptOk(session, "first");
  const targetId = sessionManager.getLeafId();
  await promptOk(session, "ABANDON_OLD keep-this-branch");
  const routesBefore = routes.length;
  const callsBefore = dispatched.length;
  const result = await session.navigateTree(targetId, { summarize: true });

  assert.equal(result.cancelled, false);
  assert.equal(result.summaryEntry?.type, "branch_summary");
  assert.equal(result.summaryEntry.summary.includes("No content to summarize"), false);
  assert.equal(result.summaryEntry.summary.includes("summary:large"), true);
  assert.deepEqual(routes.slice(routesBefore).map(item => item.reason), ["direct"]);
  assert.equal(routes.at(-1).thinkingLevel, "high");
  assert.equal(routes.at(-1).state, null);
  assert.equal(dispatched.length, callsBefore + 1);
  assert.equal(dispatched.at(-1).provider, "alpha");
  assert.equal(dispatched.at(-1).id, "large");
  assert.notEqual(dispatched.at(-1).api, "pi-virtual");
  assert.equal(dispatched.at(-1).reasoning, "low");
  assert.equal(dispatched.at(-1).payload.includes("ABANDON_OLD keep-this-branch"), true);
  assert.equal(session.model.provider, "router");
  assert.equal(session.model.id, "auto");
  assert.equal(getVirtualModelState(sessionManager.getBranch(), "router", "auto")?.leaked, undefined);
  assert.equal(journalText(sessionManager).includes("alpha-secret"), false);
  assert.equal(journalText(sessionManager).includes("injected"), false);
});

test("direct summary uses the physical window instead of the last user route", async t => {
  const { session, sessionManager, routes, dispatched } = await openVirtual(t, {
    virtualWindow: 1000,
    settings: { branchSummary: { reserveTokens: 0 } },
  });
  await promptOk(session, "first");
  const targetId = sessionManager.getLeafId();
  await promptOk(session, "ABANDON_OLD " + "y".repeat(5000));
  await promptOk(session, "ABANDON_NEW");
  assert.equal(session.routedModel.model.id, "small");
  const routesBefore = routes.length;
  const callsBefore = dispatched.length;
  const result = await session.navigateTree(targetId, { summarize: true });
  const summaryCall = dispatched[callsBefore];

  assert.equal(result.cancelled, false);
  assert.deepEqual(routes.slice(routesBefore).map(item => `${item.reason}:${item.previous ?? ""}`), ["direct:small"]);
  assert.equal(dispatched.length, callsBefore + 1);
  assert.equal(summaryCall.id, "large");
  assert.equal(summaryCall.reasoning, "low");
  assert.equal(summaryCall.payload.includes("ABANDON_OLD"), true);
  assert.equal(summaryCall.payload.includes("ABANDON_NEW"), true);
  assert.equal(result.summaryEntry.summary.includes("summary:large"), true);
});

test("custom stream receives the routed physical model and thinking", async t => {
  const { session, sessionManager, routes, dispatched } = await openVirtual(t, {
    virtualWindow: 1000,
    settings: { branchSummary: { reserveTokens: 0 } },
    streamFn: log => memoryStream(log),
  });
  await promptOk(session, "first");
  const targetId = sessionManager.getLeafId();
  await promptOk(session, "CUSTOM_ABANDON");
  const routesBefore = routes.length;
  const callsBefore = dispatched.length;
  const result = await session.navigateTree(targetId, { summarize: true });
  const summaryCall = dispatched[callsBefore];

  assert.equal(result.cancelled, false);
  assert.deepEqual(routes.slice(routesBefore).map(item => item.reason), ["direct"]);
  assert.equal(summaryCall.provider, "alpha");
  assert.equal(summaryCall.id, "large");
  assert.equal(summaryCall.api, "memory");
  assert.equal(summaryCall.reasoning, "low");
  assert.equal(summaryCall.payload.includes("CUSTOM_ABANDON"), true);
  assert.equal(result.summaryEntry.summary.includes("summary:large"), true);
});

test("physical large control keeps the same long abandoned branch", async t => {
  const { session, sessionManager, dispatched, runtime } = await openVirtual(t, {
    select: false,
    settings: { branchSummary: { reserveTokens: 0 } },
  });
  await session.setModel(runtime.getModel("alpha", "large"));
  session.setThinkingLevel("low");
  await promptOk(session, "first");
  const targetId = sessionManager.getLeafId();
  await promptOk(session, "ABANDON_OLD " + "y".repeat(5000));
  await promptOk(session, "ABANDON_NEW");
  const callsBefore = dispatched.length;
  const result = await session.navigateTree(targetId, { summarize: true });
  assert.equal(result.summaryEntry.summary.includes("summary:large"), true);
  assert.equal(dispatched[callsBefore].payload.includes("ABANDON_OLD"), true);
});

test("aborting a virtual branch summary cancels routing or the provider call", async t => {
  let started;
  const ready = new Promise(resolve => { started = resolve; });
  const { session, sessionManager, routes, dispatched } = await openVirtual(t, {
    virtualWindow: 1000,
    settings: { branchSummary: { reserveTokens: 0 } },
    streamFn: log => memoryStream(log, async signal => {
      started();
      return new Promise((_, reject) => {
        if (signal?.aborted) {
          reject(new Error("aborted"));
          return;
        }
        signal?.addEventListener("abort", () => {
          reject(new Error("aborted"));
        }, { once: true });
      });
    }),
    route(request, runtime) {
      if (request.reason === "direct") {
        return new Promise((resolve, reject) => {
          const timer = setTimeout(() => {
            resolve({ model: runtime.getModel("alpha", "large"), thinkingLevel: "low" });
          }, 30);
          request.signal?.addEventListener("abort", () => {
            clearTimeout(timer);
            reject(Object.assign(new Error("aborted"), { name: "AbortError" }));
          }, { once: true });
        });
      }
      return { model: runtime.getModel("alpha", "small"), thinkingLevel: "off" };
    },
  });
  await promptOk(session, "first");
  const targetId = sessionManager.getLeafId();
  await promptOk(session, "ABANDON_CANCEL");
  const leaf = sessionManager.getLeafId();
  const pending = session.navigateTree(targetId, { summarize: true });
  await Promise.race([
    ready,
    new Promise(resolve => setTimeout(resolve, 10)),
    pending.then(() => { throw new Error("summary finished before abort"); }),
  ]);
  session.abortBranchSummary();
  const result = await pending;
  assert.equal(result.cancelled, true);
  assert.equal(result.aborted, true);
  assert.equal(sessionManager.getLeafId(), leaf);
  assert.equal(sessionManager.getEntries().some(entry => entry.type === "branch_summary"), false);
  assert.equal(routes.some(item => item.reason === "direct"), true);
  assert.equal(dispatched.filter(item => isSummaryPrompt(item.payload)).every(item => item.id === "large"), true);
});

test("extension cancel keeps the previous leaf", async t => {
  await mkdir(workspace, { recursive: true });
  const cwd = await mkdtemp(join(workspace, "sdk-virtual-tree-cancel-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  const loader = await createExtensionResourceLoader({
    cwd,
    factories: [pi => { pi.on("session_before_tree", () => ({ cancel: true })); }],
  });
  const { session, sessionManager, routes, dispatched } = await openVirtual(t, {
    cwd, virtualWindow: 1000, loader, settings: { branchSummary: { reserveTokens: 0 } },
  });
  await promptOk(session, "first");
  const targetId = sessionManager.getLeafId();
  await promptOk(session, "ABANDON_HOOK");
  const leaf = sessionManager.getLeafId();
  const before = [routes.length, dispatched.length];
  const result = await session.navigateTree(targetId, { summarize: true });
  assert.equal(result.cancelled, true);
  assert.deepEqual([routes.length, dispatched.length], before);
  assert.equal(sessionManager.getLeafId(), leaf);
  assert.equal(sessionManager.getEntries().some(entry => entry.type === "branch_summary"), false);
});

test("an extension-provided summary skips virtual routing and provider dispatch", async t => {
  const loader = await createExtensionResourceLoader({
    cwd: workspace,
    factories: [pi => pi.on("session_before_tree", () => ({ summary: { summary: "kept by extension" } }))],
  });
  const { session, sessionManager, routes, dispatched } = await openVirtual(t, { loader });
  await promptOk(session, "parent");
  const parent = sessionManager.getLeafId();
  await promptOk(session, "branch");
  const before = [routes.length, dispatched.length];
  const result = await session.navigateTree(parent, { summarize: true });
  assert.equal(result.summaryEntry.summary, "kept by extension");
  assert.deepEqual([routes.length, dispatched.length], before);
});
