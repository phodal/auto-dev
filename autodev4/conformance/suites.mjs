// File lists are explicit for partial Pi packages. All tests within each selected file run unchanged.
// Keep the official JSON Schema corpus separate from the agent behavior count.
export const schemaSuite = {
  package: "schema",
  files: ["builders", "coerce", "coerce-typebox", "conformance", "equal", "shared", "validator"],
  modules: ["index", "formats/index", "coerce", "compiler", "shared"].map(name => "schema/src/" + name + ".ts"),
};

export const suites = {
  agent: {
    package: "agent",
    files: ["agent", "agent-loop", "e2e", "proxy"],
    modules: ["agent/src/index.ts", "agent/src/agent-loop.ts", "agent/src/proxy.ts"],
  },
  ai: {
    package: "ai",
    files: ["json-parse", "streaming-json", "text", "sse", "event-stream", "system-message-replay", "lax-message-content",
      "validation", "validation-probes", "retry", "provider-retry", "uuid", "clamp-max-tokens", "context-estimate",
      "overflow", "transform-messages-copilot-openai-to-anthropic", "transform-messages-cross-model-thinking",
      "constrained-sampling", "azure-openai-responses-reasoning-replay",
      "transcript-tool-changes", "streaming-tool-arguments", "pi-messages", "openai-responses-input-transformations",
      "openai-codex-stream", "xai-responses",
      ...["http-transport", "raw-stop-reason", "reasoning-mode", "tool-schema"].map(name => "mistral-" + name),
      ...["cache-control-format", "empty-tools", "non-null-assistant-content", "prompt-cache",
        "provider-stream-event", "raw-stop-reason", "reasoning", "reasoning-details", "reasoning-opaque",
        "response-model", "retry", "thinking-as-text", "thinking-token-budget", "tool-choice",
        "tool-result-images", "vllm-priority"].map(name => "openai-completions-" + name),
      ...["sse-parsing", "eager-tool-input-compat", "strict-tool-schema", "cache-write-1h-cost", "mid-conversation-effort",
        "empty-thinking-signature-compat", "temperature-compat", "force-adaptive-thinking",
        "error-tool-result-images"].map(name => "anthropic-" + name),
      ...["empty-tool-result", "foreign-toolcall-id", "message-id", "namespace", "partial-json-cleanup",
        "terminal-event", "tool-call-replay", "compat", "prompt-cache", "mid-convo-effort", "chatgpt-sign-in",
        "usage-limit"].map(name => "openai-responses-" + name)],
    modules: ["ai/src/utils/json-parse.ts", "ai/src/utils/streaming-json.ts", "ai/src/utils/text.ts",
      "ai/src/utils/sse.ts", "ai/src/utils/event-stream.ts",
      "ai/src/utils/transcript.ts", "ai/src/utils/validation.ts", "ai/src/utils/retry.ts",
      "ai/src/utils/provider-retry.ts", "ai/src/utils/uuid.ts",
      "ai/src/api/constrained-sampling.ts", "ai/src/api/openai-responses-shared.ts", "ai/src/api/openai-responses.ts",
      "ai/src/api/anthropic-messages.ts",
      "ai/src/api/openai-completions.ts",
      "ai/src/api/openai-completions-reasoning.ts", "ai/src/api/mistral-conversations.ts",
      "ai/src/api/openai-codex-responses.ts", "ai/src/api/pi-messages.ts",
      "ai/src/api/simple-options.ts", "ai/src/utils/estimate.ts", "ai/src/utils/overflow.ts", "ai/src/api/transform-messages.ts"],
  },
  catalog: {
    package: "ai",
    files: ["supports-xhigh", "max-thinking"],
    modules: ["ai/src/compat.ts", "ai/src/api/openai-codex-responses.ts"],
  },
  faux: {
    package: "ai",
    files: ["faux-provider"],
    modules: ["ai/src/compat.ts"],
  },
  packages: {
    package: "coding-agent",
    files: ["git-ssh-url", "package-manager-ssh"],
    modules: ["coding-agent/src/utils/git.ts", "coding-agent/src/core/package-manager.ts",
      "coding-agent/src/core/settings-manager.ts"],
  },
  settings: {
    package: "coding-agent",
    files: ["settings-manager", "settings-manager-compaction", "settings-manager-bug", "settings-diagnostics",
      "suite/regressions/3616-settings-inmemory-reload", "suite/regressions/7572-provider-retry-settings-merge",
      "suite/regressions/8337-utf8-bom-parsing"],
    modules: ["core/settings-manager", "core/settings-defaults", "core/settings-diagnostics", "utils/frontmatter", "utils/text"]
      .map(name => "coding-agent/src/" + name + ".ts"),
  },
  sdkTools: {
    package: "coding-agent",
    files: ["default-tools-setting", "builtin-tool-strict-mode",
      "suite/regressions/3592-no-builtin-tools-keeps-extension-tools"],
    modules: ["agent-session-services", "tools/index", "tools/tool-definition-wrapper", "sdk", "session-manager"]
      .map(name => "coding-agent/src/core/" + name + ".ts"),
  },
  loader: {
    package: "coding-agent",
    files: ["suite/regressions/6260-inline-extension-naming", "suite/regressions/8423-extension-factory-failure",
      "suite/regressions/extension-factory-cache"],
    modules: ["coding-agent/src/core/resource-loader.ts", "coding-agent/src/core/extensions/loader.ts"],
  },
  exec: {
    package: "coding-agent",
    files: ["exec", "exec-runtime-limit", "exec-utf8-chunks"],
    modules: ["coding-agent/src/core/exec.ts"],
  },
  trust: {
    package: "coding-agent",
    files: ["trust-manager"],
    modules: ["coding-agent/src/core/trust-manager.ts"],
  },
  modelsStore: {
    package: "coding-agent",
    files: ["models-store"],
    modules: ["coding-agent/src/core/models-store.ts"],
  },
  images: {
    package: "coding-agent",
    files: ["image-process", "image-processing", "tool-result-images"],
    modules: ["image-process", "image-convert", "image-resize", "image-resize-core", "tool-result-images", "mime"]
      .map(name => "coding-agent/src/utils/" + name + ".ts"),
  },
  fileArguments: {
    package: "coding-agent",
    files: ["block-images"],
    modules: ["coding-agent/src/cli/file-processor.ts", "coding-agent/src/core/settings-manager.ts",
      "coding-agent/src/core/tools/read.ts"],
  },
  runtimeCredentials: {
    package: "coding-agent",
    files: ["runtime-credentials"],
    modules: ["coding-agent/src/core/runtime-credentials.ts"],
  },
  modelRuntime: {
    package: "coding-agent",
    files: ["model-runtime-credential-sync", "model-runtime-modify-models-compat"],
    modules: ["coding-agent/src/core/model-runtime.ts"],
  },
  providerComposer: {
    package: "coding-agent",
    files: ["provider-composer-routing"],
    modules: ["model-runtime", "model-config", "provider-composer"]
      .map(name => "coding-agent/src/core/" + name + ".ts"),
  },
  virtualModels: {
    package: "coding-agent", files: ["virtual-models", "suite/virtual-models"],
    modules: [
      "coding-agent/src/core/model-runtime.ts", "coding-agent/src/core/virtual-models.ts",
      "coding-agent/src/core/sdk.ts", "coding-agent/src/core/agent-session.ts",
      "coding-agent/src/core/session-manager.ts", "ai/src/compat.ts",
    ],
  },
  // Pi supplies the built-in provider definitions and compatible test transports.
  // Kotlin owns the session loop, model catalog, credential resolution and dispatch.
  sdk: {
    package: "coding-agent",
    files: [
      "agent-session-concurrent", "agent-session-stats", "agent-session-retry", "agent-session-auto-compaction-queue",
      "agent-session-dynamic-tools", "sdk-session-manager", "system-prompt-updates", "branch-summary-extensions",
      "model-resolver", "agent-session-runtime-diagnostics", "agent-session-runtime-events", "session-cwd",
      "agent-session-queued-images", "agent-session-dynamic-provider", "sdk-client-identity", "sdk-stream-options", "sdk-skills",
      "suite/agent-session-runtime",
      "suite/regressions/2753-reload-stale-resource-settings",
      "suite/regressions/2860-replaced-session-context",
      "suite/regressions/8724-in-memory-fork-active-tool",
      "suite/regressions/9124-runtime-dispose-tool-settlement",
      "suite/agent-session-retry-events", "suite/agent-session-queue", "suite/lax-message-content",
      "suite/agent-session-tool-orchestration",
      "suite/agent-session-boundaries",
      "suite/regressions/11227-recovery-omits-tool-results",
      "suite/regressions/11264-pi-events-handler-errors",
      "suite/regressions/7193-event-bus-lifecycle",
      "suite/regressions/8964-extension-provider-streaming",
      "suite/regressions/3686-session-name-event",
      "suite/regressions/5109-exclude-tools",
      "suite/regressions/5217-compaction-reason",
      "suite/regressions/5996-session-name-newlines",
      "suite/regressions/5998-blocked-tool-terminate",
      "suite/regressions/6162-extension-active-tools-next-turn",
      "suite/regressions/6324-branch-summary-ambient-auth",
      "suite/regressions/6363-agent-settled-event",
      "suite/regressions/6647-compaction-retries-transient-stream-drop",
      "suite/regressions/6768-copilot-compaction-base-url",
      "suite/regressions/7048-compaction-truncated-summary",
      "suite/regressions/7253-manual-compact-during-response",
      "suite/regressions/8328-zero-usage-auto-compaction",
      "suite/regressions/8537-custom-message-tool-result-ordering",
      "suite/regressions/8935-parallel-preflight-abort",
      "suite/regressions/9221-reload-during-tool",
      "suite/regressions/9340-9777-auto-compaction-cancellation",
      "suite/regressions/pre-prompt-compaction-no-continue",
      "suite/regressions/request-size-overflow",
      "suite/agent-session-bash-persistence",
      "suite/agent-session-compaction",
      "suite/agent-session-compaction-model-overrides",
      "suite/agent-session-extension-usage",
      "suite/agent-session-model-extension",
      "suite/agent-session-prompt",
      "suite/agent-session-tool-result-images",
      "suite/regressions/11451-thinking-level-after-tree-navigation",
      "suite/regressions/11520-sdk-summary-oauth-auth",
      "suite/regressions/12119-copy-after-abort-or-error",
      "suite/regressions/12124-websocket-connection-limit-retry",
      "suite/regressions/12576-tree-summary-selected-user-message",
      "suite/regressions/1717-2113-agent-session-event-settlement",
      "suite/regressions/2023-queued-slash-command-followup",
      "suite/regressions/2835-tools-allowlist-filters-extension-tools",
      "suite/regressions/3317-network-connection-lost-retry",
      "suite/regressions/3688-tree-cancel-compacting",
      "suite/regressions/3982-message-end-cost-override",
      "suite/regressions/6019-explicit-provider-retry-message",
      "suite/regressions/6904-dns-transport-retry",
      "suite/regressions/7150-rpc-prompt-during-compaction",
      "suite/regressions/7290-json-stream-linear",
      "suite/regressions/7911-json-stream-usage",
      "suite/regressions/7925-toolcall-start-metadata",
      "suite/regressions/8409-aborted-tool-auth-setup",
      "suite/regressions/9154-prompt-during-tree-navigation",
      "suite/regressions/9178-tree-during-compaction",
      "suite/regressions/9789-context-handler-system-messages",
      "suite/regressions/tree-during-streaming",
    ],
    modules: ["coding-agent/src/core/agent-session.ts", "coding-agent/src/core/session-manager.ts",
      "coding-agent/src/core/model-resolver.ts", "coding-agent/src/core/agent-session-runtime.ts",
      "coding-agent/src/core/session-cwd.ts", "coding-agent/src/core/model-runtime.ts",
      "coding-agent/src/core/sdk.ts", "coding-agent/src/core/tools/bash.ts",
      "coding-agent/src/core/usage-totals.ts", "coding-agent/src/core/system-prompt.ts",
      "coding-agent/src/core/messages.ts", "coding-agent/src/modes/json-event.ts",
      "coding-agent/src/utils/image-process.ts", "coding-agent/src/utils/tool-result-images.ts"],
  },
  sessions: {
    package: "coding-agent",
    files: [
      ...["build-context", "custom-session-id", "file-operations", "labels", "load-entries",
        "migration", "save-entry", "session-name", "tree-traversal"].map(name => "session-manager/" + name),
      "session-info-modified-timestamp", "usage-totals", "branch-summarization", "compaction", "compaction-serialization", "compaction-nested-calls",
      "compaction-summary-reasoning", "session-context-edit",
      "suite/regressions/7497-session-discovery-symlink", "suite/regressions/8989-fork-compaction-label-boundary",
    ],
    modules: ["coding-agent/src/core/session-manager.ts", "coding-agent/src/core/usage-totals.ts", "coding-agent/src/core/compaction/index.ts",
      "coding-agent/src/core/compaction/utils.ts"],
  },
  tools: {
    package: "coding-agent",
    files: [
      "skills", "prompt-templates", "frontmatter", "system-prompt", "nested-tool-calls",
      "paths", "path-utils", "source-info", "args", "initial-message",
      "grep-operations", "grep-abort-before-spawn", "bash-executor-truncation",
      "find-abort-before-spawn",
      "suite/regressions/12066-find-ancestor-glob",
      "suite/regressions/3302-find-path-glob",
      "suite/regressions/3303-find-nested-gitignore",
      "suite/regressions/5208-late-bash-output",
      "suite/regressions/6104-find-root-relativization",
      "file-mutation-queue", "edit-tool-legacy-input", "edit-tool-diff-before-write", "edit-diff-window",
      "read-streaming", "truncate-surrogates",
    ],
    modules: [
      ...["skills", "prompt-templates", "system-prompt", "nested-tool-calls", "source-info", "bash-executor",
        "tools/file-mutation-queue", "tools/edit", "tools/edit-diff", "tools/read", "tools/write", "tools/truncate",
        "tools/grep", "tools/find", "tools/bash"]
        .map(name => "coding-agent/src/core/" + name + ".ts"),
      "coding-agent/src/core/messages.ts", "coding-agent/src/utils/frontmatter.ts",
      "coding-agent/src/core/tools/path-utils.ts", "coding-agent/src/utils/paths.ts",
      "coding-agent/src/cli/args.ts", "coding-agent/src/cli/initial-message.ts",
    ],
    children: ["edit-diff.ts", "read.ts"],
  },
};

// These files also assert Pi package metadata, the host extension or catalog fixtures.
// Report them separately so their mixed coverage does not increase the primary count.
export const supplementary = {
  // The upstream MCP extension and local transports drive the Kotlin session and registry.
  mcp: {
    package: "coding-agent",
    files: ["suite/agent-session-mcp", "suite/agent-session-mcp-oauth"],
    modules: ["agent-session", "model-runtime", "session-manager", "extensions/loader", "sdk"]
      .map(name => "coding-agent/src/core/" + name + ".ts"),
  },
  // Pi supplies the shell transport, lockfile package and model fixture.
  authStorage: {
    package: "coding-agent",
    files: ["auth-storage"],
    modules: ["coding-agent/src/core/auth-storage.ts"],
  },
  // Pi supplies the OS-specific shell transport and the fixture credential and model stores.
  configValues: {
    package: "coding-agent",
    files: ["resolve-config-value"],
    modules: ["coding-agent/src/core/resolve-config-value.ts"],
  },
  modelRegistry: {
    package: "coding-agent",
    files: ["model-registry"],
    modules: ["coding-agent/src/core/model-runtime.ts", "coding-agent/src/core/model-registry.ts"],
  },
  resources: {
    package: "coding-agent",
    files: ["resource-loader"],
    modules: ["coding-agent/src/core/resource-loader.ts", "coding-agent/src/core/extensions/runner.ts"],
  },
  // The host supplies TypeBox. Extension discovery and dispatch use the Kotlin SDK.
  extensionRunner: {
    package: "coding-agent",
    files: ["extensions-runner", "extensions-input-event", "extensions-discovery",
      "suite/regressions/8092-extension-realpath-jiti"],
    modules: ["coding-agent/src/core/extensions/runner.ts", "coding-agent/src/core/extensions/loader.ts",
      "coding-agent/src/core/session-manager.ts"],
  },
  // Pi supplies AuthStorage and the interactive driver. Both runtime layers use Kotlin.
  oauthShutdown: {
    package: "coding-agent",
    files: ["suite/regressions/11692-dispose-waits-for-oauth-refresh"],
    modules: ["model-runtime", "agent-session-runtime", "session-manager"]
      .map(name => "coding-agent/src/core/" + name + ".ts"),
  },
  // Pi supplies the native providers. Kotlin composes and dispatches them.
  modelProviders: {
    package: "coding-agent",
    files: ["model-runtime-auth-options", "model-runtime-cloudflare-compat", "model-runtime-images",
      "model-runtime-classifiers", "suite/regressions/7301-stalled-availability-refresh"],
    modules: ["coding-agent/src/core/model-runtime.ts"],
  },
  // Pi owns the print and RPC drivers. These exercise the mapped session lifecycle.
  hostModes: {
    package: "coding-agent",
    files: [
      "suite/print-mode-session-start-events",
      "suite/regressions/10470-rpc-session-replacement-start-once",
    ],
    modules: ["coding-agent/src/core/agent-session-runtime.ts", "coding-agent/src/core/session-manager.ts",
      "coding-agent/src/core/model-runtime.ts"],
  },
  // Pi provides the read renderer and shell selection. Tools run in an explicitly granted workspace.
  localTools: {
    package: "coding-agent", files: ["tools"], workspaceTemp: true,
    modules: [
      "coding-agent/src/core/bash-executor.ts",
      ...["bash", "edit", "edit-diff", "file-mutation-queue", "find", "grep", "ls", "path-utils",
        "read", "truncate", "write"].map(name => "coding-agent/src/core/tools/" + name + ".ts"),
    ],
  },
  // Exercises the Kotlin session, nested calls and model context while Pi supplies the sandbox.
  codeMode: {
    package: "coding-agent", files: ["suite/agent-session-codemode"],
    modules: ["coding-agent/src/core/agent-session.ts", "coding-agent/src/core/sdk.ts", "coding-agent/src/core/model-runtime.ts"],
  },
  extensionUi: {
    package: "coding-agent", files: ["suite/regressions/5943-session-start-notify", "suite/regressions/9068-user-bash-fail-closed"],
    modules: ["coding-agent/src/core/agent-session.ts", "coding-agent/src/core/sdk.ts", "coding-agent/src/core/model-runtime.ts"],
  },
  identity: {
    package: "ai", files: ["identity"],
    modules: ["ai/src/utils/identity.ts", "ai/src/api/openai-completions.ts"],
  },
  cacheWarmer: {
    package: "coding-agent", files: ["cache-warmer"],
    modules: ["coding-agent/src/core/cache-warmer.ts"],
  },
  cacheRetention: {
    package: "ai", files: ["cache-retention"],
    modules: ["openai-completions", "anthropic-messages", "openai-responses"]
      .map(name => "ai/src/api/" + name + ".ts"),
  },
};
