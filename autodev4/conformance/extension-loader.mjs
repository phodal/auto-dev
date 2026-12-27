// Adapt Pi positional arguments to the production SDK. Each loader owns its runtime.
import { createRequire } from "node:module";
import { pathToFileURL } from "node:url";
import {
  createExtensionResourceLoader, loadExtensionFromFactory as load,
} from "../coding-agent/js/extensions.mjs";
import {
  loadExtensions as loadTrusted,
  discoverAndLoadExtensions as discoverTrusted,
} from "../coding-agent/js/trusted-extensions.mjs";
export { createExtensionRuntime } from "../coding-agent/js/extensions.mjs";

// Reuse the exact TypeBox dependency installed for the pinned upstream tests.
const require = createRequire(new URL("../../build/pi-reference/packages/coding-agent/package.json", import.meta.url));
const typeboxUrl = pathToFileURL(require.resolve("typebox")).href;

export function loadExtensions(paths, cwd, eventBus, runtime) {
  return loadTrusted(paths, cwd, { eventBus, runtime, sdkImport: true, typeboxUrl });
}

export function discoverAndLoadExtensions(paths, cwd, agentDir, eventBus) {
  return discoverTrusted(paths, cwd, agentDir, { eventBus, sdkImport: true, typeboxUrl });
}

export function loadExtensionFromFactory(factory, cwd, eventBus, runtime, extensionPath) {
  return load(factory, { cwd, eventBus, runtime, extensionPath });
}

export class DefaultResourceLoader {
  constructor(options) { this.options = options; }

  async reload() {
    if (this.loader) return this.loader.reload();
    const { cwd, extensionFactories, additionalExtensionPaths: paths, eventBus } = this.options;
    this.loader = await createExtensionResourceLoader({ cwd, extensionFactories, paths, eventBus });
  }

  getExtensions() { return this.loader.getExtensions(); }
}
