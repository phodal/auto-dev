import * as fs from "node:fs";
import { homedir } from "node:os";
import { dirname, join, resolve } from "node:path";

export function expandHome(path) {
  if (path === "~") return homedir();
  if (path.startsWith("~/") || (process.platform === "win32" && path.startsWith("~\\"))) {
    return join(homedir(), path.slice(2));
  }
  return path;
}

const pause = new Int32Array(new SharedArrayBuffer(4));

function acquireLock(lock) {
  for (let attempt = 1; ; attempt++) {
    try {
      fs.mkdirSync(lock, { mode: 0o700 });
      return;
    } catch (error) {
      if (error.code !== "EEXIST" || attempt >= 10) throw error;
      Atomics.wait(pause, 0, 0, 20);
    }
  }
}

export class FileSettingsStorage {
  #paths;

  constructor(cwd, agentDir = process.env.AUTODEV3_AGENT_DIR, projectDirName = ".autodev3") {
    if (projectDirName !== ".autodev3" && projectDirName !== ".pi") {
      throw new TypeError("Unsupported settings location");
    }
    const projectRoot = cwd ? resolve(expandHome(cwd)) : undefined;
    this.#paths = {
      global: agentDir ? join(resolve(expandHome(agentDir)), "settings.json") : undefined,
      project: projectRoot ? join(projectRoot, projectDirName, "settings.json") : undefined,
    };
  }

  path(scope) { return this.#paths[scope]; }

  #checkPath(scope, path) {
    const protectedPaths = scope === "project" ? [dirname(path), path] : [path];
    for (const entry of protectedPaths) {
      if (fs.lstatSync(entry, { throwIfNoEntry: false })?.isSymbolicLink()) {
        throw new Error(`Settings location is a symbolic link: ${entry}`);
      }
    }
  }

  read(scope) {
    const path = this.path(scope);
    if (!path) return undefined;
    try {
      this.#checkPath(scope, path);
      return fs.readFileSync(path, "utf8");
    } catch (error) {
      if (error.code !== "ENOENT") throw error;
      return undefined;
    }
  }

  withLock(scope, transform) {
    const path = this.path(scope);
    if (!path) {
      if (transform(undefined) !== undefined) throw new Error(`No ${scope} settings location configured`);
      return;
    }
    this.#checkPath(scope, path);
    fs.mkdirSync(dirname(path), { recursive: true, mode: 0o700 });
    const lock = path + ".lock";
    acquireLock(lock);
    try {
      const next = transform(this.read(scope));
      if (next === undefined) return;
      // The lock directory is exclusive and sits on the same filesystem as the destination.
      const temporary = join(lock, "settings.json");
      try {
        fs.writeFileSync(temporary, next, { encoding: "utf8", flag: "wx", mode: 0o600 });
        fs.renameSync(temporary, path);
      } finally {
        fs.rmSync(temporary, { force: true });
      }
    } finally {
      fs.rmdirSync(lock);
    }
  }
}
