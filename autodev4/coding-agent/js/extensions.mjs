import { loadExtensionModule } from "./extension-modules.mjs";

import {
  JsExtensionLoader, jsCreateExtensionRuntime, jsLoadExtensionFromFactory,
  jsCreateExtensionRunner, jsEmitProjectTrustEvent, jsEmitSessionShutdownEvent,
} from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

function activator(options) {
  if (typeof options.activate === "function") return options.activate;
  const cwd = options.cwd ?? ".";
  if (options.importer != null) {
    if (typeof options.importer !== "function") throw new TypeError("Expected an extension importer");
    return undefined;
  }
  return (path, api) => loadExtensionModule(path, api, cwd);
}

function factoryOf(factory) {
  return typeof factory === "function" ? factory : factory?.factory;
}

export function createExtensionRuntime() {
  return jsCreateExtensionRuntime();
}

export class ExtensionRunner {
  constructor(extensions, runtime, cwd, sessionManager, modelRegistry) {
    Object.assign(this, jsCreateExtensionRunner(extensions, runtime, cwd, sessionManager, modelRegistry));
  }
}

export { jsEmitProjectTrustEvent as emitProjectTrustEvent, jsEmitSessionShutdownEvent as emitSessionShutdownEvent };

export async function loadExtensionFromFactory(factory, options = {}) {
  if (options != null && typeof options === "object" && options.runtime != null) {
    const path = options.extensionPath ?? options.path ?? "<inline>";
    return jsLoadExtensionFromFactory(factoryOf(factory), options.runtime, path, options.eventBus, options);
  }
  const loader = await createExtensionResourceLoader({ ...options, factories: [factory], paths: [] });
  const result = loader.getExtensions();
  if (result.errors.length) throw new Error(result.errors[0].error);
  return result.extensions[0];
}

export async function loadExtensions(paths, options = {}) {
  const loader = await createExtensionResourceLoader({ ...options, paths, factories: [] });
  return loader.getExtensions();
}

/** Explicit trusted factories or paths. Does not discover workspace extensions. */
export async function createExtensionResourceLoader(options = {}) {
  const loader = new JsExtensionLoader({ ...options, activate: activator(options) });
  await loader.reload();
  return loader;
}
