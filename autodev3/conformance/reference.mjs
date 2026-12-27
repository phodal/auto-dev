import { createHash } from "node:crypto";
import { execFileSync } from "node:child_process";
import { existsSync, mkdirSync, readFileSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

export const root = fileURLToPath(new URL("../../", import.meta.url));
export const reference = path.join(root, "build/pi-reference");
export const log = path.join(root, "build/pi-conformance");
export const types = path.join(root, "build/pi-types");
export const revision = "295ba95efc37a1096fe9aea1f6ee518447968008";
const origin = "https://github.com/earendil-works/pi.git";
const catalogVersion = "1.12.0";
const catalogSHA256 = "dea811d675a96b72d70f757edd5ce9fdd57c314b7faa202ac570d26453289c03";

export function command(cwd, executable, args, options = {}) {
  return execFileSync(executable, args, { cwd, encoding: "utf8", stdio: "inherit", ...options });
}

const git = (...args) => command(reference, "git", args, { stdio: "pipe" }).trim();

export function checkReference() {
  if (git("rev-parse", "HEAD") !== revision || git("status", "--porcelain")) {
    throw new Error("Expected a clean Pi checkout at " + revision + " in " + reference);
  }
}

export function prepare(offline = false) {
  mkdirSync(log, { recursive: true });
  if (!existsSync(path.join(reference, ".git"))) {
    if (offline) throw new Error("Missing Pi reference checkout. Run the setup once with network access.");
    if (existsSync(reference)) throw new Error("Refusing to replace the existing " + reference);
    mkdirSync(reference);
    git("init", "-q");
    git("remote", "add", "origin", origin);
    git("fetch", "--depth=1", "--no-tags", "origin", revision);
    git("checkout", "--detach", "FETCH_HEAD");
  }
  checkReference();
  const npm = (cwd, args) => command(cwd, "npm", [
    ...args, "--ignore-scripts", "--no-fund", "--no-audit", offline ? "--offline" : "--prefer-offline",
  ]);
  if (!existsSync(path.join(reference, "node_modules/.bin/vitest"))) {
    npm(reference, ["ci", ...["agent", "ai", "telemetry", "schema", "coding-agent"].map(
      name => "--workspace=packages/" + name
    )]);
  }
  // The repository omits generated catalog data. Extract data only, never the npm implementation.
  const dataDir = path.join(reference, "packages/ai/src/providers/data");
  if (!existsSync(path.join(dataDir, ".manifest.json"))) {
    const archive = path.join(log, "earendil-works-pi-ai-" + catalogVersion + ".tgz");
    if (!existsSync(archive)) {
      npm(reference, ["pack", "@earendil-works/pi-ai@" + catalogVersion, "--silent", "--pack-destination", log]);
    }
    if (createHash("sha256").update(readFileSync(archive)).digest("hex") !== catalogSHA256) {
      throw new Error("Unexpected pi-ai metadata archive");
    }
    command(reference, "tar", [
      "-xzf", archive, "-C", path.dirname(dataDir), "--strip-components=3", "package/dist/providers/data",
    ]);
  }
  command(reference, process.execPath, ["packages/ai/scripts/check-model-data.ts"]);
  const tsc = JSON.parse(readFileSync(path.join(reference, "package.json"), "utf8")).devDependencies.typescript;
  const tsPackage = path.join(types, "node_modules/typescript/package.json");
  if (!existsSync(tsPackage) || JSON.parse(readFileSync(tsPackage, "utf8")).version !== tsc) {
    mkdirSync(types, { recursive: true });
    npm(types, ["install", "--prefix", types, "typescript@" + tsc]);
  }
  checkReference();
}

export function build(offline = false) {
  const android = process.env.ANDROID_HOME ?? process.env.ANDROID_SDK_ROOT;
  const sdk = path.join(process.env.HOME, "Library/Android/sdk");
  const env = { ...process.env };
  if (!android && existsSync(sdk)) env.ANDROID_HOME = sdk;
  command(path.join(root, "autodev3"), "./gradlew", [
    "--console=plain", "--max-workers=4", ...(offline ? ["--offline"] : []),
    "jsNodeDevelopmentLibraryDistribution",
  ], { env });
}
