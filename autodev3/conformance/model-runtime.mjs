import { ModelRuntime as Runtime } from "../coding-agent/js/model-runtime.mjs";
import { streamSimple } from "../ai/js/faux.mjs";

// Pi's suite registers the transport via the compat module and its catalog separately.
export class ModelRuntime extends Runtime {
  constructor(options) { super({ ...options, streamFn: streamSimple }); }
}
