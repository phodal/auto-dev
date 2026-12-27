import { trustedLocalApi } from "../coding-agent/js/trusted-local.mjs";
import { presentation } from "./prompt.mjs";
import { streamSimple } from "@earendil-works/pi-ai/compat";
import { processImage } from "../../build/pi-reference/packages/coding-agent/src/utils/image-process.ts";
import { normalizeToolResultImages } from "../../build/pi-reference/packages/coding-agent/src/utils/tool-result-images.ts";

// The same trusted local host with Pi's documented prompt and the pinned checkout's help paths.
export const { AgentSession, createAgentSession } = trustedLocalApi(presentation, {
  defaultStreamFn: streamSimple, processImage, normalizeToolResultImages,
});
export { createBashTool, createBashToolDefinition } from "../coding-agent/js/trusted-local.mjs";
export { resolveTreeNavigationTarget } from "../coding-agent/js/agent-session.mjs";
