import { getAgentDir } from "@earendil-works/pi-coding-agent";

// Trusted local module. The host binds getAgentDir through sdkImport.
export default function local(pi) {
  const agentDir = getAgentDir();
  pi.registerCommand("hello", {
    description: "Report the bound agent directory",
    async handler(args, ctx) {
      ctx.ui?.notify?.(agentDir + ":" + (args || ctx.cwd));
    },
  });
  pi.on("input", async event => ({
    action: "transform",
    text: agentDir + "|" + event.text,
  }));
}
