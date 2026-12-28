import { mkdir, mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { createAgentSession } from "../coding-agent/js/trusted-local.mjs";
import { SessionManager } from "../coding-agent/js/session.mjs";

const workspace = fileURLToPath(new URL("../../", import.meta.url));
const model = { provider: "local", id: "demo", api: "test", contextWindow: 4096 };
export const text = value => ({ type: "text", text: value });
const openSchema = {
  type: "object",
  properties: { n: {}, extra: {}, big: {}, nested: { type: "object", properties: { x: {} } } },
  additionalProperties: true,
};

function assistant(content, stopReason) {
  return {
    role: "assistant", model: model.id, api: model.api, provider: model.provider,
    content, stopReason, timestamp: 1,
  };
}

export function streamOf(name, args = {}, firstId = "call") {
  let turn = 0;
  return () => {
    const index = turn++;
    const id = index === 0 ? firstId : firstId + "-" + index;
    const message = index % 2 === 0
      ? assistant([{ type: "toolCall", id, name, arguments: args }], "toolUse")
      : assistant([text("done")], "stop");
    return {
      async *[Symbol.asyncIterator]() { yield { type: "done", reason: message.stopReason, message }; },
      result: async () => message,
    };
  };
}

export function loader(definitions, handlers = new Map()) {
  const runtime = {};
  const tools = new Map();
  definitions.forEach(definition => {
    tools.set(definition.name, { definition, sourceInfo: { source: "extension", path: "local" } });
  });
  return {
    getExtensions: () => ({ runtime, extensions: [{ tools, handlers }] }),
    getSystemPrompt: () => undefined, getAppendSystemPrompt: () => [],
    getSkills: () => ({ skills: [] }), getAgentsFiles: () => ({ agentsFiles: [] }),
    getPrompts: () => ({ prompts: [] }), reload() {},
  };
}

export function tool(name, execute, parameters = openSchema) {
  return { name, label: name, description: name, parameters, execute };
}

export async function open(t, options = {}) {
  await mkdir(join(workspace, "build"), { recursive: true });
  const cwd = await mkdtemp(join(workspace, "build", "sdk-tool-args-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  const { session } = await createAgentSession({
    cwd, agentDir: cwd, sessionManager: SessionManager.inMemory(cwd),
    noTools: "builtin", model, ...options,
  });
  t.after(async () => {
    await session.abort();
    session.dispose();
  });
  await session.bindExtensions({});
  return session;
}
