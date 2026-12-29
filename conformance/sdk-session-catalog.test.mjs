import { test } from "node:test";
import assert from "node:assert/strict";
import { createAgentSession, SessionManager } from "../coding-agent/js/index.mjs";
import { createExtensionResourceLoader } from "../coding-agent/js/extensions.mjs";
import { ModelRuntime } from "../coding-agent/js/model-runtime.mjs";

const cwd = process.cwd();
const model = { id: "echo", provider: "local", api: "local-test", contextWindow: 16000 };
function localFactory(prefix) {
  return pi => {
    pi.registerProvider(model.provider, {
      api: model.api, models: [{ ...model }], streamSimple(selected, context) {
        const input = context.messages.findLast(m => m.role === "user").content;
        const text = typeof input === "string" ? input : input[0].text;
        const message = { role: "assistant", api: selected.api, provider: selected.provider, model: selected.id,
          timestamp: Date.now(), stopReason: "stop", content: [{ type: "text", text: prefix + text }] };
        return {
          async *[Symbol.asyncIterator]() { yield { type: "done", reason: "stop", message }; },
          async result() { return message; },
        };
      },
    });
    pi.registerVirtualModel({
      provider: "router", id: "auto", name: "auto",
      route(request, ctx) {
        const physical = ctx.modelRegistry.find(model.provider, model.id);
        return { model: physical, thinkingLevel: "off" };
      },
    });
  };
}

async function create(t, factory, options = {}) {
  const loader = await createExtensionResourceLoader({ cwd, factories: [factory] });
  t.after(() => loader.dispose());
  const created = await createAgentSession({ cwd, resourceLoader: loader, sessionManager: SessionManager.inMemory(cwd), ...options });
  t.after(() => created.session.dispose());
  return created;
}

async function ask(session, text) {
  await session.prompt(text);
  const last = session.messages.at(-1);
  assert.equal(last.stopReason, "stop", last.errorMessage);
  return last.content[0].text;
}

test("portable prompt uses a factory registration and replaces it on reload", async t => {
  let generation = 0;
  const { session } = await create(t, pi => localFactory("gen" + ++generation + ":")(pi), { model });
  assert.equal(await ask(session, "first"), "gen1:first");
  const previous = session.extensionRunner.createContext();
  const previousRuntime = session.modelRuntime;
  await session.reload();
  assert.throws(() => previous.model, /stale|no longer active/i);
  assert.equal((await previousRuntime.refresh()).aborted, true);
  assert.throws(() => previousRuntime.unregisterProvider("local"), /closed|disposed/i);
  assert.equal(await ask(session, "second"), "gen2:second");
});

test("a bare catalog can select a physical model and use a virtual route without leaking to peers", async t => {
  const { session } = await create(t, localFactory("left:"));
  const { session: peer } = await create(t, localFactory("right:"));
  assert.equal(session.model.id, "echo");
  const virtual = session.extensionRunner.createContext().modelRegistry.find("router", "auto");
  await session.setModel(virtual);
  assert.equal(await ask(session, "a"), "left:a");
  assert.equal(session.model.provider, "router");
  assert.equal(session.routedModel.model.id, "echo");
  assert.equal(await ask(peer, "b"), "right:b");
  session.dispose();
  assert.equal(await ask(peer, "c"), "right:c");
});

test("initial provider diagnostics survive until error binding without duplicate delivery", async t => {
  const broken = pi => pi.registerProvider("broken", { baseUrl: "https://unused.invalid" });
  for (const options of [{ model }, { modelRuntime: new ModelRuntime({}) }]) {
    if (options.modelRuntime) t.after(() => options.modelRuntime.dispose());
    const { session, extensionsResult } = await create(t, pi => { broken(pi); localFactory("ok:")(pi); }, options);
    assert.equal(extensionsResult.errors.length, 1);
    assert.match(extensionsResult.errors[0].error, /broken/);
    const errors = [];
    const onError = event => errors.push(event);
    await session.bindExtensions({ onError });
    await session.bindExtensions({ onError });
    assert.equal(errors.length, 1);
    assert.equal(errors[0].event, "register_provider");
    assert.equal(errors[0].extensionPath, extensionsResult.errors[0].path);
    assert.equal(await ask(session, "still works"), "ok:still works");
  }
});

test("an injected model runtime remains owned by the host when a portable session ends", async t => {
  const runtime = new ModelRuntime({});
  t.after(() => runtime.dispose());
  const { session } = await create(t, localFactory("supplied:"), { modelRuntime: runtime });
  assert.equal(await ask(session, "a"), "supplied:a");
  session.dispose();
  assert.equal((await runtime.refresh()).aborted, false);
});
