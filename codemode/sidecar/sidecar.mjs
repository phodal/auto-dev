#!/usr/bin/env node
// QuickJS WASM guest runtime. The VM has no filesystem, network, process, or module loader.
// The only way out is the JSON-lines host callback on stdin/stdout.
import { createInterface } from "node:readline";
import { readFile } from "node:fs/promises";
import { createRequire } from "node:module";
import { JSException, MAX_STACK_SIZE, QuickJS } from "quickjs-wasi";

const PRELUDE = `(function (bridge, toolsJson) {
  "use strict";
  const pending = new Map();
  let nextId = 1;
  let finished = false;
  function request(kind, name, args) {
    const id = nextId++;
    return new Promise((resolve, reject) => {
      pending.set(id, { resolve, reject });
      bridge("call", String(id), kind, name, JSON.stringify(args === undefined ? {} : args));
    });
  }
  const catalog = JSON.parse(toolsJson);
  const allowed = Object.create(null);
  for (const tool of catalog) {
    allowed[tool.name] = (args) => request("tool", tool.name, args == null ? {} : args);
  }
  const tools = new Proxy(allowed, {
    get(target, prop) {
      if (typeof prop !== "string") return target[prop];
      if (Object.prototype.hasOwnProperty.call(target, prop)) return target[prop];
      return (args) => request("tool", prop, args == null ? {} : args);
    },
    ownKeys() { return Object.keys(allowed); },
    getOwnPropertyDescriptor(target, prop) {
      if (Object.prototype.hasOwnProperty.call(target, prop)) {
        return { configurable: true, enumerable: true, value: target[prop] };
      }
      return undefined;
    }
  });
  const helpers = Object.freeze({
    settle(id, ok, payload) {
      const waiter = pending.get(Number(id));
      if (!waiter) return;
      pending.delete(Number(id));
      if (ok) waiter.resolve(payload ? JSON.parse(payload) : undefined);
      else waiter.reject(new Error(String(payload || "tool failed")));
    },
    run(fn) {
      Promise.resolve().then(fn).then(
        (value) => {
          finished = true;
          bridge("done", true, value === undefined ? "" : JSON.stringify(value));
        },
        (error) => {
          finished = true;
          const message = error && error.message ? String(error.message) : String(error);
          const stack = error && error.stack ? String(error.stack) : message;
          bridge("done", false, JSON.stringify({
            name: error && error.name ? String(error.name) : "Error",
            message,
            stack
          }));
        }
      );
    },
    stalled() {
      if (!finished && pending.size === 0) {
        finished = true;
        bridge("done", false, JSON.stringify({
          name: "Error",
          message: "Script is waiting on a promise that cannot settle"
        }));
      }
    }
  });
  globalThis.tools = tools;
  globalThis.ALL_TOOLS = Object.freeze(catalog.map((tool) => Object.freeze({
    name: tool.name,
    description: tool.description || ""
  })));
  globalThis.text = (value) => {
    bridge("output", "text", typeof value === "string" ? value : JSON.stringify(value));
  };
  const write = (...args) => globalThis.text(args.map((item) => typeof item === "string" ? item : JSON.stringify(item)).join(" "));
  globalThis.console = Object.freeze({ log: write, info: write, warn: write, error: write, debug: write });
  for (const name of ["api", "searchTools", "describeTool", "describeNamespace"]) {
    globalThis[name] = (...args) => request("discover", name, args);
  }
  for (const name of ["std", "os", "scriptArgs"]) {
    try { delete globalThis[name]; } catch (_) {}
  }
  return helpers;
})`;

// Stay under the host's 256 KiB IPC line cap while leaving room for CodeModeTool's 50 KB truncation.
const MAX_DONE_FRAME_CHARS = 240 * 1024;
let pendingWrites = 0;
const writeWaiters = [];
let outputTruncated = false;

function post(message) {
  pendingWrites += 1;
  process.stdout.write(JSON.stringify(message) + "\n", () => {
    pendingWrites -= 1;
    if (pendingWrites === 0) {
      const waiters = writeWaiters.splice(0, writeWaiters.length);
      for (const resolve of waiters) resolve();
    }
  });
}

function flushStdout() {
  if (pendingWrites === 0) return Promise.resolve();
  return new Promise((resolve) => writeWaiters.push(resolve));
}

async function exitAfterFlush(code) {
  await flushStdout();
  process.exit(code);
}

function clipSurrogates(text, end) {
  let clipped = text.slice(0, Math.max(0, end));
  if (clipped.length > 0 && clipped.charCodeAt(clipped.length - 1) >= 0xd800 && clipped.charCodeAt(clipped.length - 1) <= 0xdbff) {
    clipped = clipped.slice(0, -1);
  }
  return clipped;
}

function utf8ByteLength(text) {
  return Buffer.byteLength(text, "utf8");
}

function clipUtf8Bytes(text, maxBytes) {
  if (maxBytes <= 0) return "";
  if (utf8ByteLength(text) <= maxBytes) return text;
  let used = 0;
  let end = 0;
  for (let index = 0; index < text.length; ) {
    const code = text.charCodeAt(index);
    const nextCode = index + 1 < text.length ? text.charCodeAt(index + 1) : 0;
    const width = code >= 0xd800 && code <= 0xdbff && nextCode >= 0xdc00 && nextCode <= 0xdfff ? 2 : 1;
    const next = text.slice(index, index + width);
    const size = utf8ByteLength(next);
    if (used + size > maxBytes) break;
    used += size;
    index += width;
    end = index;
  }
  return text.slice(0, end);
}

function streamedLineCount(text) {
  // Empty messages still occupy one joined output line. A trailing newline
  // also consumes a line so later messages cannot exceed the budget.
  if (!text) return 1;
  return text.split("\n").length;
}

function takeLinePrefix(text, maxLines) {
  if (maxLines <= 0) return "";
  let seen = 0;
  for (let index = 0; index < text.length; index++) {
    if (text.charCodeAt(index) !== 10) continue;
    seen += 1;
    if (seen >= maxLines) return text.slice(0, index);
  }
  return text;
}

function boundDonePayload(payload) {
  const original = payload == null ? "" : String(payload);
  const encode = (body, truncated) => JSON.stringify({
    type: "done",
    ok: true,
    payload: body,
    truncated,
  });
  if (encode(original, false).length <= MAX_DONE_FRAME_CHARS) {
    return { payload: original, truncated: false };
  }
  let clipped = original;
  try {
    const parsed = JSON.parse(original);
    if (typeof parsed === "string") clipped = parsed;
  } catch (_) {}
  let truncatedPayload = JSON.stringify(clipped);
  while (clipped.length > 0 && encode(truncatedPayload, true).length > MAX_DONE_FRAME_CHARS) {
    clipped = clipSurrogates(clipped, Math.floor(clipped.length * 0.8));
    truncatedPayload = JSON.stringify(clipped);
  }
  return { payload: truncatedPayload, truncated: true };
}

function boundOutputText(text) {
  let clipped = text;
  const frame = (value) => JSON.stringify({ type: "output", text: value });
  while (clipped.length > 0 && frame(clipped).length > MAX_DONE_FRAME_CHARS) {
    clipped = clipSurrogates(clipped, Math.floor(clipped.length * 0.8));
  }
  return clipped;
}

function markOutputTruncated(by) {
  if (outputTruncated) return;
  outputTruncated = true;
  post({ type: "truncated", by: by || "bytes" });
}

function postDone(ok, payload) {
  const bounded = boundDonePayload(payload);
  post({
    type: "done",
    ok,
    payload: bounded.payload,
    truncated: bounded.truncated || outputTruncated,
  });
}

function discardOutput(memory) {
  return {
    fd_write(_fd, iovsPtr, iovsLen, nwrittenPtr) {
      const view = new DataView(memory.buffer);
      let written = 0;
      for (let i = 0; i < iovsLen; i++) written += view.getUint32(iovsPtr + i * 8 + 4, true);
      view.setUint32(nwrittenPtr, written, true);
      return 0;
    }
  };
}

function describeException(error) {
  if (error instanceof JSException) {
    const head = error.message ? `${error.name}: ${error.message}` : error.name;
    const stack = error.stack?.trimEnd();
    return { name: error.name, message: error.message, stack: stack ? `${head}\n${stack}` : head };
  }
  return { name: "Error", message: error instanceof Error ? error.message : String(error), stack: error instanceof Error ? error.stack : undefined };
}

const wasmPath = createRequire(import.meta.url).resolve("quickjs-wasi/quickjs.wasm");
const wasm = await WebAssembly.compile(await readFile(wasmPath));

post({ type: "ready", pid: process.pid });

const lines = createInterface({ input: process.stdin, crlfDelay: Infinity });
const inbox = [];
let notify = null;
lines.on("line", (line) => {
  inbox.push(line);
  if (notify) {
    const resume = notify;
    notify = null;
    resume();
  }
});
function nextLine() {
  if (inbox.length) return Promise.resolve(inbox.shift());
  return new Promise((resolve) => {
    notify = () => resolve(inbox.shift());
  });
}

const start = JSON.parse(await nextLine());
if (start.type !== "start") {
  post({ type: "crash", message: "Expected start message" });
  await exitAfterFlush(1);
}

const deadline = Date.now() + (Number(start.timeoutMs) > 0 ? Number(start.timeoutMs) : 60_000);
let interrupted = false;
let finished = false;
const deadlineWatch = setInterval(() => {
  if (finished || Date.now() <= deadline) return;
  interrupted = true;
  finished = true;
  postDone(false, JSON.stringify({ name: "Error", message: "interrupted" }));
  void exitAfterFlush(0);
}, 25);
const vm = await QuickJS.create({
  wasm,
  memoryLimit: start.memoryLimitBytes ?? 32 * 1024 * 1024,
  maxStackSize: MAX_STACK_SIZE,
  interruptHandler: () => interrupted || Date.now() > deadline,
  wasi: discardOutput,
});

let api;
let settle;
let stalled;
const MAX_OUTPUT_BYTES = 50 * 1024;
const MAX_OUTPUT_LINES = 2000;
let emittedBytes = 0;
let emittedLines = 0;

function drain() {
  vm.executePendingJobs();
  if (!finished) vm.callFunction(stalled, api).dispose();
}

const bridge = vm.newFunction("bridge", (kind, a, b, c, d) => {
  switch (kind.toString()) {
    case "call": {
      const frame = {
        type: "call",
        id: Number(a.toString()),
        kind: b.toString(),
        name: c.toString(),
        args: JSON.parse(d && !d.isUndefined ? d.toString() : "{}"),
      };
      if (JSON.stringify(frame).length > MAX_DONE_FRAME_CHARS) {
        finished = true;
        postDone(false, JSON.stringify({
          name: "Error",
          kind: "sandbox",
          message: "Code Mode call exceeded the IPC limit",
        }));
        break;
      }
      post(frame);
      break;
    }
    case "output": {
      const text = b.toString();
      if (emittedBytes >= MAX_OUTPUT_BYTES || emittedLines >= MAX_OUTPUT_LINES) {
        markOutputTruncated(emittedLines >= MAX_OUTPUT_LINES ? "lines" : "bytes");
        break;
      }
      let clipped = text;
      let truncatedBy = null;
      const remainingLines = MAX_OUTPUT_LINES - emittedLines;
      if (streamedLineCount(clipped) > remainingLines) {
        clipped = takeLinePrefix(clipped, remainingLines);
        truncatedBy = "lines";
      }
      const remaining = MAX_OUTPUT_BYTES - emittedBytes;
      if (utf8ByteLength(clipped) > remaining) {
        clipped = clipUtf8Bytes(clipped, remaining);
        truncatedBy = truncatedBy || "bytes";
      }
      clipped = boundOutputText(clipped);
      if (clipped.length === 0 && text.length > 0) {
        markOutputTruncated(truncatedBy || "bytes");
        break;
      }
      emittedBytes += utf8ByteLength(clipped) + 1;
      emittedLines += streamedLineCount(clipped);
      post({ type: "output", text: clipped });
      if (truncatedBy || clipped.length < text.length) markOutputTruncated(truncatedBy || "bytes");
      break;
    }
    case "done":
      finished = true;
      postDone(a.toBoolean(), b && !b.isUndefined ? b.toString() : "");
      break;
  }
  return vm.undefined;
});

try {
  api = vm.withScope((scope) =>
    scope.escape(
      vm.callFunction(
        vm.evalCode(PRELUDE, "codemode-prelude.js"),
        vm.undefined,
        bridge,
        vm.newString(JSON.stringify(start.tools ?? [])),
      ),
    ),
  );
  settle = api.getProp("settle");
  const run = api.getProp("run");
  stalled = api.getProp("stalled");
  let fn;
  try {
    fn = vm.evalCode(`(async () => {${start.code}\n})`, "codemode.js");
  } catch (error) {
    finished = true;
    postDone(false, JSON.stringify(describeException(error)));
    fn = null;
  }
  if (fn) {
    vm.callFunction(run, api, fn).dispose();
    fn.dispose();
    drain();
  }
} catch (error) {
  if (interrupted || Date.now() > deadline) {
    finished = true;
    postDone(false, JSON.stringify({ name: "Error", message: "interrupted" }));
  } else {
    post({ type: "crash", message: error instanceof Error ? `${error.name}: ${error.message}` : String(error) });
    await exitAfterFlush(1);
  }
}

while (!finished) {
  if (Date.now() > deadline) {
    interrupted = true;
    finished = true;
    postDone(false, JSON.stringify({ name: "Error", message: "interrupted" }));
    break;
  }
  const raw = await Promise.race([
    nextLine(),
    new Promise((resolve) => setTimeout(() => resolve(null), Math.max(1, deadline - Date.now()))),
  ]);
  if (raw == null) {
    if (!finished && Date.now() > deadline) {
      interrupted = true;
      finished = true;
      postDone(false, JSON.stringify({ name: "Error", message: "interrupted" }));
    }
    break;
  }
  const message = JSON.parse(raw);
  if (message.type === "abort") {
    interrupted = true;
    break;
  }
  if (message.type !== "result") continue;
  vm.withScope(() => {
    vm.callFunction(
      settle,
      api,
      vm.newNumber(message.id),
      message.ok ? vm.true : vm.false,
      vm.newString(message.ok ? JSON.stringify(message.value ?? null) : String(message.error ?? "tool failed")),
    );
  });
  try {
    drain();
  } catch (error) {
    finished = true;
    const timedOut = interrupted || Date.now() > deadline;
    postDone(false, JSON.stringify(timedOut ? { name: "Error", message: "interrupted" } : describeException(error)));
  }
}

clearInterval(deadlineWatch);
vm.dispose();
await exitAfterFlush(0);
