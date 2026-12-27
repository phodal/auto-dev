// Adapt Pi positional arguments to the production SDK. Each loader owns its runtime.
import {
  createExtensionResourceLoader, loadExtensionFromFactory as load,
} from "../coding-agent/js/extensions.mjs";
export { createExtensionRuntime } from "../coding-agent/js/extensions.mjs";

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
