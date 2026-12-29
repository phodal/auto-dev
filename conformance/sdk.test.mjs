import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { createAgentSession } from "../coding-agent/js/trusted-local.mjs";
import { SessionManager } from "../coding-agent/js/session.mjs";
import { SettingsManager } from "../coding-agent/js/settings.mjs";

async function create(t, options = {}) {
  const cwd = await mkdtemp(join(tmpdir(), "autodev3-sdk-"));
  t.after(() => rm(cwd, { force: true, recursive: true }));
  const { session } = await createAgentSession({
    cwd, agentDir: cwd, sessionManager: SessionManager.inMemory(cwd), noTools: "all", ...options,
  });
  t.after(() => session.dispose());
  return session;
}

const model = { provider: "local", id: "demo", api: "test", contextWindow: 4096, promptCache: { short: 60 } };

test("trusted local SDK can discover text resources without credentials", async t => {
  const session = await create(t);
  assert.equal(session.model, undefined);
  const skillDir = join(session.cwd, "skills", "inbox");
  await mkdir(skillDir, { recursive: true });
  await writeFile(join(skillDir, "SKILL.md"), "---\nname: inbox\ndescription: Test skill\n---\nInstructions");
  await session.reload();
  assert.ok(session.resourceLoader.getSkills().skills.some(skill => skill.name === "inbox"));
  await assert.rejects(session.prompt("hello"), /No model selected/);
});

test("SDK forwards identity and settings, keeps explicit zeroes and defaults to no background requests", async t => {
  const requests = [];
  const session = await create(t, {
    model,
    settingsManager: SettingsManager.inMemory({ httpIdleTimeoutMs: 0, retry: { provider: { maxRetries: 3 } } }),
    modelRuntime: {
      streamSimple(_model, _context, options) {
        requests.push(options);
        return { result: async () => ({}) };
      },
    },
  });
  const stream = session.agent.streamFunction;
  const context = { messages: [] };
  await stream(model, context, { sessionId: session.sessionId });
  await stream(model, context, { timeoutMs: 0, maxRetries: 0 });
  assert.deepEqual(requests[0].identity, { client: "autodev3", userAgent: "detailed" });
  assert.equal(requests[0].timeoutMs, 2147483647);
  assert.equal(requests[0].maxRetries, 3);
  assert.equal(requests[1].timeoutMs, 0);
  assert.equal(requests[1].maxRetries, 0);
  assert.equal(session.cacheWarmingStatus.reason, "cache warming disabled");
  session.dispose();
  assert.throws(() => stream(model, context, {}), /disposed/);
  assert.equal(requests.length, 2);
});

test("extension provider changes keep the selected model and invalidate stale registrations", async t => {
  const runtime = { pendingNativeProviderRegistrations: [{ provider: { endpoint: "first" } }] };
  const resourceLoader = { getExtensions: () => ({ extensions: [], runtime }) };
  let current = model;
  const session = await create(t, {
    model, resourceLoader,
    modelRuntime: {
      registerNativeProvider(provider) { current = { ...model, baseUrl: provider.endpoint }; },
      getModel: () => current,
    },
  });
  assert.equal(session.model.baseUrl, "first");
  const register = runtime.registerNativeProvider;
  register({ endpoint: "next" });
  assert.equal(session.model.baseUrl, "next");
  assert.equal(session.sessionManager.getBranch().filter(entry => entry.type === "model_change").length, 1);
  session.dispose();
  assert.throws(() => register({ endpoint: "stale" }), /stale/);
  assert.equal(current.baseUrl, "next");
});
