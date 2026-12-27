import * as sdk from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

function promptApi(defaultTools, presentation) {
  const loadout = input => input.selectedTools == null ? { ...input, selectedTools: defaultTools } : input;
  return {
    presentation,
    buildSystemPrompt: input => sdk.jsBuildSystemPrompt(loadout(input), presentation),
    buildSystemPromptState: input => sdk.jsBuildSystemPromptState(loadout(input), presentation),
    buildSystemPromptSections: input => sdk.jsBuildSystemPromptSections(loadout(input), presentation),
    diffSystemPromptSections: sdk.jsDiffSystemPromptSections,

    // Extensions can edit their own copy before handing it to the builder.
    normalizeBuildSystemPromptOptions(input) {
      return {
        customPrompt: input.customPrompt,
        forceSystemPrompt: input.forceSystemPrompt,
        selectedTools: [...loadout(input).selectedTools],
        hiddenTools: [...(input.hiddenTools ?? [])],
        toolSnippets: { ...input.toolSnippets },
        toolGuidelines: Object.fromEntries(
          Object.entries(input.toolGuidelines ?? {}).map(([name, rules]) => [name, [...rules]]),
        ),
        promptGuidelines: [...(input.promptGuidelines ?? [])],
        appendSystemPrompt: input.appendSystemPrompt ?? "",
        sections: { ...input.sections },
        model: input.model && { ...input.model },
        cwd: input.cwd,
        contextFiles: (input.contextFiles ?? []).map(file => ({ ...file })),
        skills: (input.skills ?? []).map(skill => ({ ...skill })),
      };
    },
  };
}

export const {
  buildSystemPrompt,
  buildSystemPromptState,
  buildSystemPromptSections,
  diffSystemPromptSections,
  normalizeBuildSystemPromptOptions,
} = promptApi([]);

// Pi 1.12.0 compatibility only. The host resolves these paths against the actual Pi package.
export function withPiPrompt({ readmePath, docsPath, examplesPath }) {
  if (![readmePath, docsPath, examplesPath].every(path => typeof path === "string" && path.trim())) {
    throw new TypeError("Pi compatibility requires readmePath, docsPath and examplesPath");
  }
  return promptApi(["read", "bash", "edit", "write"], {
    preamble: "You are a coding assistant running inside pi, a coding agent harness. Help users inspect files, run commands, and modify code.",
    toolsNote: "Additional tools may be available.",
    docs: `Pi documentation (read only when the user asks about the harness itself, its SDK, extensions, themes, skills, or TUI):
- Main documentation: ${readmePath}
- Additional docs: ${docsPath}
- Examples: ${examplesPath} (extensions, custom tools, SDK)
- When reading pi docs or examples, resolve docs/... under Additional docs and examples/... under Examples, not the current working directory
- When asked about: extensions (docs/extensions.md, examples/extensions/), themes (docs/themes.md), skills (docs/skills.md), prompt templates (docs/prompt-templates.md), TUI components (docs/tui.md), keybindings (docs/keybindings.md), SDK integrations (docs/sdk.md), custom providers (docs/custom-provider.md), adding models (docs/models.md), packages (docs/packages.md), environment variables (docs/environment-variables.md), MCP servers (docs/mcp.md), codemode scripts and non-LLM models such as classifiers and image models (docs/codemode.md)
- Before implementing harness changes, read the relevant docs and examples in full, following related cross-references.`,
  });
}
