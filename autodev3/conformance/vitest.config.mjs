import path from "node:path";
import { appendFileSync, existsSync } from "node:fs";
import { fileURLToPath } from "node:url";

const project = fileURLToPath(new URL("../", import.meta.url));
const packages = path.resolve(project, "../build/pi-reference/packages");
const agent = path.resolve(project, process.env.AUTODEV_SUITE === "sdk" ? "coding-agent/js/agent.mjs" : "agent/js/index.mjs");
const session = path.resolve(project, "coding-agent/js/session.mjs");
const mapped = new Map([
  ["agent/src/agent-loop.ts", agent],
  ["agent/src/index.ts", agent],
  ["agent/src/agent.ts", agent],
  ["agent/src/proxy.ts", agent],
  ["agent/src/stream-fn.ts", agent],
  ["coding-agent/src/core/session-manager.ts", session],
  ["coding-agent/src/core/agent-session.ts", path.resolve(project, "coding-agent/js/agent-session.mjs")],
]);
for (const unit of ["index", "utils", "branch-summarization", "compaction"]) {
  mapped.set("coding-agent/src/core/compaction/" + unit + ".ts", path.resolve(project, "conformance/compaction.mjs"));
}
if (path.basename(process.cwd()) === "ai") {
  for (const unit of ["json-parse", "streaming-json"]) {
    mapped.set("ai/src/utils/" + unit + ".ts", path.resolve(project, "ai/js/streaming-json.mjs"));
  }
  mapped.set("ai/src/utils/event-stream.ts", path.resolve(project, "ai/js/events.mjs"));
  mapped.set("ai/src/utils/sse.ts", path.resolve(project, "ai/js/transcript.mjs"));
  mapped.set("ai/src/api/transform-messages.ts", path.resolve(project, "ai/js/projection.mjs"));
  mapped.set("ai/src/utils/overflow.ts", path.resolve(project, "ai/js/projection.mjs"));
  mapped.set("ai/src/api/simple-options.ts", path.resolve(project, "ai/js/estimate.mjs"));
  mapped.set("ai/src/utils/estimate.ts", path.resolve(project, "ai/js/estimate.mjs"));
  mapped.set("ai/src/utils/retry.ts", path.resolve(project, "ai/js/transcript.mjs"));
  mapped.set("ai/src/utils/provider-retry.ts", path.resolve(project, "ai/js/provider-retry.mjs"));
  mapped.set("ai/src/utils/uuid.ts", path.resolve(project, "ai/js/uuid.mjs"));
  mapped.set("ai/src/utils/validation.ts", path.resolve(project, "schema/js/validation.mjs"));
  mapped.set("ai/src/utils/transcript.ts", path.resolve(project, "ai/js/transcript.mjs"));
  mapped.set("ai/src/utils/text.ts", path.resolve(project, "ai/js/transcript.mjs"));
}
mapped.set("coding-agent/src/core/usage-totals.ts", path.resolve(project, "coding-agent/js/usage.mjs"));
mapped.set("coding-agent/src/core/messages.ts", path.resolve(project, "coding-agent/js/messages.mjs"));
if (process.env.AUTODEV_SUITE === "sdk") {
  mapped.set("coding-agent/src/core/model-resolver.ts", path.resolve(project, "coding-agent/js/model-resolver.mjs"));
  for (const name of ["agent-session-runtime", "session-cwd"]) {
    mapped.set("coding-agent/src/core/" + name + ".ts", path.resolve(project, "conformance/runtime.mjs"));
  }
  for (const unit of ["agent-session", "sdk", "tools/bash"]) {
    mapped.set("coding-agent/src/core/" + unit + ".ts", path.resolve(project, "conformance/sdk.mjs"));
  }
  mapped.set("coding-agent/src/core/system-prompt.ts", path.resolve(project, "conformance/prompt.mjs"));
}
if (process.env.AUTODEV_SUITE === "tools") {
  const adapter = name => path.resolve(project, "coding-agent/js/" + name + ".mjs");
  for (const unit of ["args", "initial-message"]) {
    mapped.set("coding-agent/src/cli/" + unit + ".ts", adapter("cli-args"));
  }
  mapped.set("coding-agent/src/core/tools/path-utils.ts", adapter("path-utils"));
  mapped.set("coding-agent/src/utils/paths.ts", adapter("paths"));
  mapped.set("coding-agent/src/core/bash-executor.ts", adapter("bash-executor"));
  mapped.set("coding-agent/src/core/tools/find.ts", path.resolve(project, "conformance/find.mjs"));
  mapped.set("coding-agent/src/core/system-prompt.ts", path.resolve(project, "conformance/prompt.mjs"));
  mapped.set("coding-agent/src/core/nested-tool-calls.ts", adapter("nested"));
  for (const name of ["edit", "read", "write", "file-mutation-queue"]) {
    mapped.set("coding-agent/src/core/tools/" + name + ".ts", adapter("files"));
  }
  for (const name of ["grep", "ls", "bash"]) {
    mapped.set("coding-agent/src/core/tools/" + name + ".ts", adapter("process"));
  }
  for (const name of ["edit-diff", "truncate"]) {
    mapped.set("coding-agent/src/core/tools/" + name + ".ts", adapter(name));
  }
  for (const name of ["core/skills", "core/prompt-templates", "core/source-info", "utils/frontmatter"]) {
    mapped.set("coding-agent/src/" + name + ".ts", adapter("resources"));
  }
}
const source = name => path.join(packages, name);
const upstream = process.env.AUTODEV_REFERENCE === "1";
const trace = process.env.AUTODEV_TRACE;
const addresses = new Map([
  ["@earendil-works/pi-agent-core", upstream ? source("agent/src/index.ts") : agent],
  ["@mariozechner/pi-agent-core", upstream ? source("agent/src/index.ts") : agent],
  ["@earendil-works/pi-telemetry", source("telemetry/src/index.ts")],
  ["@earendil-works/pi-ai", source("ai/src/index.ts")],
  ["@earendil-works/pi-ai/compat", source("ai/src/compat.ts")],
]);

export default {
  test: {
    globals: true,
    environment: "node",
    testTimeout: 30000,
    env: { PI_OFFLINE: "1" },
    silent: "passed-only",
    restoreMocks: true,
    unstubEnvs: true,
    unstubGlobals: true,
  },
  resolve: { conditions: ["source"] },
  ssr: { resolve: { conditions: ["source"] } },
  plugins: [{
    name: "autodev-kmp-under-test",
    enforce: "pre",
    resolveId(id, importer) {
      if (addresses.has(id)) return addresses.get(id);
      const dependency = /^@earendil-works\/pi-(ai|schema|telemetry|codemode|mcp|tui)(?:\/(.+))?$/.exec(id);
      if (dependency) {
        const base = source(dependency[1] + "/src/" + (dependency[2] ?? "index"));
        return existsSync(base + ".ts") ? base + ".ts" : base + "/index.ts";
      }
      if (upstream || !importer || !(id.startsWith(".") || id.startsWith("/"))) return;
      const target = path.resolve(path.dirname(importer), id);
      const module = path.relative(packages, target);
      const bridge = mapped.get(module);
      if (bridge && trace) appendFileSync(trace, JSON.stringify({ module, bridge }) + "\n");
      return bridge;
    },
    load(id) {
      if (upstream) return;
      const key = path.relative(packages, id.split("?")[0]);
      if (key.startsWith("agent/src/") || key.startsWith("agent/dist/") || mapped.has(key)) {
        throw new Error("Refusing to load the original implementation: " + key);
      }
      if (trace && id.startsWith(project) && /\/autodev3-[\w-]+\.mjs$/.test(id)) {
        appendFileSync(trace, JSON.stringify({ kotlin: path.basename(id) }) + "\n");
      }
    },
  }],
};
