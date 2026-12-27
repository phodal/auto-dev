import { createRequire } from "node:module";
import { AuthStorage as Store } from "../coding-agent/js/auth-storage.mjs";
import { FileAuthStorageBackend as Backend, openFileAuthStorage } from "../coding-agent/js/file-auth-storage.mjs";
import { configValues } from "./config-values.mjs";

const require = createRequire(new URL("../../build/pi-reference/packages/coding-agent/package.json", import.meta.url));
const lockfile = require("proper-lockfile");

export class FileAuthStorageBackend extends Backend {
  constructor(authPath) { super(authPath, lockfile); }
}

export class AuthStorage extends Store {
  static create(authPath) { return openFileAuthStorage(authPath, { lockfile, configValues }); }
  static inMemory(data) { return super.inMemory(data, configValues); }
  static fromStorage(backend) { return super.fromStorage(backend, configValues); }
}
