import { spawn } from "node:child_process";
import * as buffer from "node:buffer";
import { StringDecoder } from "node:string_decoder";
import { constants as osConstants } from "node:os";
import { jsExecCommand } from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

// Each capability captures a single host. No registration changes another session's executor.
export function createExecCommand(host) {
  if (typeof host?.spawn !== "function") throw new TypeError("Exec host spawn is required");
  return async (command, args, cwd, options) => jsExecCommand(host, command, args, cwd, options);
}

export const execCommand = createExecCommand({ spawn, buffer, StringDecoder, signals: osConstants.signals });
