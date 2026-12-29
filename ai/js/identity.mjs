import {
  jsIdentityBindings, jsMergeClientIdentity, jsWithClientIdentity,
} from "../build/dist/js/developmentLibrary/autodev3-ai.mjs";

export function mergeClientIdentity(...sources) {
  return jsMergeClientIdentity(sources);
}

export { jsWithClientIdentity as withClientIdentity };

export const {
  PI_ATTRIBUTION, formatUserAgent, getClientVersion, getIdentityHeaders,
  getAttributionHeaders, getOpenCodeSessionHeaders,
} = jsIdentityBindings(null);

// Bind a caller-supplied compatibility version without changing the production host.
export function createPiIdentity(version) {
  return { ...jsIdentityBindings(version), mergeClientIdentity, withClientIdentity: jsWithClientIdentity };
}
