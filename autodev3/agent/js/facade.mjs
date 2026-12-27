// Adapt the suspending Kotlin event sink to a single-consumer AsyncIterable.
function iterable(start) {
  const queue = [];
  const waiting = [];
  let done = false;
  let failure;
  const result = start(value => {
    const item = { done: false, value };
    if (waiting.length) waiting.shift().resolve(item);
    else queue.push(item);
  });
  function finish(error) {
    done = true;
    failure = error;
    for (const waiter of waiting) error ? waiter.reject(error) : waiter.resolve({ done });
    waiting.length = 0;
  }
  result.then(() => finish(), finish);
  return {
    result: () => result,
    [Symbol.asyncIterator]() { return this; },
    async next() {
      if (queue.length) return queue.shift();
      if (failure) throw failure;
      if (done) return { done };
      return new Promise((resolve, reject) => waiting.push({ resolve, reject }));
    },
  };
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
    return iterable(emit => runAgentLoop(prompts, context, config, emit, signal, streamFn));
  }
  function agentLoopContinue(context, config, signal, streamFn) {
    core.jsCheckContinuation(context);
    return iterable(emit => runAgentLoopContinue(context, config, emit, signal, streamFn));
  }
  function streamProxy(model, context, options) {
    return iterable(emit => core.jsRunProxy(model, context, options, emit));
  }

  class Agent extends core.JsAgent {
    constructor(options = {}) {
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
