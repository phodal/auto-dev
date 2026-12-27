import * as fs from "node:fs";
import * as path from "node:path";
import { spawn } from "child_process";
import { homedir } from "node:os";
import { fileURLToPath } from "node:url";
import { StringDecoder } from "node:string_decoder";
import * as sdk from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

export const {
  createBashTool, createGrepTool, createFindTool, createLsTool, relativizeFindResultPath,
} = sdk.jsNodeProcessTools({
  fs, path, spawn, homedir, fileURLToPath, process,
  decoder: () => new StringDecoder("utf8"),
  fromBase64: value => Buffer.from(value, "base64").toString("utf8"),
});

export {
  createBashTool as createBashToolDefinition,
  createGrepTool as createGrepToolDefinition,
  createFindTool as createFindToolDefinition,
  createLsTool as createLsToolDefinition,
};
