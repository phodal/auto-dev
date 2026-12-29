import { constants, lstatSync } from "node:fs";
import { access, lstat } from "node:fs/promises";
import { nodePaths, normalizePath, resolvePath } from "./paths.mjs";

export async function pathExists(path) {
  try {
    await access(path, constants.F_OK);
    return true;
  } catch {
    return false;
  }
}

export const expandPath = path => normalizePath(path);
export const resolveToCwd = (path, cwd) => resolvePath(path, cwd);
export const readCandidates = (path, cwd) => nodePaths.readCandidates(path, cwd);

export function isAbsence(error) {
  return typeof error === "object" && error !== null && error.code === "ENOENT";
}

export async function localEntry(path) {
  await lstat(path);
  return "entry";
}

export const accessible = check => async path => {
  await check(path);
  return "accessible";
};

export const existing = check => async path => (await check(path)) ? "exists" : undefined;

// Keep raw JS rejections and distinguish undefined from a present null answer.
const settled = check => async path => {
  try {
    const answer = await check(path);
    return { ok: true, present: answer !== undefined, answer };
  } catch (error) {
    return { ok: false, absent: isAbsence(error), error };
  }
};

export const findExisting = (candidates, probe, signal) =>
  nodePaths.findExisting(candidates, settled(probe), signal);

export function findFile(candidates, check, where, signal) {
  const custom = where !== "local";
  return nodePaths.findFile(candidates, settled(custom ? accessible(check) : localEntry), settled(check), custom, signal);
}

export function lookupFailure(candidate, error) {
  const reason = error instanceof Error ? error.message : String(error);
  return new Error(`Could not check ${candidate.absolutePath}: ${reason}`, { cause: error });
}

function localSpelling(path) {
  try {
    lstatSync(path);
    return true;
  } catch (error) {
    return !isAbsence(error);
  }
}

export const resolveReadPath = (path, cwd) => nodePaths.resolveReadPath(path, cwd, localSpelling);
