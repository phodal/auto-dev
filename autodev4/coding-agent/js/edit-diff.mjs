import * as fs from "node:fs";
import * as path from "node:path";
import { homedir } from "node:os";
import { fileURLToPath } from "node:url";
import { TextDecoder } from "node:util";
import { jsComputeEditsDiff } from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

export {
  jsApplyEditsToNormalizedContent as applyEditsToNormalizedContent,
  jsApplyReplacementsToOriginal as applyReplacementsToOriginal,
  jsFuzzyFindText as fuzzyFindText,
  jsGenerateDiffString as generateDiffString,
  jsGenerateEditDiff as generateEditDiff,
  jsGenerateUnifiedPatch as generateUnifiedPatch,
  jsNormalizeForFuzzyMatch as normalizeForFuzzyMatch,
  jsNormalizeToLF as normalizeToLF,
} from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

const previewHost = {
  fs, path, homedir, fileURLToPath, platform: () => process.platform,
  decoder: fatal => new TextDecoder("utf-8", { fatal, ignoreBOM: true }),
};

export function computeEditsDiff(filePath, edits, cwd) {
  return jsComputeEditsDiff(previewHost, filePath, edits, cwd);
}

export function computeEditDiff(filePath, oldText, newText, cwd) {
  return computeEditsDiff(filePath, [{ oldText, newText }], cwd);
}
