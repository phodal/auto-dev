import { agentApi } from "../../agent/js/facade.mjs";
import * as core from "../build/dist/js/developmentLibrary/autodev3-agent.mjs";

export const {
  Agent, DEFAULT_AGENT_IDENTITY, getDefaultStreamFn, setDefaultStreamFn,
  agentLoop, agentLoopContinue, runAgentLoop, runAgentLoopContinue, runToolCall, streamProxy,
} = agentApi(core);
