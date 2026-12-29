import { lstatSync, readdirSync, readFileSync, realpathSync, statSync, existsSync } from "node:fs";
import { nativeImporter } from "./trusted-importer.mjs";
import path from "node:path";
import * as sdk from "../../js-sdk/runtime/coding-agent.mjs";
import { createExtensionResourceLoader } from "./extensions.mjs";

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
