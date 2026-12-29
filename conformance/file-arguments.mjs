// The upstream test owns its temporary files. Grant file access only to this isolated test process.
import { existsSync } from "node:fs";
import { stat, readFile } from "node:fs/promises";
import { resolve } from "node:path";
import { processFileArguments as processFiles } from "../coding-agent/js/file-arguments.mjs";
import { resolveReadPath } from "../coding-agent/js/path-utils.mjs";

export function processFileArguments(files, options = {}) {
  return processFiles(files, {
    ...options,
    host: { cwd: process.cwd(), resolveReadPath, resolve, exists: existsSync, stat, readFile },
  });
}
