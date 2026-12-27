import { getEventListeners } from "node:events";
import {
  closeOpenAICodexWebSocketSessions as close, getOpenAICodexWebSocketDebugStats as stats,
  resetOpenAICodexWebSocketDebugStats as reset, stream,
} from "../../ai/js/codex-responses.mjs";

// Exercise the production entry point without the conformance host's product identity.
const model = { id: "local", api: "openai-codex-responses", provider: "fixture", baseUrl: "https://fixture.invalid" };
const options = {
  apiKey: "local-fixture", accountId: "account", transport: "websocket-cached", sessionId: "a",
};
const terminal = { type: "response.completed", response: { id: "id", status: "completed", usage: { total_tokens: 1 } } };
const run = (extra = {}, target = model) => stream(target, { messages: [] }, { ...options, ...extra }).result();

function fixture(onSend, connect = true) {
  const sockets = [];
  const fetch = vi.fn(async () => { throw new Error("No HTTP expected"); });
  vi.stubGlobal("fetch", fetch);
  vi.stubGlobal("WebSocket", class extends EventTarget {
    closed = 0;
    readyState = 0;
    constructor(url, { headers }) {
      super();
      this.url = url;
      this.headers = headers;
      sockets.push(this);
      if (connect) queueMicrotask(() => {
        this.readyState = 1;
        this.dispatchEvent(new Event("open"));
      });
    }
    send(body) { onSend(this, JSON.parse(body)); }
    emit(data) { this.dispatchEvent(new MessageEvent("message", { data: JSON.stringify(data) })); }
    close() { this.closed++; this.readyState = 3; }
  });
  return { sockets, fetch };
}

function released(socket) {
  expect(socket.closed).toBe(1);
  for (const name of ["open", "message", "error", "close"]) expect(getEventListeners(socket, name)).toHaveLength(0);
}

afterEach(() => { close(); reset(); });

it("binds pooled sockets to credentials and detaches per-turn listeners on idle", async () => {
  const { sockets, fetch } = fixture(socket => socket.emit(terminal));
  const controller = new AbortController();
  for (const override of [{}, {}, { apiKey: "rotated-fixture" }, { identity: { client: "other" } }]) {
    const answer = await run({ ...override, signal: controller.signal });
    expect(answer.stopReason).toBe("stop");
    expect(getEventListeners(controller.signal, "abort")).toHaveLength(0);
  }
  expect(sockets).toHaveLength(3);
  expect(sockets[0].headers["user-agent"]).toBe("AutoDev/3");
  expect(sockets[0].headers.originator).toBe("autodev");
  expect(sockets[1].headers.authorization).toBe("Bearer rotated-fixture");
  for (const socket of sockets) {
    expect(socket.url).toBe("wss://fixture.invalid/codex/responses");
    expect(getEventListeners(socket, "message")).toHaveLength(0);
  }
  expect(stats("a")).toMatchObject({ requests: 4, connectionsCreated: 3, connectionsReused: 1 });
  expect(fetch).not.toHaveBeenCalled();
  close("a");
  for (const socket of sockets) released(socket);
  reset("a");
  expect(stats("a")).toBeUndefined();
});

it("releases opening and in-flight sockets when the host closes their session", async () => {
  for (const connected of [false, true]) {
    const sent = Promise.withResolvers();
    const { sockets, fetch } = fixture(() => sent.resolve(), connected);
    const reply = run();
    await vi.waitFor(() => expect(sockets).toHaveLength(1));
    if (connected) await sent.promise;
    close("a");
    expect((await reply).stopReason).toBe("aborted");
    released(sockets[0]);
    expect(fetch).not.toHaveBeenCalled();
  }
});

it("runs the payload hook once across a transport fallback before the first event", async () => {
  let initial;
  const { sockets, fetch } = fixture((socket, body) => {
    initial = body;
    socket.dispatchEvent(new Event("error"));
  });
  fetch.mockImplementation(async () => new Response("data: " + JSON.stringify(terminal) + "\n\n"));
  const onPayload = vi.fn(async body => ({ ...body, metadata: { task: "once" } }));
  expect((await run({ onPayload })).stopReason).toBe("stop");
  expect(onPayload).toHaveBeenCalledTimes(1);
  expect(initial.metadata).toEqual({ task: "once" });
  const { type, ...body } = initial;
  expect(type).toBe("response.create");
  expect(JSON.parse(fetch.mock.calls[0][1].body)).toEqual(body);
  expect(stats("a")).toMatchObject({ sseFallbacks: 1, websocketFailures: 1 });
  released(sockets[0]);
});

it("never replays after a stream observer fails and rejects credential-bearing endpoints", async () => {
  const { sockets, fetch } = fixture(socket => socket.emit(terminal));
  const answer = await run({ onProviderStreamEvent() { throw new Error(options.apiKey); } });
  expect(answer.stopReason).toBe("error");
  expect(JSON.stringify(answer)).not.toContain(options.apiKey);
  released(sockets[0]);
  for (const baseUrl of ["https://value@fixture.invalid", "https://fixture.invalid/path?key=value"]) {
    expect((await run({}, { ...model, baseUrl })).stopReason).toBe("error");
  }
  expect(sockets).toHaveLength(1);
  expect(fetch).not.toHaveBeenCalled();
});
