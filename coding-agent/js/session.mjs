import * as fs from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";
import * as sdk from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

// This entry point supplies Node capabilities to the portable session tree.
sdk.jsSetSessionFileHost(fs, () => process.env.PI_CODING_AGENT_DIR || join(homedir(), ".autodev3"));

export const SessionManager = Object.assign(sdk.JsSessionManager, {
  inMemory: sdk.jsSessionInMemory,
  create: sdk.jsSessionCreate,
  open: sdk.jsSessionOpen,
  forkFrom: sdk.jsSessionForkFrom,
  list: sdk.jsSessionList,
  listAll: sdk.jsSessionListAll,
  findById: sdk.jsSessionFindById,
  continueRecent: sdk.jsSessionContinueRecent,
});
export const CURRENT_SESSION_VERSION = sdk.jsCurrentSessionVersion();
export const {
  jsAssertValidSessionId: assertValidSessionId,
  jsBuildContextEntries: buildContextEntries,
  jsBuildSessionContext: buildSessionContext,
  jsBuildSessionProjection: buildSessionProjection,
  jsFindMostRecentSession: findMostRecentSession,
  jsGetDefaultSessionDir: getDefaultSessionDir,
  jsGetLatestCompactionEntry: getLatestCompactionEntry,
  jsLoadEntriesFromFile: loadEntriesFromFile,
  jsMigrateSessionEntries: migrateSessionEntries,
  jsParseSessionEntries: parseSessionEntries,
  jsProjectContextEntry: projectContextEntry,
  jsSessionEntryToContextMessages: sessionEntryToContextMessages,
} = sdk;
