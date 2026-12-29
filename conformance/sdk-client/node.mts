import { SessionManager, createReadTool } from "@unit-mesh/autodev-sdk";
import { createLocalBashOperations } from "@unit-mesh/autodev-sdk/node";
import { createAgentSessionServices } from "@unit-mesh/autodev-sdk/runtime";
import { ModelRuntime } from "@unit-mesh/autodev-sdk/model-runtime";
import { createAgentSession } from "@unit-mesh/autodev-sdk/trusted-local";
import { loadExtensionModule } from "@unit-mesh/autodev-sdk/host";
const manager = SessionManager.open("session.jsonl");
await createAgentSession({ sessionManager: manager, tools: [createReadTool(manager.getCwd())] });
void [loadExtensionModule, createAgentSessionServices, ModelRuntime];
// @ts-expect-error Enabling a local shell requires an explicit opt-in.
createLocalBashOperations({});
