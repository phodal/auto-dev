import * as fs from "node:fs";
import path from "node:path";
import * as kotlin from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

const hostsByLockfile = new WeakMap();

function requireKotlin() {
  if (typeof kotlin.JsFileModelsStore !== "function" || typeof kotlin.JsFileAuthBackend !== "function") {
    throw new Error("Compiled Kotlin JsFileModelsStore is required");
  }
}

function nodeHost(lockfile) {
  if (lockfile == null || typeof lockfile.lock !== "function" || typeof lockfile.lockSync !== "function") {
    throw new Error("lockfile is required");
  }
  let host = hostsByLockfile.get(lockfile);
  if (!host) {
    host = { fs, path, lockfile, platform: () => process.platform };
    hostsByLockfile.set(lockfile, host);
  }
  return host;
}

function bindOptions(options) {
  if (options == null || typeof options !== "object") {
    throw new Error("lockfile or storage is required");
  }
  if (options.storage != null) {
    const host = options.host ?? (options.lockfile != null ? nodeHost(options.lockfile) : options.storage);
    return { storage: options.storage, host };
  }
  const host = options.host ?? nodeHost(options.lockfile);
  return { host };
}

requireKotlin();

/** File-backed models store. Missing Kotlin fails here. No default path is read. */
export class FileModelsStore extends kotlin.JsFileModelsStore {
  constructor(modelsPath, options) {
    requireKotlin();
    super(modelsPath, bindOptions(options));
  }

  static fromStorage(storage, modelsPath, options = {}) {
    return new this(modelsPath, { ...options, storage });
  }
}

export function openFileModelsStore(modelsPath, options) {
  return new FileModelsStore(modelsPath, options);
}
