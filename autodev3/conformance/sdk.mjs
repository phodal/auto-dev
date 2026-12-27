import { trustedLocalApi } from "../coding-agent/js/trusted-local.mjs";
import { createAgentSessionServices as createServices } from "../coding-agent/js/runtime.mjs";
import { presentation } from "./prompt.mjs";
import { streamSimple } from "@earendil-works/pi-ai/compat";
import { PI_ATTRIBUTION } from "@earendil-works/pi-ai";
import { VERSION } from "../../build/pi-reference/packages/coding-agent/src/config.ts";
import { processImage } from "../../build/pi-reference/packages/coding-agent/src/utils/image-process.ts";
import { normalizeToolResultImages } from "../../build/pi-reference/packages/coding-agent/src/utils/tool-result-images.ts";

// The same trusted local host with Pi's documented prompt and the pinned checkout's help paths.
export const { AgentSession, createAgentSession, createAgentSessionFromServices } = trustedLocalApi(presentation, {
  defaultStreamFn: streamSimple, processImage, normalizeToolResultImages,
  clientIdentity: { client: "pi-coding-agent", version: VERSION, attribution: PI_ATTRIBUTION },
});
// The upstream suite registers its test transports in pi-ai/compat independently of the catalog.
export function createAgentSessionServices(options = {}) {
  return createServices({ streamFn: streamSimple, ...options });
}
export {
  createBashTool, createBashToolDefinition, createAllToolDefinitions,
  createAllTools, wrapToolDefinition,
} from "../coding-agent/js/trusted-local.mjs";
export { resolveTreeNavigationTarget } from "../coding-agent/js/agent-session.mjs";
