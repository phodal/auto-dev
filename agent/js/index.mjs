import { agentApi } from "./facade.mjs";
import * as core from "../../js-sdk/runtime/agent.mjs";

export const {
  Agent, DEFAULT_AGENT_IDENTITY, getDefaultStreamFn, setDefaultStreamFn,
  agentLoop, agentLoopContinue, runAgentLoop, runAgentLoopContinue, runToolCall, streamProxy,
} = agentApi(core);
