import type { JsSessionManager } from "../../js-sdk/runtime/bindings.mjs";
import type { AgentMessage, ThinkingLevel } from "../../agent/js/index.mjs";
import type { ReadonlySessionManager, SessionEntry } from "./extensions.mjs";

export interface SessionManager extends ReadonlySessionManager, Omit<JsSessionManager, keyof ReadonlySessionManager> {
  buildSessionContext(): { messages: AgentMessage[]; thinkingLevel: ThinkingLevel; model: { provider: string; modelId: string } | null };
}
export declare class SessionManager {
  private constructor();
  static inMemory(cwd?: string, id?: string, entries?: readonly SessionEntry[]): SessionManager;
}
export declare const CURRENT_SESSION_VERSION: number;
export {
  jsAssertValidSessionId as assertValidSessionId, jsBuildContextEntries as buildContextEntries,
  jsBuildSessionContext as buildSessionContext, jsBuildSessionProjection as buildSessionProjection,
  jsGetLatestCompactionEntry as getLatestCompactionEntry, jsMigrateSessionEntries as migrateSessionEntries,
  jsParseSessionEntries as parseSessionEntries, jsProjectContextEntry as projectContextEntry,
  jsSessionEntryToContextMessages as sessionEntryToContextMessages,
} from "../../js-sdk/runtime/bindings.mjs";
