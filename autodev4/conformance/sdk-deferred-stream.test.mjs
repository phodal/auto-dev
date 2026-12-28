import assert from "node:assert/strict";
import { test } from "node:test";
import { JsModelRuntime } from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { ModelRuntime } from "../coding-agent/js/model-runtime.mjs";

if (typeof JsModelRuntime !== "function") {
  throw new Error("Compiled Kotlin ModelRuntime is required");
}

function chatModel(provider, id) {
  return {
    id, name: id, api: "memory", provider, baseUrl: "https://chat.test/v1",
    input: ["text"], cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 },
    contextWindow: 1000, maxTokens: 32, reasoning: false,
  };
}

function imageModel(provider, id) {
  return {
    type: "image", id, name: id, api: "test-images", provider,
    baseUrl: "https://images.test/v1", input: ["text"], output: ["image"],
    cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 },
  };
}

function assistant(model, extras = {}) {
  return {
    role: "assistant", api: model.api, provider: model.provider, model: model.id,
    content: extras.content ?? [{ type: "text", text: extras.text ?? "ok" }],
    stopReason: extras.stopReason ?? "stop", timestamp: 1,
    errorMessage: extras.errorMessage,
    usage: {
      input: 0, output: 0, cacheRead: 0, cacheWrite: 0, totalTokens: 0,
      cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0, total: 0 },
    },
  };
}

function eventStream(message, events) {
  const frames = events ?? (
    message.stopReason === "error" || message.stopReason === "aborted"
      ? [{ type: "error", reason: message.stopReason, error: message }]
      : [{ type: "done", reason: message.stopReason, message }]
  );
  return {
    async *[Symbol.asyncIterator]() {
      for (const event of frames) yield event;
    },
    result: async () => message,
  };
}

async function openRuntime() {
  const runtime = await ModelRuntime.create({ modelsPath: null, allowModelNetwork: false });
  if (typeof runtime.streamDeferred !== "function") {
    throw new Error("Kotlin ModelRuntime.streamDeferred is missing");
  }
  return runtime;
}

function nativeChat(id, extras = {}) {
  return {
    id,
    auth: extras.auth ?? {
      apiKey: { name: "Key", resolve: async () => ({ auth: { apiKey: "resolved-key" }, source: "native" }) },
    },
    getModels: () => [chatModel(id, "m")],
    stream: () => { throw new Error("unused"); },
    streamSimple: () => { throw new Error("unused"); },
    ...extras.provider,
  };
}

test("streamDeferred forwards a synchronous chat stream and fetchDeferred reuses it", async () => {
  const runtime = await openRuntime();
  const seen = [];
  runtime.registerNativeProvider(nativeChat("sync-chat", {
    provider: {
      fetchDeferred: (model, handle, options) => {
        seen.push({ handle, options });
        const message = assistant(model, { text: "sync-ok" });
        return eventStream(message, [
          { type: "start", partial: message },
          { type: "done", reason: "stop", message },
        ]);
      },
    },
  }));
  const model = runtime.getModel("sync-chat", "m");
  const handle = { provider: "sync-chat", modelId: "m", api: "memory", id: "job-sync" };
  const stream = runtime.streamDeferred(model, handle, { wait: 25 });
  assert.equal(typeof stream.result, "function");
  const types = [];
  for await (const event of stream) types.push(event.type);
  const streamed = await stream.result();
  const fetched = await runtime.fetchDeferred(model, handle, { wait: 25 });
  assert.deepEqual(types, ["start", "done"]);
  assert.equal(streamed.stopReason, "stop");
  assert.equal(streamed.content[0].text, "sync-ok");
  assert.equal(fetched.content[0].text, "sync-ok");
  assert.equal(seen[0].handle.id, "job-sync");
  assert.equal(seen[0].options.wait, 25);
  assert.equal(seen[0].options.apiKey, "resolved-key");
});

test("streamDeferred awaits an asynchronous provider stream", async () => {
  const runtime = await openRuntime();
  runtime.registerNativeProvider(nativeChat("async-chat", {
    provider: {
      fetchDeferred: async (model) => eventStream(assistant(model, { text: "async-ok" })),
    },
  }));
  const model = runtime.getModel("async-chat", "m");
  const handle = { provider: "async-chat", modelId: "m", api: "memory", id: "job-async" };
  const streamed = await runtime.streamDeferred(model, handle).result();
  const fetched = await runtime.fetchDeferred(model, handle);
  assert.equal(streamed.content[0].text, "async-ok");
  assert.equal(fetched.content[0].text, "async-ok");
});

test("provider error streams stay in-band for streamDeferred and fetchDeferred", async () => {
  const runtime = await openRuntime();
  runtime.registerNativeProvider(nativeChat("fail-chat", {
    provider: {
      fetchDeferred: (model) => eventStream(assistant(model, {
        content: [], stopReason: "error", errorMessage: "deferred failed",
      })),
    },
  }));
  const model = runtime.getModel("fail-chat", "m");
  const handle = { provider: "fail-chat", modelId: "m", api: "memory", id: "job-fail" };
  const streamed = await runtime.streamDeferred(model, handle).result();
  const fetched = await runtime.fetchDeferred(model, handle);
  assert.equal(streamed.stopReason, "error");
  assert.equal(streamed.errorMessage, "deferred failed");
  assert.equal(fetched.stopReason, "error");
  assert.equal(fetched.errorMessage, "deferred failed");
});

test("setup failures become stream errors instead of thrown rejections", async () => {
  const runtime = await openRuntime();
  runtime.registerNativeProvider(nativeChat("plain-chat"));
  const model = runtime.getModel("plain-chat", "m");
  const handle = { provider: "plain-chat", modelId: "m", api: "memory", id: "job-plain" };
  const streamed = await runtime.streamDeferred(model, handle).result();
  const fetched = await runtime.fetchDeferred(model, handle);
  assert.equal(streamed.stopReason, "error");
  assert.match(streamed.errorMessage, /does not support deferred responses/);
  assert.equal(fetched.stopReason, "error");
  assert.match(fetched.errorMessage, /does not support deferred responses/);
  await assert.rejects(
    () => runtime.cancelDeferred(model, handle),
    /does not support deferred responses/,
  );
});

test("deferred requests apply auth, transform headers, and strip transformHeaders", async () => {
  const runtime = await openRuntime();
  let fetched;
  let cancelled;
  runtime.registerNativeProvider(nativeChat("auth-chat", {
    provider: {
      fetchDeferred: (model, _handle, options) => {
        fetched = options;
        return eventStream(assistant(model));
      },
      cancelDeferred: async (_model, _handle, options) => {
        cancelled = options;
      },
    },
  }));
  const model = runtime.getModel("auth-chat", "m");
  const handle = { provider: "auth-chat", modelId: "m", api: "memory", id: "job-auth" };
  await runtime.streamDeferred(model, handle, {
    wait: 10,
    headers: { "X-Fetch": "fetch" },
    authorization: "Bearer leaked",
    transformHeaders: headers => ({ ...headers, "X-Transformed": "fetch" }),
  }).result();
  await runtime.cancelDeferred(model, handle, {
    timeoutMs: 15,
    transformHeaders: headers => ({ ...headers, "X-Transformed": "cancel" }),
  });
  assert.equal(fetched.apiKey, "resolved-key");
  assert.equal(fetched.wait, 10);
  assert.equal(fetched.headers["X-Fetch"], "fetch");
  assert.equal(fetched.headers["X-Transformed"], "fetch");
  assert.equal(fetched.transformHeaders, undefined);
  assert.equal(fetched.authorization, undefined);
  assert.equal(cancelled.apiKey, "resolved-key");
  assert.equal(cancelled.timeoutMs, 15);
  assert.equal(cancelled.headers["X-Transformed"], "cancel");
  assert.equal(cancelled.transformHeaders, undefined);
});

test("aborted signals cancel deferred streams without dispatching", async () => {
  const runtime = await openRuntime();
  let dispatches = 0;
  runtime.registerNativeProvider(nativeChat("abort-chat", {
    provider: {
      fetchDeferred: (model, _handle, options) => {
        dispatches += 1;
        if (options?.signal?.aborted) {
          return eventStream(assistant(model, {
            content: [], stopReason: "aborted", errorMessage: "aborted",
          }));
        }
        return eventStream(assistant(model));
      },
      cancelDeferred: async () => {},
    },
  }));
  const model = runtime.getModel("abort-chat", "m");
  const handle = { provider: "abort-chat", modelId: "m", api: "memory", id: "job-abort" };
  const aborted = new AbortController();
  aborted.abort();
  const streamed = await runtime.streamDeferred(model, handle, { signal: aborted.signal }).result();
  const fetched = await runtime.fetchDeferred(model, handle, { signal: aborted.signal });
  assert.equal(streamed.stopReason, "aborted");
  assert.equal(fetched.stopReason, "aborted");
  assert.equal(dispatches, 0);
  await assert.rejects(() => runtime.cancelDeferred(model, handle, { signal: aborted.signal }));

  const live = new AbortController();
  runtime.registerNativeProvider(nativeChat("live-abort", {
    provider: {
      fetchDeferred: (requestModel, _handle, options) => {
        const message = assistant(requestModel, {
          content: [], stopReason: "aborted", errorMessage: "aborted",
        });
        return {
          async *[Symbol.asyncIterator]() {
            await new Promise((resolve) => {
              if (!options?.signal || options.signal.aborted) return resolve();
              options.signal.addEventListener("abort", () => resolve(), { once: true });
            });
            yield { type: "error", reason: "aborted", error: message };
          },
          result: async () => message,
        };
      },
    },
  }));
  const liveModel = runtime.getModel("live-abort", "m");
  const pending = runtime.streamDeferred(liveModel, {
    provider: "live-abort", modelId: "m", api: "memory", id: "job-live",
  }, { signal: live.signal }).result();
  live.abort();
  const cancelled = await Promise.race([
    pending,
    new Promise((_, reject) => setTimeout(() => reject(new Error("deferred abort timed out")), 2000)),
  ]);
  assert.equal(cancelled.stopReason, "aborted");
});

test("image models cannot enter deferred chat APIs", async () => {
  const runtime = await openRuntime();
  let chatDispatches = 0;
  const rejectDispatch = () => {
    chatDispatches += 1;
    throw new Error("image reached chat adapter");
  };
  runtime.registerNativeProvider({
    id: "hybrid",
    auth: {
      apiKey: {
        name: "Hybrid key",
        resolve: async ({ credential }) =>
          credential?.key ? { auth: { apiKey: credential.key }, source: "stored" } : undefined,
      },
    },
    getModels: () => [],
    getAllModels: () => [imageModel("hybrid", "shared")],
    stream: rejectDispatch,
    streamSimple: rejectDispatch,
    fetchDeferred: rejectDispatch,
    cancelDeferred: async () => rejectDispatch(),
  });
  await runtime.setRuntimeApiKey("hybrid", "sk-hybrid");
  const image = runtime.getModelOfType("image", "hybrid", "shared");
  const handle = { provider: "hybrid", modelId: image.id, api: image.api, id: "response-1" };
  const results = [
    await runtime.streamDeferred(image, handle).result(),
    await runtime.fetchDeferred(image, handle),
  ];
  for (const result of results) {
    assert.equal(result.stopReason, "error");
    assert.match(result.errorMessage, /is not a chat model/);
  }
  await assert.rejects(() => runtime.cancelDeferred(image, handle), /is not a chat model/);
  assert.equal(chatDispatches, 0);
});
