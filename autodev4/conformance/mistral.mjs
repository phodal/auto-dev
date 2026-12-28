// Supply the test harness's caller identity. Production requests identify themselves as AutoDev.
import { formatUserAgent } from "./identity.mjs";
import { stream as raw, streamSimple as simple } from "../ai/js/mistral.mjs";

function withIdentity(send) {
  return (model, context, options = {}) => {
    const custom = formatUserAgent({ ...options.identity, client: "" });
    return send(model, context, { ...options, identity: { ...options.identity, userAgent: { custom } } });
  };
}

export const stream = withIdentity(raw);
export const streamSimple = withIdentity(simple);
