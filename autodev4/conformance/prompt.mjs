import { fileURLToPath } from "node:url";
import { withPiPrompt } from "../coding-agent/js/prompt.mjs";

const base = new URL("../../build/pi-reference/packages/coding-agent/", import.meta.url);
const asset = name => fileURLToPath(new URL(name, base));
export const {
  presentation,
  buildSystemPrompt, buildSystemPromptState, buildSystemPromptSections,
  diffSystemPromptSections, normalizeBuildSystemPromptOptions,
} = withPiPrompt({readmePath: asset("README.md"), docsPath: asset("docs"), examplesPath: asset("examples")});
