import { createAgentSession } from "./sdk.mjs";

export * from "../coding-agent/js/runtime.mjs";
export { createAgentSessionServices } from "./sdk.mjs";

export function createAgentSessionFromServices({ services, ...options }) {
  return createAgentSession({ ...options, ...services });
}
