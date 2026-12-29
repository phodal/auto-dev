import { createAgentSession as createSession } from "./session-factory.mjs";
export { SessionManager } from "./session.mjs";

export * from "./core.mjs";
export * from "./files.mjs";
export * from "./process.mjs";

export function createAgentSession(options = {}) {
  const cwd = options.cwd ?? options.sessionManager?.getCwd() ?? process.cwd();
  return createSession({ ...options, cwd });
}
