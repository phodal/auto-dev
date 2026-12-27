// Adapt Pi positional arguments, trusted test directories and the host type library.
import { DefaultResourceLoader as TrustedResourceLoader } from "../coding-agent/js/trusted-resources.mjs";
export { loadProjectContextFiles } from "../coding-agent/js/trusted-resources.mjs";
import { createRequire } from "node:module";
import { execFile } from "node:child_process";
import { promisify } from "node:util";
import { pathToFileURL } from "node:url";
import {
  loadExtensionFromFactory as load,
} from "../coding-agent/js/extensions.mjs";
import {
  loadExtensions as loadTrusted,
  loadExtensionsCached as loadCached,
  discoverAndLoadExtensions as discoverTrusted,
} from "../coding-agent/js/trusted-extensions.mjs";
export { clearExtensionCache } from "../coding-agent/js/trusted-extensions.mjs";
export { createExtensionRuntime } from "../coding-agent/js/extensions.mjs";

// Reuse the exact TypeBox dependency installed for the pinned upstream tests.
const require = createRequire(new URL("../../build/pi-reference/packages/coding-agent/package.json", import.meta.url));
const typeboxUrl = pathToFileURL(require.resolve("typebox")).href;

export function loadExtensions(paths, cwd, eventBus, runtime) {
  return loadTrusted(paths, cwd, { eventBus, runtime, sdkImport: true, typeboxUrl });
}

export function loadExtensionsCached(paths, cwd, eventBus, runtime) {
  return loadCached(paths, cwd, { eventBus, runtime, sdkImport: true, typeboxUrl });
}

export function discoverAndLoadExtensions(paths, cwd, agentDir, eventBus) {
  return discoverTrusted(paths, cwd, agentDir, { eventBus, sdkImport: true, typeboxUrl });
}

export function loadExtensionFromFactory(factory, cwd, eventBus, runtime, extensionPath) {
  return load(factory, { cwd, eventBus, runtime, extensionPath });
}

export class DefaultResourceLoader extends TrustedResourceLoader {
  constructor(options) {
    super({ projectTrusted: true, readProjectContext: true, ...options, sdkImport: true, typeboxUrl }, {
      // Upstream supplies a local process to model a failing installer. This adapter
      // runs only the local Node executable with no filesystem or network grants.
      async installPackage({ source }) {
        const command = options.settingsManager?.getGlobalSettings()?.npmCommand;
        if (process.env.AUTODEV_SUITE !== "resources" || !Array.isArray(command) || command[0] !== process.execPath) {
          throw new Error("No offline installer available");
        }
        try {
          await promisify(execFile)(process.execPath, ["--permission", ...command.slice(1), "install", source], {
            cwd: options.agentDir, env: {}, timeout: 10000,
          });
        } catch (error) {
          throw new Error(`${command[0]} failed with code ${error.code}`, { cause: error });
        }
        throw new Error("The offline installer did not provide a package directory");
      },
    });
  }
}
