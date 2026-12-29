import assert from "node:assert/strict";

const model = { id: "unit", provider: "local", api: "test" };
const user = content => ({ role: "user", content, timestamp: 1 });
const reply = (content = [{ type: "text", text: "ok" }], stopReason = "stop") => ({
  role: "assistant", content, stopReason, timestamp: 2, model: model.id, provider: model.provider, api: model.api,
});

function stream(message = reply()) {
  return {
    async *[Symbol.asyncIterator]() {
      yield { type: "start", partial: message };
      yield { type: "done", reason: message.stopReason, message };
    },
    async result() { return message; },
  };
}

export function registerAgentState(test, Agent) {
  for (const boundary of ["agent_start", "turn_start", "message_end"]) {
    test("an injected provider settles an abort at " + boundary, async () => {
      const calls = [];
      const agent = new Agent({
        initialState: { model },
        transformContext: (messages, signal) => { calls.push(["transform", signal.aborted]); return messages; },
        convertToLlm: messages => { calls.push(["convert"]); return messages; },
        getApiKey: () => { calls.push(["key"]); return undefined; },
        streamFn: (_, __, options) => {
          calls.push(["stream", options.signal.aborted]);
          return stream({ ...reply([], "aborted"), errorMessage: "cancelled by provider" });
        },
      });
      agent.subscribe(event => {
        if (event.type === boundary && (event.type !== "message_end" || event.message.role === "user")) agent.abort();
      });
      await agent.prompt("go");
      assert.deepEqual(calls, [["transform", true], ["convert"], ["key"], ["stream", true]]);
      assert.equal(agent.state.messages.at(-1).errorMessage, "cancelled by provider");
    });
  }

  test("streaming state points to the current frame, including equal consecutive partials", async () => {
    const draft = reply();
    const agent = new Agent({ streamFn: () => ({
      async *[Symbol.asyncIterator]() {
        yield { type: "start", partial: draft };
        yield { type: "text_delta", delta: "", contentIndex: 0, partial: { ...draft } };
        yield { type: "done", reason: "stop", message: draft };
      },
      async result() { return draft; },
    }) });
    const observed = [];
    agent.subscribe(event => {
      if (event.type === "message_start" || event.type === "message_update") {
        observed.push(agent.state.streamingMessage === event.message);
      }
    });
    await agent.prompt("go");
    assert.deepEqual(observed, [true, true, true]);
    assert.equal(agent.state.streamingMessage, undefined);
  });

  test("the public default converter filters host roles and preserves message references", () => {
    const agent = new Agent({ streamFn: () => stream() });
    assert.deepEqual(agent.state.model, {
      id: "unknown", provider: "unknown", name: "unknown", api: "unknown", input: [],
      baseUrl: "", reasoning: false, maxTokens: 0, contextWindow: 0,
      cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 },
    });
    const transcript = [{ role: "system" }, user("one"), reply(), { role: "toolResult" }];
    const converted = agent.convertToLlm([...transcript, { role: "private" }]);
    assert.deepEqual(converted, transcript);
    converted.forEach((value, index) => assert.equal(value, transcript[index]));
  });

  test("delivery uses one event and a live, insertion-ordered set of listeners", async () => {
    const agent = new Agent({ streamFn: () => stream() });
    const seen = [];
    const added = event => { if (event.type === "agent_start") seen.push(["added", event]); };
    const first = async event => {
      if (event.type !== "agent_start") return;
      await Promise.resolve();
      seen.push(["first", event]);
      remove();
      agent.subscribe(added);
    };
    agent.subscribe(first);
    agent.subscribe(first);
    const remove = agent.subscribe(event => seen.push(["removed", event]));
    agent.subscribe(event => { if (event.type === "agent_start") seen.push(["last", event]); });
    await agent.prompt("hi");
    assert.deepEqual(seen.map(([label]) => label), ["first", "last", "added"]);
    assert.equal(new Set(seen.map(([, event]) => event)).size, 1);
  });

  test("idle belongs to one run and includes all final listeners, even after abort", async () => {
    const agent = new Agent({ streamFn: () => stream() });
    const entered = Promise.withResolvers();
    const finish = Promise.withResolvers();
    const remove = agent.subscribe(async (event, signal) => {
      if (event.type === "agent_end") {
        entered.resolve(signal);
        await finish.promise;
      }
    });
    const run = agent.prompt("start");
    const idle = agent.waitForIdle();
    const signal = await entered.promise;
    try {
      assert.equal(agent.signal, signal);
      assert.ok(agent.waitForIdle() === idle);
      assert.equal(agent.state.isStreaming, true);
      agent.abort();
      assert.equal(signal.aborted, true);
      await assert.rejects(agent.prompt(null), /already processing a prompt/);
      await assert.rejects(agent.continue(), /before continuing/);
      assert.throws(() => agent.reset(), /before resetting/);
    } finally {
      remove();
      finish.resolve();
      await idle;
      await run;
    }
    assert.equal(agent.signal, undefined);
    assert.equal(agent.state.isStreaming, false);
    const next = agent.prompt("next");
    assert.ok(agent.waitForIdle() !== idle);
    assert.equal(agent.signal.aborted, false);
    await next;
    assert.equal(signal.aborted, true);
  });

  test("text prompts retain the original images while copying the list", async () => {
    let sent;
    const agent = new Agent({ streamFn: (_, context) => { sent = context.messages; return stream(); } });
    const image = { type: "image", mimeType: "image/png", data: "YWJj" };
    const images = [image];
    const run = agent.prompt("look", images);
    images.length = 0;
    await run;
    assert.equal(sent[0], agent.state.messages[0]);
    assert.equal(sent[0].content[1], image);
  });

  test("provider parameters exclude construction state, private options and the stream itself", async () => {
    let params;
    const agent = new Agent({
      initialState: { model, messages: [{ role: "private", content: "host only" }] },
      sessionId: "one", thinkingBudgets: { high: 3200 }, maxRetryDelayMs: 321,
      privateToken: "host-only", streamFn: (_, __, options) => { params = options; return stream(); },
    });
    await agent.prompt("go");
    assert.equal(params.sessionId, "one");
    assert.equal(params.maxRetryDelayMs, 321);
    assert.deepEqual(params.thinkingBudgets, { high: 3200 });
    for (const key of ["initialState", "privateToken", "streamFn", "streamFunction"]) {
      assert.equal(Object.hasOwn(params, key), false, key);
    }
  });

  test("turn preparation is replaceable while request settings are frozen until the next run", async () => {
    const seen = [];
    const prepared = [];
    const agent = new Agent({
      sessionId: "first",
      prepareNextTurn: () => { prepared.push("old"); },
      streamFn: (_, __, options) => {
        seen.push(options.sessionId);
        if (seen.length === 1) {
          agent.sessionId = "next";
          agent.prepareNextTurnWithContext = (turn, signal) => {
            prepared.push([turn.message.stopReason, signal === agent.signal]);
          };
        }
        return stream();
      },
    });
    agent.followUp(user("again"));
    await agent.prompt("first");
    await agent.prompt("new");
    assert.deepEqual(seen, ["first", "first", "next"]);
    assert.deepEqual(prepared, [["stop", true]]);
  });

  test("a continuation consumes exactly one steering batch before later steering and follow-ups", async () => {
    const prompts = [];
    const agent = new Agent({
      initialState: { messages: [reply()] }, followUpMode: "all",
      streamFn: (_, context) => {
        prompts.push(context.messages.filter(m => m.role === "user").map(m => m.content));
        return stream();
      },
    });
    agent.steer(user("a"));
    agent.steer(user("b"));
    agent.followUp(user("c"));
    agent.followUp(user("d"));
    agent.peekQueuedMessages().length = 0;
    await agent.continue();
    assert.deepEqual(prompts, [["a"], ["a", "b"], ["a", "b", "c", "d"]]);
    assert.equal(agent.hasQueuedMessages(), false);
    await assert.rejects(agent.continue(), /Cannot continue from message role: assistant/);
    assert.equal(agent.signal, undefined);
  });

  test("pending tool ids are stable snapshots replaced only at tool boundaries and cleanup", async () => {
    const tool = { name: "noop", label: "noop", description: "", parameters: { type: "object", properties: {} },
      execute: async () => ({ content: [], details: {} }) };
    const call = { type: "toolCall", id: "call", name: "noop", arguments: {} };
    let turns = 0;
    const agent = new Agent({ initialState: { model, tools: [tool] },
      streamFn: () => stream(++turns === 1 ? reply([call], "toolUse") : reply()) });
    const snapshots = [agent.state.pendingToolCalls];
    agent.subscribe(() => {
      const ids = agent.state.pendingToolCalls;
      if (snapshots.at(-1) !== ids) snapshots.push(ids);
    });
    await agent.prompt("go");
    assert.deepEqual(snapshots.map(ids => [...ids]), [[], ["call"], []]);
    assert.notEqual(agent.state.pendingToolCalls, snapshots.at(-1));
    const previous = agent.state.pendingToolCalls;
    agent.reset();
    assert.notEqual(agent.state.pendingToolCalls, previous);
  });

  test("a rejecting listener settles the standalone run with an assistant error and can recover", async () => {
    const agent = new Agent({ initialState: { model }, streamFn: () => stream() });
    const events = [];
    const remove = agent.subscribe(async event => {
      events.push(event.type);
      if (event.type === "turn_start") throw new Error("listener failed");
    });
    await agent.prompt("first");
    remove();
    assert.deepEqual(events, ["agent_start", "turn_start", "message_start", "message_end", "turn_end", "agent_end"]);
    assert.equal(agent.state.errorMessage, "listener failed");
    assert.equal(agent.state.messages.at(-1).stopReason, "error");
    await agent.prompt("retry");
    assert.equal(agent.state.errorMessage, undefined);
  });

  test("synchronous subscriptions still yield in order before the next listener", async () => {
    const agent = new Agent({ streamFn: () => stream() });
    const seen = [];
    agent.subscribe(event => {
      if (event.type !== "agent_start") return;
      seen.push("start");
      queueMicrotask(() => {
        seen.push("microtask");
        remove();
      });
    });
    const remove = agent.subscribe(event => seen.push(event.type));
    await agent.prompt("go");
    assert.deepEqual(seen, ["start", "microtask"]);
  });

  test("inputs queued immediately after prompt join the initial request", async () => {
    const contexts = [];
    const agent = new Agent({ streamFn: (_, context) => {
      contexts.push(context.messages.filter(m => m.role === "user").map(m => m.content));
      return stream();
    } });
    const run = agent.prompt(user("initial"));
    agent.steer(user("priority"));
    await run;
    assert.deepEqual(contexts, [["initial", "priority"]]);
  });

  test("an invalid continuation does not change state or consume input", async () => {
    const agent = new Agent({ initialState: { systemPrompt: "only a prompt" }, streamFn: () => stream() });
    const before = agent.state.pendingToolCalls;
    const input = user("queued");
    agent.steer(input);
    await assert.rejects(agent.continue(), /No messages to continue from/);
    assert.equal(agent.state.pendingToolCalls, before);
    assert.equal(agent.peekQueuedMessages()[0], input);
    assert.equal(agent.state.isStreaming, false);
  });

  test("synchronous hook errors use the selected model and still publish a final event", async () => {
    for (const key of ["transformContext", "convertToLlm", "prepareRequest", "finishTurn", "getApiKey", "prepareNextTurn"]) {
      const seen = [];
      const agent = new Agent({
        initialState: { model }, streamFn: () => stream(),
        [key]: () => {
          agent.state.model = { ...model, id: "changed" };
          throw new Error(key);
        },
      });
      if (key === "prepareNextTurn") agent.followUp(user("next"));
      agent.subscribe(event => seen.push(event.type));
      await agent.prompt(key);
      const failure = agent.state.messages.at(-1);
      assert.equal(failure.errorMessage, key);
      assert.equal(failure.model, "changed", key);
      assert.equal(seen.at(-1), "agent_end");
      assert.equal(agent.signal, undefined);
    }
  });

  test("errors during failure delivery reject once and release idle waiters", async () => {
    const agent = new Agent({ streamFn: () => stream() });
    const second = new Error("second");
    const remove = agent.subscribe(event => {
      if (event.type === "agent_start") throw new Error("first");
      if (event.type === "message_start") throw second;
    });
    const run = agent.prompt("one");
    const idle = agent.waitForIdle();
    assert.equal(agent.state.isStreaming, true);
    await assert.rejects(run, error => error === second);
    await idle;
    assert.equal(agent.signal, undefined);
    assert.equal(agent.state.messages.length, 0);
    remove();
    await agent.prompt("two");
    assert.equal(agent.state.messages.at(-1).stopReason, "stop");
  });

  test("equal replacements keep the new message objects in the request snapshot", async () => {
    let sent;
    const previous = user("one");
    const next = { ...previous };
    const agent = new Agent({
      initialState: { messages: [previous] },
      streamFn: (_, context) => { sent = context.messages; return stream(); },
    });
    const supplied = [next];
    agent.state.messages = supplied;
    supplied.length = 0;
    const run = agent.prompt(user("two"));
    agent.state.messages = [];
    await run;
    assert.equal(sent[0], next);
    assert.deepEqual(agent.state.messages.map(m => m.role), ["user", "assistant"]);
  });

  test("non-Error callback failures settle and keep the reported value", async () => {
    const agent = new Agent({ streamFn: () => stream(), transformContext: () => { throw "no context"; } });
    await agent.prompt("one");
    assert.equal(agent.state.errorMessage, "no context");
    agent.transformContext = undefined;
    agent.subscribe(event => { if (event.type === "turn_start") return Promise.reject("no turn"); });
    await agent.prompt("two");
    assert.equal(agent.state.errorMessage, "no turn");
    assert.equal(agent.state.isStreaming, false);
  });
}
