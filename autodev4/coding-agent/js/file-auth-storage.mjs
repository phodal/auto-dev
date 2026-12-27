import * as fs from "node:fs";
import path from "node:path";
import { JsFileAuthBackend } from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { AuthStorage } from "./auth-storage.mjs";

export class FileAuthStorageBackend extends JsFileAuthBackend {
  constructor(authPath, lockfile) {
    super(authPath, { fs, path, lockfile, platform: () => process.platform });
  }
}

// A shared ConfigValues instance identifies a host for concurrent reads of the same path.
export function openFileAuthStorage(authPath, { lockfile, configValues }) {
  return new AuthStorage(new FileAuthStorageBackend(authPath, lockfile), configValues, authPath);
}
