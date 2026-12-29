import { JsExtensionHost } from "../../js-sdk/runtime/host.mjs";
import { createExtensionImporter } from "../../coding-agent/js/extension-importer.mjs";

export { createExtensionImporter } from "../../coding-agent/js/extension-importer.mjs";

// A source is inert until the common host checks the whole plan against its fixed grants.
function source({ id, version, path, factory }, load) {
  if ((path == null) === (factory == null)) throw new TypeError("Expected exactly one extension path or factory");
  if (path != null) {
    const entry = path instanceof URL ? new URL(path.href) : path;
    return { id, version, module: true, activate: api => load(entry, api) };
  }
  if (typeof factory !== "function") throw new TypeError("Expected an extension factory");
  return { id, version, module: false, activate: async api => {
    const dispose = await factory(api);
    if (typeof dispose === "function") api.onDispose(dispose);
  } };
}

/**
 * Trusted in-process plugins. By default import explicit local files in Node. A browser can
 * supply an importer backed by its own bundle map. The host never discovers workspace code.
 */
export class ExtensionHost {
  #host;
  #load;

  constructor({ importer, ...options }, loadExtensionModule) {
    this.#load = importer == null
      ? (path, api) => {
        if (!loadExtensionModule) throw new Error("Extension paths require a host importer");
        return loadExtensionModule(path, api, options.cwd);
      }
      : createExtensionImporter(importer);
    this.#host = new JsExtensionHost(options);
  }

  get sessionId() { return this.#host.sessionId; }
  get attemptId() { return this.#host.attemptId; }
  get lastPluginError() { return this.#host.lastPluginError; }
  get plugins() { return this.#host.plugins; }
  get tools() { return this.#host.tools; }
  get commands() { return this.#host.commands; }

  async reload(sources) { return this.#host.reload(sources.map(spec => source(spec, this.#load))); }
  subscribe(handler) { return this.#host.subscribe(handler); }
  prompt(text) { return this.#host.prompt(text); }
  invokeCommand(name, args = "") { return this.#host.invokeCommand(name, args); }
  stop(attemptId) { return this.#host.stop(attemptId); }
  steer(attemptId, text) { return this.#host.steer(attemptId, text); }
  followUp(attemptId, text) { return this.#host.followUp(attemptId, text); }
  close() { return this.#host.close(); }
}
