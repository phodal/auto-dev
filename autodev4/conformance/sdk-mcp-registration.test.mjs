import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import {
  JsExtensionLoader, jsCreateExtensionRuntime, jsLoadExtensionFromFactory,
} from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { createExtensionResourceLoader } from "../coding-agent/js/extensions.mjs";

if (typeof JsExtensionLoader !== "function" || typeof jsLoadExtensionFromFactory !== "function") {
  throw new Error("Compiled Kotlin extension loader is required");
}

const workspace = fileURLToPath(new URL("../../build/", import.meta.url));

async function fixture(t) {
  await mkdir(workspace, { recursive: true });
  const cwd = await mkdtemp(join(workspace, "sdk-mcp-registration-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  return cwd;
}

async function load(options) {
  const loader = await createExtensionResourceLoader(options);
  const runtime = loader.getExtensions().runtime;
  if (typeof runtime?.mcpServers?.list !== "function" || !(runtime.pendingNamespaces instanceof Map)) {
    throw new Error("Compiled Kotlin MCP registry is required");
  }
  return loader;
}

function names(runtime) {
  return runtime.mcpServers.list().map(server => server.name);
}

function memoryEvents(runtime) {
  const seen = [];
  runtime.mcpServers.setChangeListener(() => {
    seen.push(runtime.mcpServers.list().map(server => ({
      name: server.name, url: server.config.url, command: server.config.command, path: server.extensionPath,
    })));
  });
  return seen;
}

test("inline factories register validated MCP metadata on the shared runtime", async t => {
  const cwd = await fixture(t);
  let api;
  let during;
  const loader = await load({
    cwd,
    factories: [pi => {
      api = pi;
      assert.equal(typeof pi.registerMcpServer, "function");
      assert.equal(typeof pi.unregisterMcpServer, "function");
      assert.equal(typeof pi.getMcpServers, "function");
      assert.equal(typeof pi.registerPendingNamespace, "function");
      assert.equal(typeof pi.getPendingNamespaces, "function");
      pi.registerMcpServer("plugin", { url: "http://plugin.invalid", exposure: "codemode-deferred" });
      during = pi.getMcpServers().map(server => server.name);
    }],
  });
  t.after(() => loader.dispose());
  const runtime = loader.getExtensions().runtime;
  assert.deepEqual(during, []);
  assert.deepEqual(names(runtime), ["plugin"]);
  const listed = api.getMcpServers();
  assert.equal(listed[0].extensionPath, "<inline:1>");
  assert.equal(listed[0].config.exposure, "codemode");
  listed[0].config.url = "http://mutated.invalid";
  assert.equal(runtime.mcpServers.list()[0].config.url, "http://plugin.invalid");
  assert.equal(api.getMcpServers()[0].config.url, "http://plugin.invalid");
});

test("late register and unregister emit in-memory change snapshots", async t => {
  const cwd = await fixture(t);
  let api;
  const loader = await load({ cwd, factories: [pi => { api = pi; }] });
  t.after(() => loader.dispose());
  const runtime = loader.getExtensions().runtime;
  const seen = memoryEvents(runtime);
  api.registerMcpServer("late", { url: "http://late.invalid" });
  api.registerMcpServer("late", { command: "late-server" });
  api.unregisterMcpServer("late");
  api.unregisterMcpServer("missing");
  assert.deepEqual(seen, [
    [{ name: "late", url: "http://late.invalid", command: undefined, path: "<inline:1>" }],
    [{ name: "late", url: undefined, command: "late-server", path: "<inline:1>" }],
    [],
  ]);
  assert.deepEqual(names(runtime), []);
});

test("another extension cannot take a registered name or a shared namespace", async t => {
  const cwd = await fixture(t);
  const errors = [];
  const loader = await load({
    cwd,
    factories: [
      pi => {
        pi.registerMcpServer("taken", { url: "http://x.invalid" });
        pi.registerMcpServer("taken", { url: "http://y.invalid" });
        pi.registerMcpServer("my-server", { url: "http://x.invalid" });
      },
      pi => {
        for (const name of ["taken", "my_server"]) {
          try {
            pi.registerMcpServer(name, { url: "http://z.invalid" });
          } catch (caught) {
            errors.push(String(caught));
          }
        }
      },
    ],
  });
  t.after(() => loader.dispose());
  assert.equal(errors.length, 2);
  assert.match(errors[0], /MCP server "taken" is already registered by extension/);
  assert.match(errors[1], /MCP server "my_server" conflicts with registered server "my-server"/);
  const listed = loader.getExtensions().runtime.mcpServers.list();
  assert.deepEqual(listed.map(server => [server.name, server.config.url, server.extensionPath]), [
    ["taken", "http://y.invalid", "<inline:1>"],
    ["my-server", "http://x.invalid", "<inline:1>"],
  ]);
});

test("invalid configs stay out of the registry and a failed factory rolls back", async t => {
  const cwd = await fixture(t);
  let api;
  const loader = await load({
    cwd,
    factories: [
      pi => {
        api = pi;
        pi.registerMcpServer("kept", { url: "http://kept.invalid" });
      },
      pi => {
        pi.registerMcpServer("lost", { url: "http://lost.invalid" });
        throw new Error("factory failed");
      },
    ],
  });
  t.after(() => loader.dispose());
  const runtime = loader.getExtensions().runtime;
  assert.match(loader.getExtensions().errors[0].error, /factory failed/);
  assert.deepEqual(names(runtime), ["kept"]);
  assert.throws(() => api.registerMcpServer("bad name", { url: "http://x.invalid" }), /invalid server name/);
  assert.throws(() => api.registerMcpServer("sse", { type: "sse", url: "https://example.com/sse" }), /legacy SSE/);
  assert.throws(() => api.registerMcpServer("ftp", { url: "ftp://example.com/mcp" }), /http or https/);
  assert.throws(() => api.registerMcpServer("auth", { url: "http://example.com/mcp", auth: { provider: "corp" } }), /https URL/);
  assert.throws(() => api.registerMcpServer("empty", {}), /command.*url/);
  assert.deepEqual(names(runtime), ["kept"]);
});

test("opaque transport factories are stored and never invoked", async t => {
  const cwd = await fixture(t);
  let calls = 0;
  const factory = () => {
    calls += 1;
    throw new Error("transport factory must stay opaque");
  };
  const loader = await load({
    cwd,
    factories: [pi => pi.registerMcpServer("docs", { url: "http://docs.invalid", createTransport: factory })],
  });
  t.after(() => loader.dispose());
  const listed = loader.getExtensions().runtime.mcpServers.list();
  assert.equal(calls, 0);
  assert.equal(listed[0].config.createTransport, factory);
  assert.equal(calls, 0);
});

test("pending namespaces replace, settle, and roll back with the factory", async t => {
  const cwd = await fixture(t);
  let api;
  let open;
  const first = new Promise(resolve => { open = resolve; });
  const loader = await load({
    cwd,
    factories: [pi => {
      api = pi;
      pi.registerPendingNamespace({ name: "lab", description: "Lab tools" }, first);
    }],
  });
  t.after(() => loader.dispose());
  const runtime = loader.getExtensions().runtime;
  assert.deepEqual(api.getPendingNamespaces().map(entry => entry.namespace.name), ["lab"]);
  let release;
  const second = new Promise(resolve => { release = resolve; });
  api.registerPendingNamespace({ name: "lab" }, second);
  open();
  await first;
  await Promise.resolve();
  assert.deepEqual(api.getPendingNamespaces().map(entry => entry.namespace.name), ["lab"]);
  release();
  await second;
  await Promise.resolve();
  assert.deepEqual(api.getPendingNamespaces(), []);

  const failed = await load({
    cwd,
    factories: [pi => {
      pi.registerPendingNamespace({ name: "gone" }, new Promise(() => {}));
      throw new Error("pending factory failed");
    }],
  });
  t.after(() => failed.dispose());
  assert.equal(failed.getExtensions().runtime.pendingNamespaces.size, 0);
  assert.equal(runtime.pendingNamespaces.size, 0);
});

test("loader dispose unloads servers owned by the retired extensions", async t => {
  const cwd = await fixture(t);
  const loader = await load({
    cwd,
    factories: [pi => pi.registerMcpServer("orphan", { url: "http://orphan.invalid" })],
  });
  const runtime = loader.getExtensions().runtime;
  assert.deepEqual(names(runtime), ["orphan"]);
  await loader.dispose();
  assert.deepEqual(names(runtime), []);
  assert.equal(runtime.pendingNamespaces.size, 0);
});

test("a failed factory on the same path keeps sibling committed servers", async t => {
  const cwd = await fixture(t);
  const loader = await load({
    cwd,
    factories: [
      { path: "shared.mjs", factory: pi => pi.registerMcpServer("keep", { url: "http://keep.invalid" }) },
      { path: "shared.mjs", factory: pi => {
        pi.registerMcpServer("lost", { url: "http://lost.invalid" });
        pi.registerMcpServer("keep", { url: "http://replace.invalid" });
        pi.unregisterMcpServer("keep");
        throw new Error("factory failed");
      } },
    ],
  });
  t.after(() => loader.dispose());
  assert.match(loader.getExtensions().errors[0].error, /factory failed/);
  assert.deepEqual(
    loader.getExtensions().runtime.mcpServers.list().map(server => [server.name, server.config.url, server.extensionPath]),
    [["keep", "http://keep.invalid", "shared.mjs"]],
  );
});

test("disposing one same-path factory leaves a later replacement and sibling name", async t => {
  const cwd = await fixture(t);
  const runtime = jsCreateExtensionRuntime();
  const first = new JsExtensionLoader({
    cwd, runtime,
    factories: [{ path: "shared.mjs", factory: pi => {
      pi.registerMcpServer("dup", { url: "http://first.invalid" });
      pi.registerMcpServer("keep", { url: "http://keep.invalid" });
    } }],
  });
  await first.reload();
  t.after(() => first.dispose());
  const second = new JsExtensionLoader({
    cwd, runtime,
    factories: [{ path: "shared.mjs", factory: pi => {
      pi.registerMcpServer("dup", { url: "http://second.invalid" });
      pi.registerMcpServer("other", { url: "http://other.invalid" });
    } }],
  });
  await second.reload();
  t.after(() => second.dispose());
  await first.dispose();
  assert.deepEqual(
    runtime.mcpServers.list().map(server => [server.name, server.config.url]),
    [["dup", "http://second.invalid"], ["other", "http://other.invalid"]],
  );
  await second.dispose();
  assert.deepEqual(names(runtime), []);
});

test("load-time MCP writes stay queued until commit and roll back on cancel", async t => {
  const cwd = await fixture(t);
  const entered = Promise.withResolvers();
  const wait = Promise.withResolvers();
  let api;
  const loader = new JsExtensionLoader({
    cwd,
    factories: [async pi => {
      api = pi;
      pi.registerMcpServer("queued", { url: "http://queued.invalid" });
      pi.unregisterMcpServer("missing");
      pi.registerPendingNamespace({ name: "lab" }, new Promise(() => {}));
      assert.deepEqual(pi.getMcpServers(), []);
      entered.resolve();
      await wait.promise;
    }],
  });
  const pending = loader.reload();
  await entered.promise;
  await loader.dispose();
  wait.resolve();
  await pending;
  const runtime = loader.getExtensions().runtime;
  assert.deepEqual(names(runtime), []);
  assert.equal(runtime.pendingNamespaces.size, 0);
  assert.throws(() => api.registerMcpServer("late", { url: "http://late.invalid" }), /no longer active|stale|disposed/);
});

test("invalidate during an async factory discards queued MCP writes and stale APIs fail", async () => {
  const runtime = jsCreateExtensionRuntime();
  const entered = Promise.withResolvers();
  const wait = Promise.withResolvers();
  let api;
  const pending = jsLoadExtensionFromFactory(async pi => {
    api = pi;
    pi.registerMcpServer("queued", { url: "http://queued.invalid" });
    pi.registerPendingNamespace({ name: "lab" }, new Promise(() => {}));
    entered.resolve();
    await wait.promise;
  }, runtime, "async.mjs");
  await entered.promise;
  runtime.invalidate("host closed");
  wait.resolve();
  await assert.rejects(pending, /host closed|stale/);
  assert.deepEqual(names(runtime), []);
  assert.equal(runtime.pendingNamespaces.size, 0);
  assert.throws(() => api.registerMcpServer("late", { url: "http://late.invalid" }), /no longer active|stale|host closed/);
  assert.throws(() => api.getMcpServers(), /no longer active|stale|host closed/);
});

test("queued register then unregister during load leaves the registry empty", async t => {
  const cwd = await fixture(t);
  const loader = await load({
    cwd,
    factories: [pi => {
      pi.registerMcpServer("tmp", { url: "http://tmp.invalid" });
      pi.unregisterMcpServer("tmp");
      assert.deepEqual(pi.getMcpServers().map(server => server.name), []);
    }],
  });
  t.after(() => loader.dispose());
  assert.deepEqual(names(loader.getExtensions().runtime), []);
});

test("queued names that sanitize together conflict before commit", async t => {
  const cwd = await fixture(t);
  const caught = [];
  const loader = await load({
    cwd,
    factories: [pi => {
      pi.registerMcpServer("a-b", { url: "http://dash.invalid" });
      pi.registerMcpServer("a-b", { url: "http://dash-again.invalid" });
      try {
        pi.registerMcpServer("a_b", { url: "http://under.invalid" });
      } catch (error) {
        caught.push(String(error));
      }
      pi.unregisterMcpServer("a-b");
      pi.registerMcpServer("a_b", { url: "http://under.invalid" });
    }],
  });
  t.after(() => loader.dispose());
  assert.deepEqual(caught, ['Error: MCP server "a_b" conflicts with registered server "a-b"']);
  assert.deepEqual(
    loader.getExtensions().runtime.mcpServers.list().map(server => [server.name, server.config.url]),
    [["a_b", "http://under.invalid"]],
  );

  const failed = await load({
    cwd,
    factories: [pi => {
      pi.registerMcpServer("a-b", { url: "http://dash.invalid" });
      pi.registerMcpServer("a_b", { url: "http://under.invalid" });
    }],
  });
  t.after(() => failed.dispose());
  assert.match(failed.getExtensions().errors[0].error, /MCP server "a_b" conflicts with registered server "a-b"/);
  assert.deepEqual(names(failed.getExtensions().runtime), []);
});

test("overlapping loads cannot steal a name or a sanitized namespace", async () => {
  const runtime = jsCreateExtensionRuntime();
  const firstEntered = Promise.withResolvers();
  const secondEntered = Promise.withResolvers();
  const releaseFirst = Promise.withResolvers();
  const releaseSecond = Promise.withResolvers();
  const first = jsLoadExtensionFromFactory(async pi => {
    pi.registerMcpServer("docs", { url: "http://first.invalid" });
    firstEntered.resolve();
    await releaseFirst.promise;
  }, runtime, "first.mjs");
  const second = jsLoadExtensionFromFactory(async pi => {
    pi.registerMcpServer("docs", { url: "http://second.invalid" });
    pi.registerMcpServer("kept", { url: "http://kept.invalid" });
    secondEntered.resolve();
    await releaseSecond.promise;
  }, runtime, "second.mjs");
  await Promise.all([firstEntered.promise, secondEntered.promise]);
  releaseFirst.resolve();
  await first;
  releaseSecond.resolve();
  await assert.rejects(second, /MCP server "docs" is already registered by extension "first.mjs"/);
  assert.deepEqual(
    runtime.mcpServers.list().map(server => [server.name, server.config.url, server.extensionPath]),
    [["docs", "http://first.invalid", "first.mjs"]],
  );

  const dashEntered = Promise.withResolvers();
  const underEntered = Promise.withResolvers();
  const releaseDash = Promise.withResolvers();
  const releaseUnder = Promise.withResolvers();
  const dash = jsLoadExtensionFromFactory(async pi => {
    pi.registerMcpServer("a-b", { url: "http://dash.invalid" });
    dashEntered.resolve();
    await releaseDash.promise;
  }, runtime, "dash.mjs");
  const under = jsLoadExtensionFromFactory(async pi => {
    pi.registerMcpServer("a_b", { url: "http://under.invalid" });
    underEntered.resolve();
    await releaseUnder.promise;
  }, runtime, "under.mjs");
  await Promise.all([dashEntered.promise, underEntered.promise]);
  releaseDash.resolve();
  await dash;
  releaseUnder.resolve();
  await assert.rejects(under, /MCP server "a_b" conflicts with registered server "a-b"/);
  assert.deepEqual(names(runtime), ["docs", "a-b"]);
});

test("same-path unregister and stale unregister leave the live owner", async t => {
  const cwd = await fixture(t);
  const runtime = jsCreateExtensionRuntime();
  let owner;
  let sibling;
  await jsLoadExtensionFromFactory(pi => {
    owner = pi;
    pi.registerMcpServer("keep", { url: "http://keep.invalid" });
  }, runtime, "shared.mjs");
  await jsLoadExtensionFromFactory(pi => {
    sibling = pi;
    pi.registerMcpServer("other", { url: "http://other.invalid" });
  }, runtime, "shared.mjs");
  sibling.unregisterMcpServer("keep");
  assert.deepEqual(
    runtime.mcpServers.list().map(server => [server.name, server.config.url]),
    [["keep", "http://keep.invalid"], ["other", "http://other.invalid"]],
  );

  await jsLoadExtensionFromFactory(pi => {
    pi.registerMcpServer("keep", { url: "http://next.invalid" });
  }, runtime, "shared.mjs");
  owner.unregisterMcpServer("keep");
  sibling.unregisterMcpServer("keep");
  assert.deepEqual(
    runtime.mcpServers.list().map(server => [server.name, server.config.url]),
    [["keep", "http://next.invalid"], ["other", "http://other.invalid"]],
  );

  const loader = await load({
    cwd,
    factories: [
      { path: "shared.mjs", factory: pi => pi.registerMcpServer("keep", { url: "http://keep.invalid" }) },
      { path: "shared.mjs", factory: pi => pi.unregisterMcpServer("keep") },
    ],
  });
  t.after(() => loader.dispose());
  assert.deepEqual(names(loader.getExtensions().runtime), ["keep"]);
});
