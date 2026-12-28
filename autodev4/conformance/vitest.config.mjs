import path from "node:path";
import { appendFileSync, existsSync } from "node:fs";
import { fileURLToPath } from "node:url";

const project = fileURLToPath(new URL("../", import.meta.url));
const packages = path.resolve(project, "../build/pi-reference/packages");
const sdk = ["sdk", "sdkTools", "extensionUi", "codeMode", "virtualModels", "hostModes", "oauthShutdown", "mcp"].includes(process.env.AUTODEV_SUITE);
const agent = path.resolve(project, sdk ? "coding-agent/js/agent.mjs" : "agent/js/index.mjs");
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
  if (process.env.AUTODEV_SUITE === "faux") {
    mapped.set("ai/src/compat.ts", path.resolve(project, "ai/js/faux.mjs"));
  }
  if (process.env.AUTODEV_SUITE === "identity") {
    mapped.set("ai/src/utils/identity.ts", path.resolve(project, "conformance/identity.mjs"));
  }
  if (process.env.AUTODEV_SUITE === "catalog") {
    mapped.set("ai/src/compat.ts", path.resolve(project, "conformance/catalog.mjs"));
  }
  mapped.set("ai/src/api/openai-responses.ts", path.resolve(project, "conformance/responses.mjs"));
  mapped.set("ai/src/api/openai-completions.ts", path.resolve(project, "conformance/chat.mjs"));
  mapped.set("ai/src/api/openai-completions-reasoning.ts", path.resolve(project, "ai/js/chat-reasoning.mjs"));
  mapped.set("ai/src/api/openai-codex-responses.ts", path.resolve(project, "conformance/codex.mjs"));
  mapped.set("ai/src/api/pi-messages.ts", path.resolve(project, "ai/js/pi-messages.mjs"));
  mapped.set("ai/src/api/mistral-conversations.ts", path.resolve(project, "conformance/mistral.mjs"));
  mapped.set("ai/src/api/anthropic-messages.ts", path.resolve(project, "ai/js/anthropic.mjs"));
  for (const api of ["openai-responses-shared", "constrained-sampling"]) {
    mapped.set("ai/src/api/" + api + ".ts", path.resolve(project, "ai/js/responses.mjs"));
  }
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
if (process.env.AUTODEV_SUITE === "exec") {
  mapped.set("coding-agent/src/core/exec.ts", path.resolve(project, "coding-agent/js/exec.mjs"));
}
if (process.env.AUTODEV_SUITE === "trust") {
  mapped.set("coding-agent/src/core/trust-manager.ts", path.resolve(project, "conformance/trust-manager.mjs"));
}
if (process.env.AUTODEV_SUITE === "modelsStore") {
  mapped.set("coding-agent/src/core/models-store.ts", path.resolve(project, "conformance/models-store.mjs"));
}
if (sdk || process.env.AUTODEV_SUITE === "images") {
  for (const name of ["image-process", "image-convert", "image-resize", "image-resize-core", "tool-result-images", "mime"]) {
    if (sdk && name !== "image-process" && name !== "tool-result-images") continue;
    const bridge = name === "tool-result-images" ? name : "image-processing";
    mapped.set("coding-agent/src/utils/" + name + ".ts", path.resolve(project, "conformance/" + bridge + ".mjs"));
  }
}
mapped.set("coding-agent/src/modes/json-event.ts", path.resolve(project, "coding-agent/js/json-events.mjs"));
mapped.set("coding-agent/src/core/usage-totals.ts", path.resolve(project, "coding-agent/js/usage.mjs"));
mapped.set("coding-agent/src/core/messages.ts", path.resolve(project, "coding-agent/js/messages.mjs"));
if (process.env.AUTODEV_SUITE === "cacheWarmer") {
  mapped.set("coding-agent/src/core/cache-warmer.ts", path.resolve(project, "coding-agent/js/cache-warmer.mjs"));
}
if (process.env.AUTODEV_SUITE === "packages") {
  const manager = path.resolve(project, "coding-agent/js/package-manager.mjs");
  mapped.set("coding-agent/src/core/package-manager.ts", manager);
  mapped.set("coding-agent/src/utils/git.ts", manager);
}
if (["settings", "fileArguments", "packages"].includes(process.env.AUTODEV_SUITE)) {
  for (const unit of ["frontmatter", "text"]) {
    mapped.set("coding-agent/src/utils/" + unit + ".ts", path.resolve(project, "coding-agent/js/resources.mjs"));
  }
  for (const unit of ["settings-manager", "settings-defaults", "settings-diagnostics"]) {
    mapped.set("coding-agent/src/core/" + unit + ".ts", path.resolve(project, "conformance/settings.mjs"));
  }
}
if (["modelProviders", "sdk", "sdkTools", "hostModes", "codeMode", "extensionUi", "mcp"].includes(process.env.AUTODEV_SUITE)) {
  mapped.set("coding-agent/src/core/model-runtime.ts", path.resolve(project, "conformance/model-providers.mjs"));
}
if (process.env.AUTODEV_SUITE === "configValues") {
  mapped.set("coding-agent/src/core/resolve-config-value.ts", path.resolve(project, "conformance/config-values.mjs"));
}
if (process.env.AUTODEV_SUITE === "authStorage") {
  mapped.set("coding-agent/src/core/auth-storage.ts", path.resolve(project, "conformance/auth-storage.mjs"));
}
if (process.env.AUTODEV_SUITE === "modelRegistry") {
  for (const unit of ["model-runtime", "model-registry"]) {
    mapped.set("coding-agent/src/core/" + unit + ".ts", path.resolve(project, "conformance/model-registry.mjs"));
  }
}
if (process.env.AUTODEV_SUITE === "fileArguments") {
  mapped.set("coding-agent/src/cli/file-processor.ts", path.resolve(project, "conformance/file-arguments.mjs"));
  mapped.set("coding-agent/src/core/tools/read.ts", path.resolve(project, "coding-agent/js/files.mjs"));
}
if (process.env.AUTODEV_SUITE === "runtimeCredentials") {
  mapped.set("coding-agent/src/core/runtime-credentials.ts", path.resolve(project, "coding-agent/js/runtime-credentials.mjs"));
}
if (process.env.AUTODEV_SUITE === "providerComposer") {
  for (const unit of ["model-config", "model-runtime", "provider-composer"]) {
    mapped.set("coding-agent/src/core/" + unit + ".ts", path.resolve(project, "coding-agent/js/" + unit + ".mjs"));
  }
}
if (["modelRuntime", "oauthShutdown"].includes(process.env.AUTODEV_SUITE)) {
  mapped.set("coding-agent/src/core/model-runtime.ts", path.resolve(project, "coding-agent/js/model-runtime.mjs"));
}
if (sdk) {
  if (process.env.AUTODEV_SUITE === "virtualModels") {
    mapped.set("ai/src/compat.ts", path.resolve(project, "ai/js/faux.mjs"));
    mapped.set("coding-agent/src/core/virtual-models.ts", path.resolve(project, "coding-agent/js/virtual-models.mjs"));
    mapped.set("coding-agent/src/core/model-runtime.ts", path.resolve(project, "conformance/model-runtime.mjs"));
  }
  mapped.set("coding-agent/src/core/model-resolver.ts", path.resolve(project, "coding-agent/js/model-resolver.mjs"));
  for (const name of ["agent-session-runtime", "session-cwd"]) {
    mapped.set("coding-agent/src/core/" + name + ".ts", path.resolve(project, "conformance/runtime.mjs"));
  }
  for (const unit of ["agent-session", "agent-session-services", "sdk", "tools/bash"]) {
    mapped.set("coding-agent/src/core/" + unit + ".ts", path.resolve(project, "conformance/sdk.mjs"));
  }
  mapped.set("coding-agent/src/core/system-prompt.ts", path.resolve(project, "conformance/prompt.mjs"));
  if (process.env.AUTODEV_SUITE === "sdkTools") {
    for (const unit of ["tools/index", "tools/tool-definition-wrapper"]) {
      mapped.set("coding-agent/src/core/" + unit + ".ts", path.resolve(project, "conformance/sdk.mjs"));
    }
  }
}
if (["loader", "resources"].includes(process.env.AUTODEV_SUITE)) {
  for (const module of ["resource-loader", "extensions/loader"]) {
    mapped.set("coding-agent/src/core/" + module + ".ts", path.resolve(project, "conformance/extension-loader.mjs"));
  }
}
if (["extensionRunner", "resources", "mcp"].includes(process.env.AUTODEV_SUITE)) {
  mapped.set("coding-agent/src/core/extensions/loader.ts", path.resolve(project, "conformance/extension-loader.mjs"));
  mapped.set("coding-agent/src/core/extensions/runner.ts", path.resolve(project, "coding-agent/js/extensions.mjs"));
}
if (["tools", "localTools"].includes(process.env.AUTODEV_SUITE)) {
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
  if (process.env.AUTODEV_SUITE === "localTools") {
    for (const name of ["bash", "read"]) {
      mapped.set("coding-agent/src/core/tools/" + name + ".ts", path.resolve(project, "conformance/local-tools.mjs"));
    }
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
const schemaTests = path.basename(process.cwd()) === "schema";
if (schemaTests) {
  for (const unit of ["compiler", "coerce"]) {
    mapped.set("schema/src/" + unit + ".ts", path.resolve(project, "conformance/schema-internals.mjs"));
  }
  mapped.set("schema/src/shared.ts", path.resolve(project, "schema/js/shared.mjs"));
  mapped.set("schema/src/index.ts", path.resolve(project, "schema/js/index.mjs"));
  mapped.set("schema/src/formats/index.ts", path.resolve(project, "schema/js/values.mjs"));
}
const trace = process.env.AUTODEV_TRACE;
const addresses = new Map([
  ["autodev-agent-oracle", path.resolve(process.env.AUTODEV_AGENT_ORACLE ?? packages, "agent/src/index.ts")],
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
      if (addresses.has(id)) {
        const target = addresses.get(id);
        const module = path.relative(packages, target);
        const bridge = !upstream && mapped.get(module);
        if (bridge && trace) appendFileSync(trace, JSON.stringify({ module, bridge }) + "\n");
        return bridge || target;
      }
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
      if (key.startsWith("agent/src/") || key.startsWith("agent/dist/") ||
          (schemaTests && /^schema\/(src|dist)\//.test(key)) || mapped.has(key)) {
        throw new Error("Refusing to load the original implementation: " + key);
      }
      if (trace && id.startsWith(project) && /\/autodev3-[\w-]+\.mjs$/.test(id)) {
        appendFileSync(trace, JSON.stringify({ kotlin: path.basename(id) }) + "\n");
      }
    },
  }],
};
