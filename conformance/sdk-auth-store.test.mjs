import assert from "node:assert/strict";
import { test } from "node:test";
import { AuthStorage } from "../coding-agent/js/auth-storage.mjs";
import { ConfigValues } from "../coding-agent/js/config-values.mjs";

if (typeof AuthStorage?.inMemory !== "function" || typeof AuthStorage?.fromStorage !== "function") {
  throw new Error("Compiled Kotlin AuthStorage is required");
}

function values(host) {
  return new ConfigValues(host);
}

function memoryBackend(initial) {
  let raw = initial;
  const locks = { sync: 0, async: 0 };
  return {
    locks,
    current() { return raw; },
    replace(next) { raw = next; },
    withLock(fn) {
      locks.sync += 1;
      const outcome = fn(raw);
      if (outcome.next !== undefined) raw = outcome.next;
      return outcome.result;
    },
    async withLockAsync(fn, options) {
      locks.async += 1;
      options?.signal?.throwIfAborted();
      const outcome = await fn(raw);
      options?.signal?.throwIfAborted();
      if (outcome.next !== undefined) raw = outcome.next;
      return outcome.result;
    },
  };
}

function delay(ms = 0) {
  return new Promise(resolve => setTimeout(resolve, ms));
}

test("in-memory storage reads, updates, and deletes credentials", async () => {
  const storage = AuthStorage.inMemory({ anthropic: { type: "api_key", key: "initial" } });
  assert.deepEqual(await storage.read("anthropic"), { type: "api_key", key: "initial" });
  await storage.modify("anthropic", async () => ({ type: "api_key", key: "updated" }));
  assert.deepEqual(await storage.read("anthropic"), { type: "api_key", key: "updated" });
  await storage.delete("anthropic");
  assert.deepEqual(await storage.list(), []);
});

test("returns OAuth credentials unchanged", async () => {
  const credential = {
    type: "oauth",
    access: "access-token",
    refresh: "refresh-token",
    expires: 1_700_000_000_000,
  };
  const storage = AuthStorage.inMemory({ anthropic: credential });
  assert.deepEqual(await storage.read("anthropic"), credential);
});

test("resolves injected environment templates and keeps scoped env inspectable", async () => {
  const configValues = values({
    environment: name => (name === "TEST_AUTH_STORE_KEY" ? "environment-key" : undefined),
  });
  const storage = AuthStorage.inMemory({
    anthropic: { type: "api_key", key: "$TEST_AUTH_STORE_KEY" },
    scoped: {
      type: "api_key",
      key: "$SCOPED_KEY",
      env: { SCOPED_KEY: "scoped-value", REGION: "test-region" },
    },
  }, configValues);

  assert.deepEqual(await storage.read("anthropic"), { type: "api_key", key: "environment-key" });
  assert.deepEqual(await storage.read("scoped"), {
    type: "api_key",
    key: "scoped-value",
    env: { SCOPED_KEY: "scoped-value", REGION: "test-region" },
  });
});

test("default config values do not read host environment and leave templates unresolved", async () => {
  const storage = AuthStorage.inMemory({
    anthropic: { type: "api_key", key: "$TEST_AUTH_STORE_UNBOUND" },
  });
  assert.deepEqual(await storage.read("anthropic"), { type: "api_key", key: undefined });
});

test("resolves command-backed keys only through injected execute and skips commands while listing", async () => {
  const seen = [];
  const configValues = values({
    execute(command) {
      seen.push(command);
      return command === "printf 'command-key'" ? "command-key" : undefined;
    },
  });
  const storage = AuthStorage.inMemory({
    anthropic: { type: "api_key", key: "!printf 'command-key'" },
  }, configValues);

  assert.deepEqual(await storage.list(), [{ providerId: "anthropic", type: "api_key" }]);
  assert.deepEqual(seen, []);
  assert.deepEqual(await storage.read("anthropic"), { type: "api_key", key: "command-key" });
  assert.deepEqual(seen, ["printf 'command-key'"]);
});

test("runs a command-backed key again after it is saved", async () => {
  let runs = 0;
  let value;
  const configValues = values({
    execute() {
      runs += 1;
      return value;
    },
  });
  const credential = { type: "api_key", key: "!auth-store-command" };
  const storage = AuthStorage.inMemory({ anthropic: credential }, configValues);

  assert.deepEqual(await storage.read("anthropic"), { type: "api_key", key: undefined });
  value = "command-key";
  assert.deepEqual(await storage.read("anthropic"), { type: "api_key", key: undefined });
  assert.equal(runs, 1);

  await storage.modify("anthropic", async () => credential);
  assert.deepEqual(await storage.read("anthropic"), { type: "api_key", key: "command-key" });
  assert.equal(runs, 2);
});

test("modify callback sees the stored unresolved key and does not persist the resolved value", async () => {
  const configValues = values({
    environment: name => (name === "TEST_AUTH_STORE_KEY" ? "resolved-key" : undefined),
  });
  const backend = memoryBackend(JSON.stringify({
    anthropic: { type: "api_key", key: "$TEST_AUTH_STORE_KEY" },
  }));
  const storage = AuthStorage.fromStorage(backend, configValues);

  assert.deepEqual(await storage.read("anthropic"), { type: "api_key", key: "resolved-key" });
  await storage.modify("anthropic", async current => {
    assert.equal(current.key, "$TEST_AUTH_STORE_KEY");
    return current;
  });
  assert.deepEqual(JSON.parse(backend.current()), {
    anthropic: { type: "api_key", key: "$TEST_AUTH_STORE_KEY" },
  });
});

test("modify with undefined leaves the current credential unchanged", async () => {
  const storage = AuthStorage.inMemory({ anthropic: { type: "api_key", key: "stored" } });
  assert.deepEqual(await storage.modify("anthropic", async () => undefined), { type: "api_key", key: "stored" });
  assert.deepEqual(await storage.read("anthropic"), { type: "api_key", key: "stored" });
});

test("modify preserves unrelated credentials already present in storage", async () => {
  const backend = memoryBackend(JSON.stringify({ anthropic: { type: "api_key", key: "old" } }));
  const storage = AuthStorage.fromStorage(backend);
  backend.replace(JSON.stringify({
    anthropic: { type: "api_key", key: "old" },
    openai: { type: "api_key", key: "external" },
  }));

  await storage.modify("anthropic", async () => ({ type: "api_key", key: "new" }));
  assert.deepEqual(JSON.parse(backend.current()), {
    anthropic: { type: "api_key", key: "new" },
    openai: { type: "api_key", key: "external" },
  });
});

test("delete removes one credential while preserving others", async () => {
  const backend = memoryBackend(JSON.stringify({
    anthropic: { type: "api_key", key: "anthropic-key" },
    openai: { type: "api_key", key: "openai-key" },
  }));
  const storage = AuthStorage.fromStorage(backend);
  backend.replace(JSON.stringify({
    anthropic: { type: "api_key", key: "anthropic-key" },
    openai: { type: "api_key", key: "openai-key" },
    google: { type: "api_key", key: "external-key" },
  }));

  await storage.delete("anthropic");
  assert.deepEqual(await storage.list(), [
    { providerId: "openai", type: "api_key" },
    { providerId: "google", type: "api_key" },
  ]);
  assert.equal(await storage.read("anthropic"), undefined);
  assert.deepEqual(await storage.read("openai"), { type: "api_key", key: "openai-key" });
  assert.deepEqual(await storage.read("google"), { type: "api_key", key: "external-key" });
});

test("fromStorage reload keeps the last valid snapshot when the backend text is invalid", async () => {
  const backend = memoryBackend(JSON.stringify({ anthropic: { type: "api_key", key: "stored" } }));
  const storage = AuthStorage.fromStorage(backend);
  backend.replace("{invalid-json");
  storage.reload();
  assert.deepEqual(await storage.read("anthropic"), { type: "api_key", key: "stored" });
});

test("does not overwrite malformed auth text", async () => {
  const backend = memoryBackend(JSON.stringify({ anthropic: { type: "api_key", key: "stored" } }));
  const storage = AuthStorage.fromStorage(backend);
  backend.replace("{invalid-json");
  await assert.rejects(() => storage.modify("openai", async () => ({ type: "api_key", key: "new" })));
  assert.equal(backend.current(), "{invalid-json");
});

test("strips a leading BOM when parsing backend text", async () => {
  const backend = memoryBackend("\uFEFF" + JSON.stringify({ anthropic: { type: "api_key", key: "bom-key" } }));
  const storage = AuthStorage.fromStorage(backend);
  assert.deepEqual(await storage.read("anthropic"), { type: "api_key", key: "bom-key" });
});

test("does not write after lock acquisition failure and recovers on retry", async () => {
  const backend = memoryBackend(JSON.stringify({ anthropic: { type: "api_key", key: "stored" } }));
  const original = backend.withLockAsync.bind(backend);
  let failNext = true;
  backend.withLockAsync = async (fn, options) => {
    if (failNext) {
      failNext = false;
      throw new Error("lock unavailable");
    }
    return original(fn, options);
  };
  const storage = AuthStorage.fromStorage(backend);

  await assert.rejects(
    () => storage.modify("openai", async () => ({ type: "api_key", key: "new" })),
    error => error.message === "lock unavailable",
  );
  assert.deepEqual(JSON.parse(backend.current()), {
    anthropic: { type: "api_key", key: "stored" },
  });

  await storage.modify("openai", async () => ({ type: "api_key", key: "new" }));
  assert.deepEqual(JSON.parse(backend.current()), {
    anthropic: { type: "api_key", key: "stored" },
    openai: { type: "api_key", key: "new" },
  });
});

test("serializes in-memory mutations across providers", async () => {
  const storage = AuthStorage.inMemory();
  let markStarted;
  let finish;
  const started = new Promise(resolve => { markStarted = resolve; });
  const blocked = new Promise(resolve => { finish = resolve; });
  const first = storage.modify("anthropic", async () => {
    markStarted();
    await blocked;
    return { type: "api_key", key: "anthropic-key" };
  });
  await started;
  let secondStarted = false;
  const second = storage.modify("openai", async () => {
    secondStarted = true;
    return { type: "api_key", key: "openai-key" };
  });
  await delay();
  assert.equal(secondStarted, false);

  finish();
  await Promise.all([first, second]);
  assert.deepEqual(await storage.read("anthropic"), { type: "api_key", key: "anthropic-key" });
  assert.deepEqual(await storage.read("openai"), { type: "api_key", key: "openai-key" });
});

test("cancels a queued in-memory mutation without running it later", async () => {
  const storage = AuthStorage.inMemory();
  let markStarted;
  let finish;
  const started = new Promise(resolve => { markStarted = resolve; });
  const blocked = new Promise(resolve => { finish = resolve; });
  const first = storage.modify("anthropic", async () => {
    markStarted();
    await blocked;
    return { type: "api_key", key: "anthropic-key" };
  });
  await started;
  const controller = new AbortController();
  let secondStarted = false;
  const second = storage.modify("openai", async () => {
    secondStarted = true;
    return { type: "api_key", key: "openai-key" };
  }, { signal: controller.signal });

  controller.abort();
  await assert.rejects(second, error => error.name === "AbortError");
  assert.equal(secondStarted, false);
  finish();
  await first;
  await delay();
  assert.equal(secondStarted, false);
  assert.equal(await storage.read("openai"), undefined);
});

test("preserves the stored credential after cancelling an active refresh mutation", async () => {
  const previous = {
    type: "oauth",
    access: "expired",
    refresh: "refresh-token",
    expires: 0,
  };
  const storage = AuthStorage.inMemory({ oauth: previous });
  const controller = new AbortController();
  let markStarted;
  let finish;
  const started = new Promise(resolve => { markStarted = resolve; });
  const blocked = new Promise(resolve => { finish = resolve; });
  const pending = storage.modify(
    "oauth",
    async () => {
      markStarted();
      await blocked;
      return { ...previous, access: "refreshed", expires: 1_700_000_000_000 };
    },
    { signal: controller.signal },
  );

  await started;
  controller.abort();
  await assert.rejects(pending, error => error.name === "AbortError");
  let competingStarted = false;
  const competing = storage.modify("other", async () => {
    competingStarted = true;
    return { type: "api_key", key: "other" };
  });
  await delay();
  assert.equal(competingStarted, false);

  finish();
  await competing;
  assert.equal(competingStarted, true);
  assert.deepEqual(await storage.read("oauth"), previous);
});

test("pre-aborted reads reject without resolving credentials", async () => {
  const storage = AuthStorage.inMemory({ anthropic: { type: "api_key", key: "stored" } });
  const controller = new AbortController();
  controller.abort();
  await assert.rejects(
    () => storage.read("anthropic", { signal: controller.signal }),
    error => error.name === "AbortError",
  );
});
