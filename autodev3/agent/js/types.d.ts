import type { Static } from "@earendil-works/pi-schema";

/** Type-only inference for the Pi-compatible JavaScript boundary. Validation is implemented in commonMain. */
export type AgentToolParams<Schema> = 0 extends (1 & Schema) ? any : Static<Schema>;

export interface AgentToolResult<Details = unknown> {
  content: Array<{ type: "text"; text: string } | { type: "image"; data: string; mimeType: string }>;
  details: Details;
  usage?: object;
  isError?: boolean;
  terminate?: boolean;
  structuredContent?: unknown;
}

export interface AgentTool<Schema extends object = object, Details = unknown> {
  name: string;
  label: string;
  description: string;
  parameters: Schema;
  constrainedSampling?: false | { type: "json_schema"; strict: "prefer" | "require" }
    | { type: "grammar"; variants: Record<string, unknown> };
  outputSchema?: object;
  executionMode?: "sequential" | "parallel";
  replay?: "never" | "safe";
  prepareArguments?(args: unknown): AgentToolParams<Schema>;
  execute(
    id: string, params: AgentToolParams<Schema>, signal?: AbortSignal,
    update?: (partial: AgentToolResult<Details>) => void
  ): Promise<AgentToolResult<Details>>;
}
