import * as sdk from "../../js-sdk/runtime/coding-agent.mjs";

// Keep the portable factory independent of the Node constructor's file methods.
export class SessionManager {
  static inMemory = sdk.jsSessionInMemory;
  static [Symbol.hasInstance](value) { return value instanceof sdk.JsSessionManager; }
  constructor() { throw new TypeError("Use SessionManager.inMemory()"); }
}
export const CURRENT_SESSION_VERSION = sdk.jsCurrentSessionVersion();
export const {
  jsAssertValidSessionId: assertValidSessionId,
  jsBuildContextEntries: buildContextEntries,
  jsBuildSessionContext: buildSessionContext,
  jsBuildSessionProjection: buildSessionProjection,
  jsGetLatestCompactionEntry: getLatestCompactionEntry,
  jsMigrateSessionEntries: migrateSessionEntries,
  jsParseSessionEntries: parseSessionEntries,
  jsProjectContextEntry: projectContextEntry,
  jsSessionEntryToContextMessages: sessionEntryToContextMessages,
} = sdk;
