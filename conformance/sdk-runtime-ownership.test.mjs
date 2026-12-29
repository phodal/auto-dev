import assert from "node:assert/strict";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { createExtensionResourceLoader, createExtensionRuntime } from "../coding-agent/js/extensions.mjs";
import { loadExtensions } from "../coding-agent/js/trusted-extensions.mjs";

test("independent loaders borrow one runtime and retire only their own subscriptions and pending registrations", async t => {
  const runtime = createExtensionRuntime();
  const seen = [];
  const released = [];
  const apis = [];
  const register = name => pi => {
    apis.push(pi);
    pi.registerFlag("shared", { type: "string", default: name });
    pi.registerProvider("same-name", { apiKey: name });
    pi.registerProvider({ id: name });
    pi.registerVirtualModel({ provider: name, id: "auto", route() {} });
    pi.events.on("sample", value => { seen.push(name + value); });
    pi.onDispose(() => released.push(name));
  };
  const cwd = fileURLToPath(new URL(".", import.meta.url));
  const first = await loadExtensions(["sdk-runtime-ownership.test.mjs"], cwd, {
    runtime, importer: async () => ({ default: register("one") }),
  });
  t.after(() => first.dispose());
  assert.deepEqual(first.errors, []);
  assert.equal(first.runtime, runtime);
  const second = await createExtensionResourceLoader({ runtime, factories: [register("two")] });
  t.after(() => second.dispose());
  assert.equal(second.getExtensions().runtime, runtime);
  assert.equal(apis[1].getFlag("shared"), "one");
  apis[0].events.on("sample", value => seen.push("extra" + value));
  apis[1].events.emit("sample", 1);
  assert.deepEqual(seen, ["one1", "two1", "extra1"]);
  const keys = () => runtime.pendingProviderRegistrations.map(record => record.config.apiKey);
  assert.deepEqual(keys(), ["one", "two"]);
  await first.reload();
  assert.equal(first.runtime, runtime);
  assert.deepEqual(keys(), ["two", "one"]);
  assert.throws(() => apis[0].events.emit("sample", 2), /disposed/);
  await first.dispose();
  await first.dispose();
  runtime.assertActive();
  assert.deepEqual(released, ["one", "one"]);
  assert.deepEqual(keys(), ["two"]);
  assert.deepEqual(runtime.pendingNativeProviderRegistrations.map(record => record.provider.id), ["two"]);
  assert.deepEqual(runtime.pendingVirtualModelRegistrations.map(record => record.definition.provider), ["two"]);
  apis[1].events.emit("sample", 3);
  assert.deepEqual(seen, ["one1", "two1", "extra1", "two3"]);
  runtime.invalidate("host closed");
  assert.throws(() => apis[1].getFlag("shared"), /host closed/);
  await assert.rejects(second.reload(), /host closed/);
  await second.dispose();
  assert.deepEqual(released, ["one", "one", "two"]);
  assert.deepEqual(keys(), []);
});

test("stale and unrecognized runtimes cannot activate new factories", async () => {
  let activated = false;
  const factories = [() => { activated = true; }];
  const runtime = createExtensionRuntime();
  runtime.invalidate("closed");
  await assert.rejects(createExtensionResourceLoader({ runtime, factories }), /closed/);
  await assert.rejects(createExtensionResourceLoader({ runtime: {}, factories }), /Unknown extension runtime/);
  assert.equal(activated, false);
});
