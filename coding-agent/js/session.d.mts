import type { SessionManager as MemoryManager } from "./session-core.mjs";
import type { jsSessionList, jsSessionListAll } from "../../js-sdk/runtime/bindings.mjs";
export * from "./session-core.mjs";
export type SessionManager = MemoryManager;
export declare const SessionManager: typeof MemoryManager & {
  create(cwd: string, sessionDir?: string, id?: string): SessionManager;
  open(path: string, sessionDir?: string, cwdOverride?: string): SessionManager;
  forkFrom(sourcePath: string, targetCwd: string, sessionDir?: string, options?: object): SessionManager;
  list: typeof jsSessionList;
  listAll: typeof jsSessionListAll;
  findById(cwd: string, id: string, sessionDir?: string): string | undefined;
  continueRecent(cwd: string, sessionDir?: string): SessionManager;
};
export {
  jsFindMostRecentSession as findMostRecentSession, jsGetDefaultSessionDir as getDefaultSessionDir,
  jsLoadEntriesFromFile as loadEntriesFromFile,
} from "../../js-sdk/runtime/bindings.mjs";
