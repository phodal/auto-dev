import { createPiIdentity } from "../ai/js/identity.mjs";
import { PI_AI_VERSION } from "../../build/pi-reference/packages/ai/src/utils/version.ts";

// Exercise the KMP formatter using the reference SDK's explicit client identity.
export const {
  PI_ATTRIBUTION, formatUserAgent, getClientVersion, getIdentityHeaders, getAttributionHeaders,
  getOpenCodeSessionHeaders, mergeClientIdentity, withClientIdentity,
} = createPiIdentity(PI_AI_VERSION);

// Set the compatibility host product before model and caller header overrides are applied.
export function withPiIdentity(model, options) {
  const custom = getIdentityHeaders(model, options.identity)["User-Agent"];
  return { ...options, identity: { ...options.identity, userAgent: { custom } } };
}
