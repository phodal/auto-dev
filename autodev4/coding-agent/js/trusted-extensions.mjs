import { lstatSync, readdirSync, readFileSync, realpathSync, statSync, existsSync } from "node:fs";
import { createRequire } from "node:module";
import path from "node:path";
import { pathToFileURL } from "node:url";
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

async function installSdkHook(entryUrl, { agentDir, typeboxUrl }) {
  const { registerHooks } = await import("node:module");
  if (typeof registerHooks !== "function") {
    throw new Error("Node registerHooks is required for sdkImport");
  }
  const fallback = new Map([
    [SDK_SPECIFIER, sdkModuleUrl(agentDir)],
    ["@earendil-works/pi-ai/oauth", new URL("../../ai/js/oauth.mjs", import.meta.url).href],
  ]);
  if (typeboxUrl != null) {
    const dependency = new URL(typeboxUrl);
    if (dependency.protocol !== "file:") throw new TypeError("Expected a file URL for TypeBox");
    fallback.set("typebox", dependency.href);
  }
  return registerHooks({
    resolve(specifier, context, nextResolve) {
      if (context.parentURL !== entryUrl || !fallback.has(specifier)) {
        return nextResolve(specifier, context);
      }
      // Keep a physically resolvable package, including ancestor node_modules (#9863).
      try {
        return nextResolve(specifier, context);
      } catch (cause) {
        if (cause?.code !== "ERR_MODULE_NOT_FOUND") throw cause;
        return { url: fallback.get(specifier), shortCircuit: true };
      }
    },
  });
}

async function importTrusted(entry, cwd, options = {}) {
  const name = path.resolve(cwd ?? ".", entry);
  if (!allowedSuffix(name)) throw new TypeError("Expected a .ts, .mjs or .js extension file: " + name);
  const resolved = realpathSync(name);
  if (!allowedSuffix(resolved)) throw new TypeError("Expected a .ts, .mjs or .js extension file: " + resolved);
  if (!statSync(resolved).isFile()) throw new TypeError("Expected a regular extension file: " + name);
  const url = pathToFileURL(resolved);
  url.searchParams.set("autodev", crypto.randomUUID());
  const hook = options.sdkImport === true ? await installSdkHook(url.href, options) : undefined;
  let loaded;
  try {
    loaded = await importModule(url.href);
  } catch (cause) {
    throw new Error("Failed to import extension " + name + ": " + (cause?.message ?? cause), { cause });
  } finally {
    hook?.deregister();
  }
  return loaded;
}

function nativeImporter(cwd, options) {
  return entry => importTrusted(entry, cwd, options);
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
  const files = discovery().discoverPaths(paths ?? [], cwd, agentDir);
  return load(files, cwd, { ...options, agentDir });
}

/** Load only the given files. Does not scan extension directories. */
export async function loadExtensions(paths, cwd, options = {}) {
  requireText(cwd, "cwd");
  const files = discovery().explicitFilePaths(paths ?? [], cwd);
  return load(files, cwd, options);
}
