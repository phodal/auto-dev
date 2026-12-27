import {
  createExtensionRuntime,
  type ExtensionAPI, type ExtensionFactory, type McpHttpServerConfig, type McpOAuthConfig,
  type McpServerConfig, type McpServersChangeEvent, type McpStdioServerConfig, type PendingNamespace,
  type RegisteredMcpServer, type ToolNamespace,
} from "../../coding-agent/js/extensions.mjs";

const http: McpHttpServerConfig = {
  url: "https://mcp.test/docs",
  headers: { Authorization: "Bearer docs" },
  oauth: { clientRegistration: "cimd", callbackUrl: "http://127.0.0.1/callback" },
  auth: { provider: "corp" },
  exposure: "direct",
  toolExposure: { search: "hidden" },
  protocol: "auto",
};
const stdio: McpStdioServerConfig = {
  command: "docs-server", args: ["--stdio"], env: { DOCS: "1" }, cwd: "/workspace",
  exposure: "codemode", timeout: 30, enabled: true, description: "Docs",
};
const oauth: McpOAuthConfig = { clientId: "docs", callbackPort: 8787, scope: "mcp" };
const namespace: ToolNamespace = { name: "mcp__docs", aliases: ["docs"], description: "Docs tools" };

const factory: ExtensionFactory = pi => {
  pi.registerMcpServer("plugin", { url: "http://plugin.invalid", exposure: "direct" });
  pi.registerMcpServer("late", { url: "http://late.invalid" });
  pi.unregisterMcpServer("late");
  pi.registerMcpServer("docs", http);
  pi.registerMcpServer("local", stdio);
  pi.registerMcpServer("oauth", { url: "https://mcp.test/oauth", oauth });
  const listed: RegisteredMcpServer[] = pi.getMcpServers();
  listed.map(server => {
    server.name.toUpperCase();
    server.extensionPath.toUpperCase();
    if ("url" in server.config) server.config.url.toUpperCase();
    if ("command" in server.config) server.config.command.toUpperCase();
    server.config.exposure?.toUpperCase();
  });
  pi.unregisterMcpServer("docs");
  pi.on("mcp_servers_change", (event, ctx) => {
    event.type satisfies "mcp_servers_change";
    event.servers.map(server => server.name.toUpperCase());
    ctx.cwd.toUpperCase();
    // @ts-expect-error Change events carry servers, not a session reason.
    event.reason;
  });
  pi.registerPendingNamespace(namespace, Promise.resolve());
  pi.getPendingNamespaces().map(entry => {
    entry.namespace.name.toUpperCase();
    entry.ready.then(() => undefined);
  });
};

export function checkMcpTypes(pi: ExtensionAPI) {
  factory(pi);
  const runtime = createExtensionRuntime();
  runtime.mcpServers.list().map(server => server.name);
  runtime.pendingNamespaces.get("mcp__docs")?.ready;
  const change: McpServersChangeEvent = { type: "mcp_servers_change", servers: pi.getMcpServers() };
  const pending: PendingNamespace = { namespace, ready: Promise.resolve() };
  const config: McpServerConfig = http;

  // @ts-expect-error registerMcpServer needs a config object.
  pi.registerMcpServer("docs");
  // @ts-expect-error HTTP servers need a string url.
  pi.registerMcpServer("docs", { url: 1 });
  // @ts-expect-error stdio servers need a command.
  pi.registerMcpServer("local", { args: ["--stdio"] });
  // @ts-expect-error MCP exposure is a closed set and does not include model-only.
  pi.registerMcpServer("docs", { url: "https://mcp.test", exposure: "model-only" });
  // @ts-expect-error Validated configs use resolved exposure names.
  pi.registerMcpServer("docs", { url: "https://mcp.test", exposure: "codemode-deferred" });
  // @ts-expect-error Legacy SSE is not a supported transport type.
  pi.registerMcpServer("sse", { type: "sse", url: "https://mcp.test/sse" });
  // @ts-expect-error Protocol is auto or the stateless revision.
  pi.registerMcpServer("docs", { url: "https://mcp.test", protocol: "2024-11-05" });
  // @ts-expect-error OAuth client registration is a closed set.
  pi.registerMcpServer("docs", { url: "https://mcp.test", oauth: { clientRegistration: "manual" } });
  // @ts-expect-error getMcpServers returns registered servers.
  pi.getMcpServers() satisfies string[];
  // @ts-expect-error Unknown event names are not part of Subscribe.
  pi.on("mcp_servers_changed", () => {});
  // @ts-expect-error Pending namespaces need a ToolNamespace with a name.
  pi.registerPendingNamespace({ description: "Docs" }, Promise.resolve());
  return { change, pending, config };
}
