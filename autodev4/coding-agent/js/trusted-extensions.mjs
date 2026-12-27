import { lstatSync, readdirSync, readFileSync, realpathSync, statSync, existsSync } from "node:fs";
import { createRequire } from "node:module";
import path from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import * as sdk from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { createExtensionResourceLoader } from "./extensions.mjs";

const { importModule } = createRequire(import.meta.url)("./trusted-native-import.cjs");
const SDK_SPECIFIER = "@earendil-works/pi-coding-agent";

const host = {
  fs: { existsSync, lstatSync, readdirSync, readFileSync, realpathSync, statSync },
  path,
  platform: process.platform,
};

function discovery() {
  if (typeof sdk.JsExtensionDiscovery !== "function") {
    throw new Error("Kotlin JsExtensionDiscovery is required for trusted extension discovery");
  }
  return new sdk.JsExtensionDiscovery(host);
}

function requireText(value, name) {
  if (typeof value !== "string" || !value) throw new TypeError(name + " is required");
  return value;
}

function allowedSuffix(file) {
  return /\.(?:mjs|js|ts)$/.test(file);
}

function sdkModuleUrl(agentDir) {
  const url = new URL("./trusted-sdk.mjs", import.meta.url);
  if (agentDir) url.searchParams.set("agentDir", agentDir);
  return url.href;
}

function relativeSpecifier(specifier) {
  return specifier.startsWith("./") || specifier.startsWith("../");
}

function withGeneration(href, generation) {
  const url = new URL(href);
  if (url.protocol !== "file:") return href;
  url.searchParams.set("autodev", generation);
  return url.href;
}

function sdkFallback(options) {
  if (options.sdkImport !== true) return undefined;
  const fallback = new Map([
    [SDK_SPECIFIER, sdkModuleUrl(options.agentDir)],
    ["@earendil-works/pi-ai/oauth", new URL("../../ai/js/oauth.mjs", import.meta.url).href],
  ]);
  if (options.typeboxUrl != null) {
    const dependency = new URL(options.typeboxUrl);
    if (dependency.protocol !== "file:") throw new TypeError("Expected a file URL for TypeBox");
    fallback.set("typebox", dependency.href);
  }
  return fallback;
}

async function installImportHook(entryUrl, generation, options) {
  const { registerHooks, stripTypeScriptTypes } = await import("node:module");
  if (typeof registerHooks !== "function") {
    throw new Error(options.sdkImport === true
      ? "Node registerHooks is required for sdkImport"
      : "Node registerHooks is required for trusted extension import");
  }
  if (typeof stripTypeScriptTypes !== "function") {
    throw new Error("Node stripTypeScriptTypes is required for trusted TypeScript extensions");
  }
  const owned = new Set([entryUrl]);
  const fallback = sdkFallback(options);
  return registerHooks({
    resolve(specifier, context, nextResolve) {
      if (fallback && context.parentURL === entryUrl && fallback.has(specifier)) {
        // Keep a physically resolvable package, including ancestor node_modules (#9863).
        try {
          return nextResolve(specifier, context);
        } catch (cause) {
          if (cause?.code !== "ERR_MODULE_NOT_FOUND") throw cause;
          return { url: fallback.get(specifier), shortCircuit: true };
        }
      }
      if (!owned.has(context.parentURL)) return nextResolve(specifier, context);
      const resolved = nextResolve(specifier, context);
      if (!relativeSpecifier(specifier) || !resolved?.url) return resolved;
      const url = withGeneration(resolved.url, generation);
      owned.add(url);
      return { url, shortCircuit: true };
    },
    load(url, context, nextLoad) {
      if (!owned.has(url)) return nextLoad(url, context);
      const file = fileURLToPath(url);
      if (!file.endsWith(".ts")) return nextLoad(url, context);
      // Node refuses type stripping under node_modules; strip only this load graph.
      const source = stripTypeScriptTypes(readFileSync(file, "utf8"), { mode: "strip" });
      return { format: "module", source, shortCircuit: true };
    },
  });
}

async function importTrusted(entry, cwd, options = {}) {
  const name = path.resolve(cwd ?? ".", entry);
  if (!allowedSuffix(name)) throw new TypeError("Expected a .ts, .mjs or .js extension file: " + name);
  const resolved = realpathSync(name);
  if (!allowedSuffix(resolved)) throw new TypeError("Expected a .ts, .mjs or .js extension file: " + resolved);
  if (!statSync(resolved).isFile()) throw new TypeError("Expected a regular extension file: " + name);
  const generation = crypto.randomUUID();
  const url = pathToFileURL(resolved);
  url.searchParams.set("autodev", generation);
  const hook = await installImportHook(url.href, generation, options);
  let loaded;
  try {
    loaded = await importModule(url.href);
  } catch (cause) {
    throw new Error("Failed to import extension " + name + ": " + (cause?.message ?? cause), { cause });
  } finally {
    hook.deregister();
  }
  return loaded;
}

function nativeImporter(cwd, options) {
  return entry => importTrusted(entry, cwd, options);
}

if (typeof sdk.JsExtensionFactoryCache !== "function") {
  throw new Error("Kotlin JsExtensionFactoryCache is required for cached extension loading");
}
const factoryCache = new sdk.JsExtensionFactoryCache();

export function clearExtensionCache() {
  factoryCache.clear();
}

async function load(paths, cwd, options = {}) {
  if (options.importer != null && typeof options.importer !== "function") {
    throw new TypeError("Expected an extension importer");
  }
  const importer = options.importer ?? nativeImporter(cwd, options);
  const loader = await createExtensionResourceLoader({
    ...options,
    cwd,
    paths,
    importer,
  });
  const result = loader.getExtensions();
  result.dispose = () => loader.dispose();
  result.reload = async () => {
    await loader.reload();
    const next = loader.getExtensions();
    result.extensions = next.extensions;
    result.errors = next.errors;
    result.warnings = next.warnings;
    result.runtime = next.runtime;
  };
  result.loader = loader;
  return result;
}

/** Explicit opt-in discovery of cwd/.pi/extensions and agentDir/extensions. */
export async function discoverAndLoadExtensions(paths, cwd, agentDir, options = {}) {
  requireText(cwd, "cwd");
  requireText(agentDir, "agentDir");
  const configured = Array.from(paths ?? []);
  return load([], cwd, {
    ...options, agentDir,
    discoverPaths: () => discovery().discoverPaths(configured, cwd, agentDir),
  });
}

/** Load only the given files. Does not scan extension directories. */
export async function loadExtensions(paths, cwd, options = {}) {
  requireText(cwd, "cwd");
  const files = discovery().explicitFilePaths(paths ?? [], cwd);
  return load(files, cwd, options);
}

/** Share only factories with the same workspace, importer and SDK binding. */
export async function loadExtensionsCached(paths, cwd, options = {}) {
  requireText(cwd, "cwd");
  const files = discovery().explicitFilePaths(paths ?? [], cwd);
  const loadModule = options.importer ?? nativeImporter(cwd, options);
  if (typeof loadModule !== "function") throw new TypeError("Expected an extension importer");
  const scope = JSON.stringify([path.resolve(cwd), options.agentDir, options.sdkImport === true, options.typeboxUrl]);
  const importer = factoryCache.importer(scope, options.importer ?? nativeImporter, loadModule);
  return load(files, cwd, { ...options, importer });
}
