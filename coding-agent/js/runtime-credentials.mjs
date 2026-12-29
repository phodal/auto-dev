import * as kotlin from "../../js-sdk/runtime/coding-agent.mjs";

const KotlinRuntimeCredentials = kotlin.JsRuntimeCredentials;
if (typeof KotlinRuntimeCredentials !== "function") {
  throw new Error("Compiled Kotlin RuntimeCredentials is required");
}

/** Thin adapter. Overlay, pending writes and abort handling stay in Kotlin. */
export class RuntimeCredentials extends KotlinRuntimeCredentials {}
