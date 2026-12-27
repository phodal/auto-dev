// A Pi-style extension factory. Only the explicit host grant makes this tool available.
export default function register(api) {
  api.registerTool({
    name: "workspace_name",
    label: "Workspace",
    description: "Get the name of the current workspace",
    parameters: { type: "object", properties: {}, additionalProperties: false },
    async execute(id, args, signal, update, context) {
      signal.throwIfAborted();
      const text = context.cwd.split(/[\\/]/).filter(Boolean).at(-1) ?? context.cwd;
      update({ content: [{ type: "text", text: "Reading workspace name" }], details: {} });
      return { content: [{ type: "text", text }], details: {} };
    },
  });
}
