import { mkdir, mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { createEventBus } from "../../../build/pi-reference/packages/coding-agent/src/core/event-bus.ts";
import { createExtensionRuntime, loadExtensionFromFactory } from "../../../build/pi-reference/packages/coding-agent/src/core/extensions/loader.ts";
import { ExtensionRunner } from "../../../build/pi-reference/packages/coding-agent/src/core/extensions/runner.ts";
import { createAgentSession } from "../../coding-agent/js/index.mjs";
import { createExtensionResourceLoader } from "../../coding-agent/js/extensions.mjs";

const workspace = fileURLToPath(new URL("../../../build/", import.meta.url));
const model = { provider: "local", id: "demo", api: "test", contextWindow: 4096 };
const text = value => ({ type: "text", text: value });
const png = { type: "image", data: "orig", mimeType: "image/png" };
const jpeg = { type: "image", data: "new", mimeType: "image/jpeg" };
const usage = input => ({ input, output: 0, cacheRead: 0, cacheWrite: 0, totalTokens: input, cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0, total: 0 } });
const handledBash = { output: "handled", exitCode: 0, cancelled: false, truncated: false };

function own(value) {
  if (value === undefined) return { undefined: true };
  if (value === null || typeof value !== "object") return typeof value === "function" ? "function" : value;
  if (Array.isArray(value)) return value.map(own);
  return Object.fromEntries(Object.getOwnPropertyNames(value).map(key => [key, own(value[key])]));
}

async function withPi(cwd, factories, run) {
  const runtime = createExtensionRuntime(), eventBus = createEventBus(), extensions = [];
  for (const [index, factory] of factories.entries()) {
    extensions.push(await loadExtensionFromFactory(factory, cwd, eventBus, runtime, "<inline:" + (index + 1) + ">"));
  }
  const runner = new ExtensionRunner(extensions, runtime, cwd), errors = [];
  runner.onError(error => errors.push({ event: error.event, error: error.error }));
  return run(runner, errors);
}

async function withSdk(cwd, factories, run) {
  const resourceLoader = await createExtensionResourceLoader({ cwd, factories });
  const { session } = await createAgentSession({ cwd, model, resourceLoader, streamFn() { throw new Error("Unexpected model request"); } });
  try {
    await session.bindExtensions({});
    const runner = session.extensionRunner;
    if (typeof runner?.emitInput !== "function" || typeof runner.emitToolResult !== "function" || typeof runner.emitUserBash !== "function") {
      throw new Error("Production Kotlin session.extensionRunner is missing dispatch methods");
    }
    const errors = [];
    runner.onError(error => errors.push({ event: error.event, error: error.error }));
    return await run(runner, errors);
  } finally { session.dispose(); }
}

async function dispatch(side, factories, probe) {
  await mkdir(workspace, { recursive: true });
  const cwd = await mkdtemp(join(workspace, "extension-dispatch-"));
  try { return await (side === "pi" ? withPi : withSdk)(cwd, factories, probe); }
  finally { await rm(cwd, { recursive: true, force: true }); }
}

async function both(factories, probe) {
  const piFirst = await dispatch("pi", factories, probe);
  expect(await dispatch("sdk", factories, probe)).toEqual(piFirst);
  const sdkFirst = await dispatch("sdk", factories, probe);
  expect(await dispatch("pi", factories, probe)).toEqual(sdkFirst);
  expect(sdkFirst).toEqual(piFirst);
  return piFirst;
}

async function settle(runner, event) {
  try {
    const value = await runner.emitUserBash(event);
    return { ok: true, value: value?.operations ? { operations: typeof value.operations.exec } : own(value) };
  } catch (error) { return { ok: false, message: error.message }; }
}

it("chains input transform, continue and handled with images", async () => {
  const seenText = [];
  const factories = [
    api => api.on("input", async event => {
      const original = event.text; event.text = "mutated";
      return { action: "transform", text: "A:" + original, images: event.images };
    }),
    api => api.on("input", async event => {
      seenText.push(event.text);
      return event.text.includes("stop") ? { action: "handled" } : { action: "continue" };
    }),
    api => api.on("input", async event => ({ action: "transform", text: event.text + ":B", ...(event.text.includes("pic") ? { images: [jpeg] } : {}) })),
  ];
  const seen = await both(factories, async runner => {
    seenText.length = 0;
    return {
      kept: own(await runner.emitInput("hi", [png], "interactive", "steer")),
      replaced: own(await runner.emitInput("pic", [png], "rpc")),
      stopped: own(await runner.emitInput("stop", [png], "extension", "followUp")),
      seenText: [...seenText],
    };
  });
  expect(seen.seenText).toEqual(["A:hi", "A:pic", "A:stop"]);
  expect(seen.kept).toEqual({ action: "transform", text: "A:hi:B", images: [png] });
  expect(seen.replaced.images).toEqual([jpeg]);
  expect(seen.stopped).toEqual({ action: "handled" });
});

it("chains tool_result content, structured data, details, isError and usage", async () => {
  const factories = [
    api => api.on("tool_result", event => ({ content: [...event.content, text("a")] })),
    api => api.on("tool_result", event => ({ details: { seen: event.content.map(part => part.text), structured: "structuredContent" in event }, isError: true, usage: usage(3) })),
    api => api.on("tool_result", event => ({ content: [...event.content, text("c")], structuredContent: { visible: event.details.seen.length } })),
  ];
  const seen = await both(factories, async runner => {
    const original = { type: "tool_result", toolName: "echo", toolCallId: "call", input: { text: "raw" }, content: [text("raw")], details: { initial: true }, structuredContent: { visible: 2 }, isError: false, usage: usage(1) };
    const before = own(original);
    return { patched: own(await runner.emitToolResult(original)), original: own(original), before };
  });
  expect(seen.original).toEqual(seen.before);
  expect(seen.patched).toMatchObject({ content: [text("raw"), text("a"), text("c")], details: { seen: ["raw", "a"], structured: false }, structuredContent: { visible: 2 }, isError: true, usage: usage(3) });
});

it("fails closed on user_bash throw or invalid result and skips later handlers", async () => {
  const later = [];
  const factories = [
    api => api.on("user_bash", async event => {
      if (event.command === "throw") throw new Error("Routing failed");
      if (event.command === "invalid") return {};
      if (event.command === "skip") return undefined;
      if (event.command === "ops") return { operations: { exec: async () => ({ exitCode: 0 }) } };
      return { result: handledBash };
    }),
    api => api.on("user_bash", async event => { later.push(event.command); return { result: { ...handledBash, output: "later" } }; }),
  ];
  const seen = await both(factories, async (runner, errors) => {
    later.length = 0;
    const event = command => ({ type: "user_bash", command, excludeFromContext: false, cwd: "/dispatch" });
    return {
      thrown: await settle(runner, event("throw")), invalid: await settle(runner, event("invalid")),
      skipped: await settle(runner, event("skip")), ops: await settle(runner, event("ops")),
      result: await settle(runner, event("ok")), later: [...later], errors: errors.map(own),
    };
  });
  expect(seen.thrown).toEqual({ ok: false, message: "Routing failed" });
  expect(seen.invalid.ok).toBe(false);
  expect(seen.invalid.message).toMatch(/Invalid user_bash handler result/);
  expect(seen.skipped.value).toEqual({ result: { ...handledBash, output: "later" } });
  expect(seen.later).toEqual(["skip"]);
  expect(seen.ops).toEqual({ ok: true, value: { operations: "function" } });
  expect(seen.result.value).toEqual({ result: handledBash });
});
