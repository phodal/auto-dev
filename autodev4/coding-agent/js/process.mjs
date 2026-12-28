import * as fs from "node:fs";
import * as path from "node:path";
import { spawn, spawnSync } from "child_process";
import { constants as osConstants, homedir } from "node:os";
import { fileURLToPath } from "node:url";
import { StringDecoder } from "node:string_decoder";
import { Buffer } from "node:buffer";
import * as sdk from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

const host = {
  fs, path, spawn, spawnSync, homedir, fileURLToPath, process,
  decoder: () => new StringDecoder("utf8"),
  fromBase64: value => Buffer.from(value, "base64").toString("utf8"),
  bufferFrom: text => Buffer.from(text, "utf8"),
  signals: osConstants.signals,
};

export function getShellConfig(path) {
  return sdk.jsGetShellConfig(host, path);
}

export function createLocalBashOperations(options) {
  if (options?.trustedShell !== true) throw new Error("Local bash requires trustedShell: true");
  return sdk.jsCreateLocalBashOperations(host, options);
}

export const {
  createBashTool, createGrepTool, createFindTool, createLsTool, relativizeFindResultPath,
} = sdk.jsNodeProcessTools(host);

export {
  createBashTool as createBashToolDefinition,
  createGrepTool as createGrepToolDefinition,
  createFindTool as createFindToolDefinition,
  createLsTool as createLsToolDefinition,
};
