import { createAgentSession } from "./sdk.mjs";

export * from "../coding-agent/js/runtime.mjs";

// Use the pinned host solely to construct the registry, extensions, and settings for the supplied cwd.
export { createAgentSessionServices } from "../../build/pi-reference/packages/coding-agent/src/core/agent-session-services.ts";

export function createAgentSessionFromServices({ services, ...options }) {
  return createAgentSession({ ...options, ...services });
}
