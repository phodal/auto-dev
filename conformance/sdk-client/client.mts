import { Agent, type AgentTool, type Model } from "@unit-mesh/autodev-sdk/agent";
import { createAgentSession } from "@unit-mesh/autodev-sdk";
import { SessionManager } from "@unit-mesh/autodev-sdk/core";
import { createExtensionResourceLoader } from "@unit-mesh/autodev-sdk/browser";
import { ExtensionHost } from "@unit-mesh/autodev-sdk/host";
import { ExtensionRunner } from "@unit-mesh/autodev-sdk/extensions";
import { compile } from "@unit-mesh/autodev-sdk/schema";

declare const model: Model;
declare const tool: AgentTool<any>;
const agent = new Agent({ initialState: { model } });
const manager = SessionManager.inMemory("/workspace");
const { session } = await createAgentSession({ agent, sessionManager: manager, tools: [tool] });
const unsubscribe = session.subscribe(event => { event.type.toUpperCase(); });
await session.prompt("hello");
await session.abort();
unsubscribe();
session.dispose();
await createExtensionResourceLoader({ factories: [api => { api.getActiveTools(); }] });
void [ExtensionHost, ExtensionRunner, compile];
// @ts-expect-error File-backed sessions are only available through the Node entry.
SessionManager.open("file.jsonl");
// @ts-expect-error The session requires a model, agent, runtime or loader.
await createAgentSession({ cwd: "/workspace" });
// @ts-expect-error Prompts are text.
await session.prompt(42);
