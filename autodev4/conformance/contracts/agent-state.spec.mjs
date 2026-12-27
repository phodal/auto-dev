import { Agent as PiAgent } from "autodev-agent-oracle";
import { Agent as KotlinAgent } from "../../agent/js/index.mjs";
import { registerAgentState } from "./agent-state.mjs";

describe("Pi Agent", () => registerAgentState(it, PiAgent));
describe("Kotlin Agent", () => registerAgentState(it, KotlinAgent));
