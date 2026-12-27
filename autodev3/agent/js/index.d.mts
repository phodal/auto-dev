import type {
  AgentContext, AgentEvent, AgentEventSink, AgentLoopConfig, AgentMessage, AgentOptions,
  AgentState, AgentToolCall, AgentToolCallOutcome, AssistantMessageEventStream, ResultStream,
  ClientIdentity, ImageContent, Model, ProxyStreamOptions, QueueMode, RunToolCallOptions,
  StreamFn, ToolExecutionMode, TranscriptContext, Transport,
} from "./types.js";

export type * from "./types.js";

export declare const DEFAULT_AGENT_IDENTITY: ClientIdentity;
export declare function getDefaultStreamFn(): StreamFn;
export declare function setDefaultStreamFn(streamFn: StreamFn | undefined): void;

// The facade forwards mutable request options, but exposes streamFn as streamFunction.
export interface Agent extends Omit<AgentOptions, "initialState" | "streamFn"> {
  convertToLlm: AgentLoopConfig["convertToLlm"];
  streamFunction: StreamFn;
  transport: Transport;
  toolExecution: ToolExecutionMode;
  steeringMode: QueueMode;
  followUpMode: QueueMode;
}

export declare class Agent {
  constructor(options?: AgentOptions | null);
  readonly state: AgentState;
  readonly signal: AbortSignal | undefined;
  subscribe(listener: (event: AgentEvent, signal: AbortSignal) => void | Promise<void>): () => void;
  steer(message: AgentMessage): void;
  followUp(message: AgentMessage): void;
  clearSteeringQueue(): void;
  clearFollowUpQueue(): void;
  clearAllQueues(): void;
  hasQueuedMessages(): boolean;
  peekQueuedMessages(): AgentMessage[];
  abort(): void;
  waitForIdle(): Promise<void>;
  reset(): void;
  prompt(message: AgentMessage | AgentMessage[]): Promise<void>;
  prompt(input: string, images?: ImageContent[]): Promise<void>;
  continue(): Promise<void>;
}

export declare function agentLoop(
  prompts: AgentMessage[], context: AgentContext, config: AgentLoopConfig,
  signal?: AbortSignal, streamFn?: StreamFn
): ResultStream<AgentEvent, AgentMessage[]>;

export declare function agentLoopContinue(
  context: AgentContext, config: AgentLoopConfig, signal?: AbortSignal, streamFn?: StreamFn
): ResultStream<AgentEvent, AgentMessage[]>;

export declare function runAgentLoop(
  prompts: AgentMessage[], context: AgentContext, config: AgentLoopConfig, emit: AgentEventSink,
  signal?: AbortSignal, streamFn?: StreamFn
): Promise<AgentMessage[]>;

export declare function runAgentLoopContinue(
  context: AgentContext, config: AgentLoopConfig, emit: AgentEventSink,
  signal?: AbortSignal, streamFn?: StreamFn
): Promise<AgentMessage[]>;

export declare function runToolCall(
  toolCall: AgentToolCall, options: RunToolCallOptions
): Promise<AgentToolCallOutcome>;

export declare function streamProxy(
  model: Model, context: TranscriptContext, options: ProxyStreamOptions
): AssistantMessageEventStream;
