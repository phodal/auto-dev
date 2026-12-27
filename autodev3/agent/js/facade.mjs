// Each reader can close independently while sharing the Kotlin FIFO.
function iterable(stream, start) {
  stream[Symbol.asyncIterator] = async function* () {
    while (true) {
      const item = await stream.next();
      if (item.done) return;
      yield item.value;
    }
  };
  // Iteration alone is sufficient to observe a failure. Keep the original result promise intact.
  stream.result().catch(() => {});
  start(event => stream.push(event)).then(result => stream.end(result), error => stream.fail(error));
  return stream;
}

// Keep the session and its agent on the same Kotlin runtime when linking ES libraries.
export function agentApi(core) {
  const { setDefaultStreamFn, getDefaultStreamFn, runToolCall } = core;
  const DEFAULT_AGENT_IDENTITY = core.DEFAULT_AGENT_IDENTITY.get();

  const runAgentLoop = core.jsRunAgentLoop;
  function runAgentLoopContinue(context, config, emit, signal, streamFn) {
    return runAgentLoop(null, context, config, emit, signal, streamFn);
  }
  function agentLoop(prompts, context, config, signal, streamFn) {
    return iterable(core.jsAgentEvents(), emit => runAgentLoop(prompts, context, config, emit, signal, streamFn));
  }
  function agentLoopContinue(context, config, signal, streamFn) {
    core.jsCheckContinuation(context);
    return iterable(core.jsAgentEvents(), emit => runAgentLoopContinue(context, config, emit, signal, streamFn));
  }
  function streamProxy(model, context, options) {
    return iterable(core.jsProxyEvents(), async emit => {
      try {
        await core.jsRunProxy(model, context, options, emit);
      } catch {
        emit({ type: "error", reason: "error", error: {
          role: "assistant", content: [], api: model?.api, provider: model?.provider, model: model?.id,
          timestamp: Date.now(), stopReason: "error", errorMessage: "Invalid proxy request",
        } });
      }
    });
  }

  class Agent extends core.JsAgent {
    constructor(options = {}) {
      options ??= {};
      super({
        ...options,
        streamFunction: options.streamFn ?? getDefaultStreamFn(),
        transport: options.transport ?? "auto",
        toolExecution: options.toolExecution ?? "parallel",
      });
    }
    continue() { return this.resume(); }
  }

  // Pi exposes the callbacks and request options as replaceable instance properties.
  for (const field of [
    "convertToLlm", "transformContext", "streamFunction", "getApiKey", "onPayload",
    "onResponse", "onProviderStreamEvent", "beforeToolCall", "afterToolCall",
    "missingToolError", "prepareNextTurn", "prepareNextTurnWithContext", "prepareRequest",
    "finishTurn", "sessionId", "thinkingBudgets", "transport", "maxRetryDelayMs",
    "toolExecution", "identity",
  ]) {
    Object.defineProperty(Agent.prototype, field, {
      get() { return this.options[field]; },
      set(value) { this.options[field] = value; },
    });
  }
  return { Agent, DEFAULT_AGENT_IDENTITY, getDefaultStreamFn, setDefaultStreamFn, agentLoop, agentLoopContinue, runAgentLoop, runAgentLoopContinue, runToolCall, streamProxy };
}
