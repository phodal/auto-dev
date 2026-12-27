import { createHash } from "node:crypto";
import * as fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import * as kotlin from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { resolvePath } from "./paths.mjs";
import { readLooseGitObject } from "./loose-git-object.mjs";

function requireKotlin() {
  if (typeof kotlin.JsDefaultPackageManager !== "function" || typeof kotlin.parseGitUrl !== "function") {
    throw new Error("Compiled Kotlin JsDefaultPackageManager is required");
  }
}

function bindHost(options = {}, host) {
  const source = host ?? options.host ?? {};
  return {
    fs: source.fs ?? fs,
    path: source.path ?? path,
    platform: source.platform ?? options.platform ?? process.platform,
    fileURLToPath: source.fileURLToPath ?? fileURLToPath,
    resolvePath: source.resolvePath ?? resolvePath,
    hashSha256: source.hashSha256 ?? (value => createHash("sha256").update(value).digest("hex")),
    // Never bypass an injected filesystem by falling back to the real disk.
    readLooseGitObject: source.readLooseGitObject?.bind(source) ??
      (source.fs == null || source.fs === fs ? readLooseGitObject : undefined),
    installPackage: source.installPackage?.bind(source),
    removePackage: source.removePackage?.bind(source),
    updatePackage: source.updatePackage?.bind(source),
  };
}

requireKotlin();

/** Missing Kotlin fails here. Host installPackage is used only when the caller supplies it. */
export class DefaultPackageManager extends kotlin.JsDefaultPackageManager {
  constructor(options, host) {
    requireKotlin();
    if (options == null || typeof options !== "object") throw new TypeError("Package manager options are required");
    super(options, bindHost(options, host));
  }
}

export function parseGitUrl(source) {
  requireKotlin();
  return kotlin.parseGitUrl(source);
}
