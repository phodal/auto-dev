import assert from "node:assert/strict";
import { test } from "node:test";
import { RuntimeCredentials } from "../coding-agent/js/runtime-credentials.mjs";

function memoryStore(initial = {}) {
  const data = { ...initial };
  return {
    async read(providerId) { return data[providerId]; },
    async list() {
      return Object.entries(data).map(([providerId, credential]) => ({ providerId, type: credential.type }));
    },
    async modify(providerId, update) {
      const next = await update(data[providerId]);
      if (next) data[providerId] = next;
      return data[providerId];
    },
    async delete(providerId) { delete data[providerId]; },
    data,
  };
}

test("runtime overrides mask stored credentials without persisting", async () => {
  const storage = memoryStore({ anthropic: { type: "api_key", key: "stored-key" } });
  const credentials = new RuntimeCredentials(storage);

  credentials.setRuntimeApiKey("anthropic", "runtime-key");
  assert.deepEqual(await credentials.read("anthropic"), { type: "api_key", key: "runtime-key" });
  assert.deepEqual(await storage.read("anthropic"), { type: "api_key", key: "stored-key" });

  credentials.removeRuntimeApiKey("anthropic");
  assert.deepEqual(await credentials.read("anthropic"), { type: "api_key", key: "stored-key" });
});

test("an in-flight read keeps the runtime key selected when it started", async () => {
  const credentials = new RuntimeCredentials(memoryStore());
  credentials.setRuntimeApiKey("local", "initial");
  const read = credentials.read("local");
  credentials.removeRuntimeApiKey("local");
  assert.deepEqual(await read, { type: "api_key", key: "initial" });
  assert.equal(await credentials.read("local"), undefined);
});

test("enumeration merges overrides without exposing keys", async () => {
  const storage = memoryStore({
    anthropic: { type: "oauth", access: "access", refresh: "refresh", expires: Date.now() + 60_000 },
  });
  const credentials = new RuntimeCredentials(storage);
  credentials.setRuntimeApiKey("anthropic", "runtime-key");
  credentials.setRuntimeApiKey("openai", "other-runtime-key");

  assert.deepEqual(await credentials.list(), [
    { providerId: "anthropic", type: "api_key" },
    { providerId: "openai", type: "api_key" },
  ]);
});

test("forwards operation signals to the persistent store", async () => {
  const controller = new AbortController();
  const received = [];
  const storage = {
    read: async (_providerId, options) => {
      received.push(options?.signal);
      return undefined;
    },
    list: async (options) => {
      received.push(options?.signal);
      return [];
    },
    modify: async (_providerId, _fn, options) => {
      received.push(options?.signal);
      return undefined;
    },
    delete: async (_providerId, options) => {
      received.push(options?.signal);
    },
  };
  const credentials = new RuntimeCredentials(storage);

  await credentials.read("anthropic", { signal: controller.signal });
  await credentials.list({ signal: controller.signal });
  await credentials.modify("anthropic", async () => undefined, { signal: controller.signal });
  await credentials.delete("anthropic", { signal: controller.signal });

  assert.deepEqual(received, [controller.signal, controller.signal, controller.signal, controller.signal]);
});

test("keeps a runtime override when persistent deletion is cancelled", async () => {
  const aborted = new Error("cancelled");
  aborted.name = "AbortError";
  const storage = memoryStore({ anthropic: { type: "api_key", key: "stored-key" } });
  let deleteCalls = 0;
  const originalDelete = storage.delete.bind(storage);
  storage.delete = async (...args) => {
    deleteCalls += 1;
    if (deleteCalls === 1) throw aborted;
    return originalDelete(...args);
  };
  const credentials = new RuntimeCredentials(storage);
  credentials.setRuntimeApiKey("anthropic", "runtime-key");

  await assert.rejects(
    () => credentials.delete("anthropic", { signal: new AbortController().signal }),
    error => error === aborted,
  );
  assert.equal(deleteCalls, 1);
  assert.deepEqual(await credentials.read("anthropic"), { type: "api_key", key: "runtime-key" });
});

test("settled waits until pending modifications are written", async () => {
  const storage = memoryStore({ anthropic: { type: "api_key", key: "old" } });
  const credentials = new RuntimeCredentials(storage);
  let respond;
  const response = new Promise(resolve => { respond = resolve; });
  const modification = credentials.modify("anthropic", async () => {
    await response;
    return { type: "api_key", key: "rotated" };
  });

  let settled = false;
  const settling = credentials.settled().then(() => { settled = true; });
  await new Promise(resolve => setTimeout(resolve, 10));
  assert.equal(settled, false);

  respond();
  await settling;
  assert.deepEqual(await storage.read("anthropic"), { type: "api_key", key: "rotated" });
  await modification;
});

test("settled resolves after a pending modification fails", async () => {
  const credentials = new RuntimeCredentials(memoryStore());
  const failed = credentials.modify("anthropic", async () => {
    throw new Error("invalid_grant");
  });

  await credentials.settled();
  await assert.rejects(failed, /invalid_grant/);
});

test("delete clears both the override and persisted credential", async () => {
  const storage = memoryStore({ anthropic: { type: "api_key", key: "stored-key" } });
  const credentials = new RuntimeCredentials(storage);
  credentials.setRuntimeApiKey("anthropic", "runtime-key");

  await credentials.delete("anthropic");

  assert.equal(await credentials.read("anthropic"), undefined);
  assert.deepEqual(await credentials.list(), []);
});

test("runtime overlays stay isolated and never persist keys", async () => {
  const storage = memoryStore({ anthropic: { type: "api_key", key: "stored-key" } });
  const first = new RuntimeCredentials(storage);
  const second = new RuntimeCredentials(storage);
  first.setRuntimeApiKey("anthropic", "runtime-a");
  second.setRuntimeApiKey("anthropic", "runtime-b");
  assert.equal(first.hasRuntimeApiKey("anthropic"), true);
  assert.deepEqual(await first.read("anthropic"), { type: "api_key", key: "runtime-a" });
  assert.deepEqual(await second.read("anthropic"), { type: "api_key", key: "runtime-b" });
  assert.deepEqual(await storage.read("anthropic"), { type: "api_key", key: "stored-key" });
  first.removeRuntimeApiKey("anthropic");
  assert.deepEqual(await first.read("anthropic"), { type: "api_key", key: "stored-key" });
  assert.deepEqual(await second.read("anthropic"), { type: "api_key", key: "runtime-b" });
});
