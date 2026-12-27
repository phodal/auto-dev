// File lists are explicit for partial Pi packages. All tests within each selected file run unchanged.
export const suites = {
  agent: {
    package: "agent",
    files: ["agent", "agent-loop", "e2e", "proxy"],
    modules: ["agent/src/index.ts", "agent/src/agent-loop.ts", "agent/src/proxy.ts"],
  },
  ai: {
    package: "ai",
    files: ["json-parse", "streaming-json", "text", "sse", "event-stream", "system-message-replay",
      "validation", "validation-probes", "retry", "clamp-max-tokens", "context-estimate",
      "overflow", "transform-messages-copilot-openai-to-anthropic", "transform-messages-cross-model-thinking"],
    modules: ["ai/src/utils/json-parse.ts", "ai/src/utils/streaming-json.ts", "ai/src/utils/text.ts",
      "ai/src/utils/sse.ts", "ai/src/utils/event-stream.ts",
      "ai/src/utils/transcript.ts", "ai/src/utils/validation.ts", "ai/src/utils/retry.ts",
      "ai/src/api/simple-options.ts", "ai/src/utils/estimate.ts", "ai/src/utils/overflow.ts", "ai/src/api/transform-messages.ts"],
  },
  sdk: {
    package: "coding-agent",
    files: [
      "agent-session-concurrent", "agent-session-stats", "agent-session-retry", "agent-session-auto-compaction-queue",
      "agent-session-dynamic-tools", "sdk-session-manager", "system-prompt-updates",
      "suite/agent-session-retry-events", "suite/agent-session-queue", "suite/lax-message-content",
      "suite/agent-session-tool-orchestration",
    ],
    modules: ["coding-agent/src/core/agent-session.ts", "coding-agent/src/core/session-manager.ts",
      "coding-agent/src/core/sdk.ts", "coding-agent/src/core/tools/bash.ts",
      "coding-agent/src/core/usage-totals.ts", "coding-agent/src/core/system-prompt.ts"],
  },
  sessions: {
    package: "coding-agent",
    files: [
      ...["build-context", "custom-session-id", "file-operations", "labels", "load-entries",
        "migration", "save-entry", "session-name", "tree-traversal"].map(name => "session-manager/" + name),
      "usage-totals", "branch-summarization", "compaction", "compaction-serialization", "compaction-nested-calls",
      "compaction-summary-reasoning", "session-context-edit",
    ],
    modules: ["coding-agent/src/core/session-manager.ts", "coding-agent/src/core/usage-totals.ts", "coding-agent/src/core/compaction/index.ts",
      "coding-agent/src/core/compaction/utils.ts"],
  },
  tools: {
    package: "coding-agent",
    files: [
      "skills", "prompt-templates", "frontmatter", "system-prompt", "nested-tool-calls",
      "grep-operations", "grep-abort-before-spawn",
      "file-mutation-queue", "edit-tool-legacy-input", "edit-tool-diff-before-write", "edit-diff-window",
      "read-streaming", "truncate-surrogates",
    ],
    modules: [
      ...["skills", "prompt-templates", "system-prompt", "nested-tool-calls", "source-info",
        "tools/file-mutation-queue", "tools/edit", "tools/edit-diff", "tools/read", "tools/write", "tools/truncate", "tools/grep"]
        .map(name => "coding-agent/src/core/" + name + ".ts"),
      "coding-agent/src/utils/frontmatter.ts",
    ],
    children: ["edit-diff.ts", "read.ts"],
  },
};
