import * as fs from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";
import * as sdk from "../../js-sdk/runtime/coding-agent.mjs";

// Importing the Node entry installs filesystem capabilities for persisted sessions.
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

export * from "./session-core.mjs";
export const {
  jsFindMostRecentSession: findMostRecentSession,
  jsGetDefaultSessionDir: getDefaultSessionDir,
  jsLoadEntriesFromFile: loadEntriesFromFile,
} = sdk;
