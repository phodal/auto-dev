import { test } from "node:test";
import { Agent } from "../agent/js/index.mjs";
import { registerAgentState } from "./contracts/agent-state.mjs";

registerAgentState(test, Agent);
