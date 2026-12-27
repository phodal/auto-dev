import * as fs from "node:fs";
import * as path from "node:path";
import { Buffer } from "node:buffer";
import { randomUUID } from "node:crypto";
import { homedir } from "node:os";
import { fileURLToPath } from "node:url";
import { open } from "fs/promises";
import { promisify, TextDecoder } from "util";
import * as sdk from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { generateEditDiff } from "./edit-diff.mjs";

export const {
  createEditTool, createWriteTool, createReadTool, withFileMutationQueue, withFileMutationQueues,
} = sdk.jsNodeFileTools({
  fs, path, open, homedir, fileURLToPath, randomUUID, platform: () => process.platform,
  writeFile: promisify(fs.writeFile),
  byteLength: Buffer.byteLength, decoder: fatal => new TextDecoder("utf-8", { fatal, ignoreBOM: true }),
  generateEditDiff,
});
export {
  createEditTool as createEditToolDefinition,
  createWriteTool as createWriteToolDefinition,
  createReadTool as createReadToolDefinition,
};

export const DEFAULT_MAX_BYTES = sdk.jsDefaultMaxBytes.get();
export const DEFAULT_MAX_LINES = sdk.jsDefaultMaxLines.get();
export const { jsFormatSize: formatSize, jsTruncateHead: truncateHead } = sdk;
