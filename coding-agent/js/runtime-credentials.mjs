import * as kotlin from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

const KotlinRuntimeCredentials = kotlin.JsRuntimeCredentials;
if (typeof KotlinRuntimeCredentials !== "function") {
  throw new Error("Compiled Kotlin RuntimeCredentials is required");
}

/** Thin adapter. Overlay, pending writes and abort handling stay in Kotlin. */
export class RuntimeCredentials extends KotlinRuntimeCredentials {}
