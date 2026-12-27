import { trustedLocalApi } from "../coding-agent/js/trusted-local.mjs";
import { presentation } from "./prompt.mjs";

// The same trusted local host with Pi's documented prompt and the pinned checkout's help paths.
export const { AgentSession, createAgentSession } = trustedLocalApi(presentation);
export { createBashTool, createBashToolDefinition } from "../coding-agent/js/trusted-local.mjs";
