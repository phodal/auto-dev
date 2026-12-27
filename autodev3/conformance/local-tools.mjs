// Pi supplies presentation and shell selection. File I/O and process execution stay in Kotlin.
import { readRenderers } from "../../build/pi-reference/packages/coding-agent/src/core/tools/renderers/read.ts";
import * as shell from "../../build/pi-reference/packages/coding-agent/src/utils/shell.ts";
import { createReadTool } from "../coding-agent/js/files.mjs";
import * as processTools from "../coding-agent/js/process.mjs";

export { createReadTool };
export function createReadToolDefinition(cwd, options) {
  return { ...createReadTool(cwd, options), ...readRenderers };
}

const optionsFor = options => ({
  ...options, trustedShell: true, getShellConfig: path => shell.getShellConfig(path),
});

export function createBashTool(cwd, options) {
  return processTools.createBashTool(cwd, optionsFor(options));
}
export { createBashTool as createBashToolDefinition };
export function createLocalBashOperations(options) {
  return processTools.createLocalBashOperations(optionsFor(options));
}
