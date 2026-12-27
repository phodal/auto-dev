import { spawn, spawnSync } from "node:child_process";
import { randomUUID } from "node:crypto";
import * as fs from "node:fs";
import { homedir, tmpdir, constants } from "node:os";
import * as path from "node:path";
import { fileURLToPath } from "node:url";
import { JsManualBash } from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

// onData is synchronous and has no backpressure. Avoid an unbounded queue of pending writes.
function openLog() {
  const name = path.join(tmpdir(), `autodev3-bash-${randomUUID()}.log`);
  const fd = fs.openSync(name, "wx", 0o600);
  return {
    write(text) { fs.writeFileSync(fd, text, "utf8"); },
    close(keep) {
      try {
        fs.closeSync(fd);
      } catch (error) {
        fs.rmSync(name, { force: true });
        throw error;
      }
      if (keep) return name;
      fs.rmSync(name, { force: true });
      return null;
    },
  };
}

// Preserve the caller's cwd and signal even for remote operations with no local workspace.
async function exec(operations, command, cwd, signal, emit) {
  const decoder = new TextDecoder();
  let accepting = true;
  function onData(bytes) {
    if (accepting) emit(decoder.decode(bytes, { stream: true }));
  }
  try {
    return await operations.exec(command, cwd, { onData, signal });
  } finally {
    accepting = false;
    const tail = decoder.decode();
    if (tail) emit(tail);
  }
}

// Only the trusted-local session host should construct this capability.
export function createSessionBash(cwd, onEvent, record) {
  const host = { fs, path, spawn, spawnSync, signals: constants.signals, homedir, fileURLToPath, process, exec, openLog, trustedShell: true };
  return new JsManualBash(host, cwd, onEvent, record);
}

export async function executeBashWithOperations(command, cwd, operations, options) {
  const runner = new JsManualBash({ exec, openLog }, cwd);
  return runner.executeBash(command, options?.onChunk, { operations, signal: options?.signal });
}
