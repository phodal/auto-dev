import * as codex from "../ai/js/codex-responses.mjs";
import { withPiIdentity } from "./identity.mjs";

export * from "../ai/js/codex-responses.mjs";
export function stream(model, context, options = {}) {
  return codex.stream(model, context, { ...withPiIdentity(model, options), originator: "pi" });
}
export function streamSimple(model, context, options = {}) {
  return codex.streamSimple(model, context, { ...withPiIdentity(model, options), originator: "pi" });
}
