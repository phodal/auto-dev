import { existsSync, realpathSync, statSync } from "node:fs";
import { homedir } from "node:os";
import path from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { JsPaths } from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

export {
  jsIsLocalPath as isLocalPath,
  jsNormalizeWindowsShellPath as normalizeWindowsShellPath,
} from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

export const nodePaths = new JsPaths({
  path,
  platform: () => process.platform,
  cwd: () => process.cwd(),
  home: homedir,
  fromFileUrl: fileURLToPath,
  toFileUrl: value => pathToFileURL(value).href,
  exists: existsSync,
  realpathOrOriginal(value) {
    try {
      return realpathSync(value);
    } catch {
      return value;
    }
  },
  fileRevision(value) {
    try {
      const { dev, ino, size, mtimeNs, ctimeNs } = statSync(value, { bigint: true });
      return `${dev}:${ino}:${size}:${mtimeNs}:${ctimeNs}`;
    } catch {
      return undefined;
    }
  },
  decompose: value => value.normalize("NFD"),
  parseUrl(value) {
    try {
      const url = new URL(value);
      return {
        names: url.pathname.split("/").map(decodeURIComponent),
        withNames(names) {
          const variant = new URL(url);
          variant.pathname = names.map(name => encodeURIComponent(name).replace(/%3A/gi, ":")).join("/");
          return variant.href;
        },
      };
    } catch {
      return undefined;
    }
  },
});

export const canonicalizePath = value => nodePaths.canonicalizePath(value);
export const getFileRevision = value => nodePaths.getFileRevision(value);
export const getPathComparisonKey = value => nodePaths.getPathComparisonKey(value);
export const pathsEqual = (left, right) => nodePaths.pathsEqual(left, right);
export const isPathWithin = (parent, child) => nodePaths.isPathWithin(parent, child);
export const shortenHomePath = (value, home = homedir()) => nodePaths.shortenHomePath(value, home);
export const normalizePath = (value, options = {}) => nodePaths.normalizePath(value, options);
export const resolvePath = (value, base = process.cwd(), options = {}) => nodePaths.resolvePath(value, base, options);
export const getCwdRelativePath = (value, cwd) => nodePaths.getCwdRelativePath(value, cwd);
export const formatPathRelativeToCwdOrAbsolute = (value, cwd) => nodePaths.formatPathRelativeToCwdOrAbsolute(value, cwd);
export const resolveLinkUrl = (href, cwd) => nodePaths.resolveLinkUrl(href, cwd);
