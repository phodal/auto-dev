import type { AgentSession, AgentSessionResult, SessionOptions, SessionManager } from "./core.mjs";
import type { JsAgentSessionRuntime } from "../../js-sdk/runtime/bindings.mjs";
import type { ModelRuntime } from "./model-runtime.mjs";
export { JsCacheWarmer as CacheWarmer, jsFormatCacheWarmingStatus as formatCacheWarmingStatus,
  jsFormatCacheWarmingUsage as formatCacheWarmingUsage } from "../../js-sdk/runtime/bindings.mjs";
export interface SessionServices extends SessionOptions {
  cwd: string;
  modelRuntime: ModelRuntime;
  diagnostics: unknown[];
  dispose(): Promise<void>;
}
export type RuntimeTarget = SessionOptions & { cwd: string; sessionManager: SessionManager };
export type SessionFactory = (target: RuntimeTarget) => Promise<{
  session: AgentSession; services: SessionServices; diagnostics?: unknown[]; modelFallbackMessage?: string;
}>;
export declare function sessionModelOptions(options: SessionOptions, manager: SessionManager): Promise<SessionOptions>;
export declare function createAgentSessionServices(options?: SessionOptions): Promise<SessionServices>;
export declare function createAgentSessionFromServices(options: SessionOptions & { services: SessionServices }): Promise<AgentSessionResult>;
export interface AgentSessionRuntime extends Omit<JsAgentSessionRuntime, "session" | "services"> {
  readonly session: AgentSession;
  readonly services: SessionServices;
}
export declare class AgentSessionRuntime {
  constructor(session: AgentSession, services: SessionServices, factory: SessionFactory, diagnostics?: unknown[], fallback?: string);
}
export declare function createAgentSessionRuntime(factory: SessionFactory, options: RuntimeTarget): Promise<AgentSessionRuntime>;
export interface MissingSessionCwdIssue { sessionFile: string; sessionCwd: string; fallbackCwd: string }
export declare class SessionImportFileNotFoundError extends Error { constructor(filePath: string); filePath: string }
export declare class MissingSessionCwdError extends Error { constructor(issue: MissingSessionCwdIssue); issue: MissingSessionCwdIssue }
export declare function getMissingSessionCwdIssue(manager: SessionManager, fallbackCwd: string): MissingSessionCwdIssue | undefined;
export declare function formatMissingSessionCwdError(issue: MissingSessionCwdIssue): string;
export declare function assertSessionCwdExists(manager: SessionManager, fallbackCwd: string): void;
