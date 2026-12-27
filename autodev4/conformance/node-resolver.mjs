import { registerHooks } from "node:module";
import { appendFileSync } from "node:fs";

// Upstream heap-budget tests spawn a fresh Node process with an absolute TypeScript URL.
// Resolve these imports here as well, outside Vite, and record that the child ran Kotlin.
const source = new URL("../../build/pi-reference/packages/coding-agent/src/core/tools/", import.meta.url);
const modules = new Map([
  ["edit-diff.ts", "edit-diff.mjs"],
  ["read.ts", "files.mjs"],
].map(([from, to]) => [
  new URL(from, source).href,
  new URL("../coding-agent/js/" + to, import.meta.url).href,
]));

registerHooks({
  resolve(id, context, next) {
    if (modules.has(id)) {
      const url = modules.get(id);
      if (process.env.AUTODEV_TRACE) appendFileSync(process.env.AUTODEV_TRACE, JSON.stringify({pid: process.pid, id, url}) + "\n");
      return { url, shortCircuit: true };
    }
    return next(id, context);
  },
  load(url, context, next) {
    if (modules.has(url)) throw new Error("Unexpected TypeScript runtime in child process: " + url);
    return next(url, context);
  },
});
