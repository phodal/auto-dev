import { createEventBus } from "../../../build/pi-reference/packages/coding-agent/src/core/event-bus.ts";
import {
  createExtensionRuntime as createPiRuntime, loadExtensionFromFactory as loadPiFactory,
} from "../../../build/pi-reference/packages/coding-agent/src/core/extensions/loader.ts";
import {
  createExtensionResourceLoader, createExtensionRuntime as createKotlinRuntime,
  loadExtensionFromFactory as loadKotlinFactory,
} from "../../coding-agent/js/extensions.mjs";

const cwd = "/test";
const schema = { type: "object", properties: {} };
const tool = name => ({
  name, label: name, description: name, parameters: schema,
  async execute() { return { content: [{ type: "text", text: name }] }; },
});
const settle = () => new Promise(resolve => setImmediate(resolve));
const names = map => [...(map?.keys() ?? [])];
const thrown = fn => {
  try { fn(); return null; } catch (error) { return error.message; }
};

function snapshot(result) {
  return {
    paths: result.extensions.map(extension => extension.path),
    hidden: result.extensions.map(extension => extension.hidden === true),
    errors: result.errors.map(({ path, error }) => ({ path, error })),
    tools: result.extensions.map(extension => names(extension.tools)),
    commands: result.extensions.map(extension => [...extension.commands.values()].map(command => ({
      name: command.name, description: command.description,
    }))),
    handlers: result.extensions.map(extension => names(extension.handlers).map(name => [
      name, extension.handlers.get(name).length,
    ])),
    flags: result.extensions.map(extension => names(extension.flags)),
    flagValues: [...result.runtime.flagValues.entries()],
    providers: [...result.runtime.pendingProviderRegistrations].map(item => item.name),
  };
}

function wrap(factories, apis) {
  return factories.map(input => {
    const named = typeof input !== "function";
    const factory = named ? input.factory : input;
    const wrapped = api => { apis.push(api); return factory(api); };
    return named ? { ...input, factory: wrapped } : wrapped;
  });
}

// Mirror Pi DefaultResourceLoader factory naming, isolation and shared runtime.
async function loadPi(factories) {
  const runtime = createPiRuntime();
  const eventBus = createEventBus();
  const apis = [];
  const extensions = [];
  const errors = [];
  for (const [index, input] of wrap(factories, apis).entries()) {
    const named = typeof input !== "function";
    const factory = named ? input.factory : input;
    const path = "<inline:" + (named ? input.name : index + 1) + ">";
    try {
      const extension = await loadPiFactory(factory, cwd, eventBus, runtime, path);
      if (named && input.hidden) extension.hidden = true;
      if (named && input.replaceable) extension.replaceable = true;
      extensions.push(extension);
    } catch (error) {
      errors.push({ path, error: error instanceof Error ? error.message : String(error) });
    }
  }
  return { extensions, errors, runtime, eventBus, apis };
}

async function loadKotlin(factories) {
  const apis = [];
  const loader = await createExtensionResourceLoader({ cwd, factories: wrap(factories, apis), paths: [] });
  return { ...loader.getExtensions(), loader, apis };
}

async function sideBySide(make) {
  const expected = await make(loadPi);
  expect(await make(loadKotlin)).toEqual(expected);
  return expected;
}

async function captureEvents(load, factories, channel, data) {
  const loaded = await load(factories);
  const errors = [];
  const unhandled = [];
  const absorb = reason => unhandled.push(reason instanceof Error ? reason.message : String(reason));
  loaded.runtime.reportError = event => errors.push({
    extensionPath: event.extensionPath, event: event.event, error: event.error,
  });
  process.on("unhandledRejection", absorb);
  try {
    loaded.apis.at(-1).events.emit(channel, data);
    await settle();
    await settle();
  } finally {
    process.off("unhandledRejection", absorb);
  }
  return { errors, unhandled };
}

it("loads tools, commands, handlers and flag defaults from the same factory", async () => {
  const factory = pi => {
    pi.registerTool(tool("echo"));
    pi.registerCommand("note", { description: "Record a note", handler() {} });
    pi.on("session_start", () => {});
    pi.on("tool_call", () => {});
    pi.registerFlag("verbose", { type: "boolean", default: true, description: "Verbose" });
  };
  const expected = await sideBySide(async load => snapshot(await load([factory])));
  expect(expected).toMatchObject({
    paths: ["<inline:1>"], tools: [["echo"]], commands: [[{ name: "note", description: "Record a note" }]],
    handlers: [[["session_start", 1], ["tool_call", 1]]], flags: [["verbose"]], flagValues: [["verbose", true]],
  });
});

it("names bare and named factories and keeps hidden state", async () => {
  await sideBySide(async load => snapshot(await load([
    pi => pi.registerTool(tool("a")),
    { name: "named", hidden: true, factory: pi => pi.registerTool(tool("b")) },
    pi => pi.registerTool(tool("c")),
  ])));
});

it("isolates a failed factory and keeps later tools, flags and providers", async () => {
  const expected = await sideBySide(async load => {
    let during;
    const loaded = await load([
      pi => pi.registerProvider("working-provider", { baseUrl: "https://provider.test/v1" }),
      pi => {
        pi.registerTool(tool("lost"));
        pi.registerFlag("failed-flag", { type: "boolean", default: true });
        during = pi.getFlag("failed-flag");
        pi.unregisterProvider("working-provider");
        pi.registerProvider("failed-provider", { baseUrl: "https://provider.test/v1" });
        throw new Error("factory failed");
      },
      pi => {
        pi.registerTool(tool("kept"));
        pi.registerFlag("kept-flag", { type: "string", default: "ok" });
      },
    ]);
    return {
      ...snapshot(loaded),
      during,
      late: thrown(() => loaded.apis[1].registerFlag("late-flag", { type: "boolean", default: true })),
    };
  });
  expect(expected.during).toBe(true);
  expect(expected.paths).toEqual(["<inline:1>", "<inline:3>"]);
  expect(expected.tools).toEqual([[], ["kept"]]);
  expect(expected.flagValues).toEqual([["kept-flag", "ok"]]);
  expect(expected.providers).toEqual(["working-provider"]);
  expect(expected.late).toBe('Extension "<inline:2>" failed to load and its API is no longer active.');
});

it("drops event subscriptions from a factory that failed to load", async () => {
  const expected = await sideBySide(async load => {
    let calls = 0;
    const loaded = await load([
      pi => { pi.events.on("factory-failure", () => { calls++; }); throw new Error("factory failed"); },
      pi => pi.registerTool(tool("kept")),
    ]);
    loaded.apis[1].events.emit("factory-failure", undefined);
    await settle();
    return { calls, ...snapshot(loaded) };
  });
  expect(expected.calls).toBe(0);
  expect(expected.tools).toEqual([["kept"]]);
});

it("fails closed on invalid tools, commands, flags and load-time actions", async () => {
  const expected = await sideBySide(async load => snapshot(await load([
    pi => pi.registerTool({ name: "noop", execute: async () => ({ content: [] }) }),
    pi => { pi.getActiveTools(); },
    pi => pi.registerCommand("", { handler() {} }),
    pi => pi.registerCommand("x", { description: "missing handler" }),
    pi => pi.registerFlag("safe-mode", { type: "boolean", default: "false" }),
  ])));
  expect(expected.paths).toEqual([]);
  expect(expected.errors.map(item => item.error)).toEqual([
    'Tool "noop" registered by extension "<inline:1>" must define an object parameter schema.',
    "Extension runtime not initialized. Action methods cannot be called during extension loading.",
    'Command registered by extension "<inline:3>" must have a non-empty string name. Use pi.registerCommand("name", { description, handler }).',
    'Command "/x" registered by extension "<inline:4>" must define handler().',
    'Invalid default for flag "safe-mode": expected boolean, got string',
  ]);
});

it("keeps the first flag default and hides another extension flag from getFlag", async () => {
  const expected = await sideBySide(async load => {
    const loaded = await load([
      pi => pi.registerFlag("shared-flag", { type: "boolean", default: true, description: "first" }),
      pi => {
        pi.registerFlag("shared-flag", { type: "boolean", default: false, description: "second" });
        pi.registerFlag("own-flag", { type: "string", default: "x" });
      },
    ]);
    return {
      ...snapshot(loaded),
      first: loaded.extensions[0].flags.get("shared-flag").description,
      own: loaded.apis[0].getFlag("shared-flag"),
      other: loaded.apis[0].getFlag("own-flag") ?? null,
      missing: loaded.apis[1].getFlag("absent") ?? null,
      secondOwn: loaded.apis[1].getFlag("own-flag"),
    };
  });
  expect(expected.flagValues).toEqual([["shared-flag", true], ["own-flag", "x"]]);
  expect(expected.first).toBe("first");
  expect(expected.other).toBeNull();
});

it("exposes a flag default during load and commits it after success", async () => {
  const expected = await sideBySide(async load => {
    let during;
    const loaded = await load([pi => {
      pi.registerFlag("ready", { type: "boolean", default: false });
      during = pi.getFlag("ready");
    }]);
    return { during, after: loaded.apis[0].getFlag("ready"), ...snapshot(loaded) };
  });
  expect(expected).toMatchObject({ during: false, after: false, flagValues: [["ready", false]] });
});

it("rejects a captured API after the runtime is invalidated", async () => {
  await sideBySide(async load => {
    const loaded = await load([pi => pi.registerCommand("note", { handler() {} })]);
    loaded.runtime.invalidate();
    return {
      commands: thrown(() => loaded.apis[0].getCommands()),
      register: thrown(() => loaded.apis[0].registerTool(tool("late"))),
      active: thrown(() => loaded.runtime.assertActive()),
    };
  });
});

it("shares pi.events across factories loaded onto one runtime", async () => {
  const expected = await sideBySide(async load => {
    const seen = [];
    const loaded = await load([
      pi => pi.events.on("ping", data => seen.push(["a", data])),
      pi => { pi.events.on("ping", data => seen.push(["b", data])); pi.events.emit("ping", "from-b"); },
    ]);
    loaded.apis[0].events.emit("ping", "from-a");
    await settle();
    return seen;
  });
  expect(expected).toEqual([["a", "from-b"], ["b", "from-b"], ["a", "from-a"], ["b", "from-a"]]);
});

it("lets a handler unsubscribe without skipping its neighbour", async () => {
  await sideBySide(async load => {
    const calls = [];
    const loaded = await load([pi => {
      const off = pi.on("agent_end", () => { calls.push("A"); off(); });
      pi.on("agent_end", () => calls.push("B"));
    }]);
    const handlers = () => [...(loaded.extensions[0].handlers.get("agent_end") ?? [])];
    for (const handler of handlers()) handler();
    for (const handler of handlers()) handler();
    return calls;
  });
});

it("reports a throwing pi.events handler through runtime.reportError", async () => {
  const expected = await sideBySide(load => captureEvents(load, [
    pi => pi.events.on("boom", () => { throw new Error("handler failed"); }),
  ], "boom"));
  expect(expected).toEqual({
    errors: [{ extensionPath: "<inline:1>", event: "events:boom", error: "handler failed" }],
    unhandled: [],
  });
});

it("reports an async pi.events handler rejection through runtime.reportError", async () => {
  const expected = await sideBySide(load => captureEvents(load, [
    pi => pi.events.on("late", async () => { throw new Error("late failure"); }),
  ], "late"));
  expect(expected).toEqual({
    errors: [{ extensionPath: "<inline:1>", event: "events:late", error: "late failure" }],
    unhandled: [],
  });
});

it("keeps action methods unavailable on a fresh runtime and loads one factory", async () => {
  async function observe(createRuntime, loadFactory) {
    const runtime = createRuntime();
    const stub = thrown(() => runtime.sendMessage({}));
    const tools = thrown(() => runtime.getActiveTools());
    const extension = await loadFactory(pi => pi.registerTool(tool("solo")));
    let failed;
    try { await loadFactory(() => { throw new Error("factory failed"); }); failed = null; }
    catch (error) { failed = error.message; }
    return { stub, tools, registered: names(extension.tools), failed };
  }
  const expected = await observe(createPiRuntime, factory =>
    loadPiFactory(factory, cwd, createEventBus(), createPiRuntime()));
  expect(expected).toEqual({
    stub: "Extension runtime not initialized. Action methods cannot be called during extension loading.",
    tools: "Extension runtime not initialized. Action methods cannot be called during extension loading.",
    registered: ["solo"], failed: "factory failed",
  });
  expect(await observe(createKotlinRuntime, factory => loadKotlinFactory(factory, { cwd }))).toEqual(expected);
});
