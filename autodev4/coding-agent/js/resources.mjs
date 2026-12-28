import * as fs from "node:fs";
import * as path from "node:path";
import { homedir } from "node:os";
import { canonicalizePath, getPathComparisonKey } from "./paths.mjs";
import * as sdk from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

const host = { fs, path, homeDir: homedir() };
export const isSyntheticPath = value => value.startsWith("builtin:") || value.startsWith("<");
export const getResourcePathKey = value =>
  isSyntheticPath(value) ? value : getPathComparisonKey(canonicalizePath(value));
export const getAgentDir = () => path.join(host.homeDir, ".pi", "agent");
export const loadSkillsFromDir = options => sdk.jsLoadSkillsFromDir(options, host);
export const loadSkills = options => sdk.jsLoadSkills(options, host);
export const loadPromptTemplates = options => sdk.jsLoadPromptTemplates(options, host);

export const {
  jsCreateSyntheticSourceInfo: createSyntheticSourceInfo,
  jsFormatSkillsForPrompt: formatSkillsForPrompt,
  jsParseCommandArgs: parseCommandArgs,
  jsSubstituteArgs: substituteArgs,
  jsExpandPromptTemplate: expandPromptTemplate,
  jsParseFrontmatter: parseFrontmatter,
  jsSplitBom: splitBom,
  jsStripBom: stripBom,
  jsStripFrontmatter: stripFrontmatter,
} = sdk;
