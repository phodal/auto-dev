import * as fs from "node:fs";
import path from "node:path";
import * as kotlin from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

function requireKotlin() {
  if (
    typeof kotlin.JsProjectTrustStore !== "function" ||
    typeof kotlin.jsHasTrustRequiringProjectResources !== "function" ||
    typeof kotlin.jsGetProjectTrustOptions !== "function" ||
    typeof kotlin.jsGetProjectTrustParentPath !== "function"
  ) {
    throw new Error("Compiled Kotlin JsProjectTrustStore is required");
  }
}

function bindHost(options = {}, needLock = false) {
  const source = options.host ?? options;
  const lockfile = options.lockfile ?? source.lockfile;
  if (needLock && (lockfile == null || typeof lockfile.lockSync !== "function")) {
    throw new Error("lockfile.lockSync is required");
  }
  return {
    fs: source.fs ?? fs,
    path: source.path ?? path,
    platform: source.platform ?? options.platform ?? process.platform,
    lockfile,
    homeDir: options.homeDir ?? source.homeDir,
    configDirName: options.configDirName ?? source.configDirName,
  };
}

requireKotlin();

/** File-backed trust store. Missing Kotlin fails here. agentDir and lockfile.lockSync are required. */
export class ProjectTrustStore extends kotlin.JsProjectTrustStore {
  constructor(agentDir, options) {
    requireKotlin();
    if (typeof agentDir !== "string" || agentDir === "") {
      throw new Error("agentDir is required");
    }
    if (options == null || typeof options !== "object") {
      throw new Error("lockfile.lockSync is required");
    }
    super(agentDir, bindHost(options, true));
  }
}

export function hasTrustRequiringProjectResources(cwd, options = {}) {
  requireKotlin();
  return kotlin.jsHasTrustRequiringProjectResources(cwd, options, bindHost(options, false));
}

export function getProjectTrustOptions(cwd, options = {}) {
  requireKotlin();
  return kotlin.jsGetProjectTrustOptions(cwd, options, bindHost(options, false));
}

export function getProjectTrustParentPath(cwd, options = {}) {
  requireKotlin();
  const parent = kotlin.jsGetProjectTrustParentPath(cwd, bindHost(options, false));
  return parent == null ? undefined : parent;
}
