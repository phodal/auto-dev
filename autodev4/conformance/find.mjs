import { pathExists } from "../../build/pi-reference/packages/coding-agent/src/core/tools/path-utils.ts";
import { createFindTool as create } from "../coding-agent/js/process.mjs";

// Preserve the host's asynchronous lookup, including the upstream abort-during-lookup fixture.
export const createFindTool = (cwd, options) => create(cwd, { pathExists, ...options });
export { createFindTool as createFindToolDefinition };
export { relativizeFindResultPath } from "../coding-agent/js/process.mjs";
