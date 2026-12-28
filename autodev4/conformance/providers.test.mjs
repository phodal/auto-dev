import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { randomUUID } from "node:crypto";
import { once } from "node:events";
import { mkdtemp, mkdir, readdir, readFile, rm, writeFile } from "node:fs/promises";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { createAgentSession, createReadTool, streamModel } from "../coding-agent/js/index.mjs";

const executable = fileURLToPath(new URL("../cli/build/install/autodev3/bin/autodev3", import.meta.url));
const name = "read";
const args = JSON.stringify({ path: "note.txt" });
const answer = "Read complete";
const account = "fixture-route";
const callId = "call10001";

function completions(tool) {
  const delta = tool ? { tool_calls: [{ index: 0, id: callId, type: "function", function: { name, arguments: args } }] }
    : { content: answer };
  return [
    { id: "reply", model: "fixture", choices: [{ index: 0, delta, finish_reason: null }] },
    { id: "reply", model: "fixture", choices: [{ index: 0, delta: {}, finish_reason: tool ? "tool_calls" : "stop" }],
      usage: { prompt_tokens: 10, completion_tokens: 6, total_tokens: 16 } },
  ];
}

function gateway(tool) {
  const event = { contentIndex: 0 };
  const block = tool ? [
    { ...event, type: "toolcall_start", id: callId, toolName: name },
    { ...event, type: "toolcall_delta", delta: args },
    { ...event, type: "toolcall_end", toolCall: { type: "toolCall", id: callId, name, arguments: JSON.parse(args) } },
  ] : [
    { ...event, type: "text_start" },
    { ...event, type: "text_delta", delta: answer },
    { ...event, type: "text_end", content: answer },
  ];
  return [{ type: "start" }, ...block, { type: "done", reason: tool ? "toolUse" : "stop",
    usage: { input: 10, output: 6, totalTokens: 16, cacheRead: 0, cacheWrite: 0 } }];
}

function responses(tool) {
  const id = tool ? "resp_tool" : "resp_reply";
  const item = tool
    ? { type: "function_call", id: "fc_1", call_id: "call_1", name, arguments: "" }
    : { type: "message", role: "assistant", id: "msg_1", content: [] };
  const full = tool
    ? { ...item, arguments: args }
    : { ...item, content: [{ type: "output_text", text: answer, annotations: [] }] };
  return [
    { type: "response.created", response: { id, status: "in_progress" } },
    { type: "response.output_item.added", output_index: 0, item },
    { type: tool ? "response.function_call_arguments.delta" : "response.output_text.delta",
      item_id: item.id, output_index: 0, content_index: 0, delta: tool ? args : answer },
    { type: "response.output_item.done", output_index: 0, item: full },
    { type: "response.completed", response: { id, status: "completed", output: [full],
      usage: { input_tokens: 10, output_tokens: 6, total_tokens: 16 } } },
  ];
}

function messages(tool) {
  return [
    { type: "message_start", message: { id: "msg_1", type: "message", role: "assistant", model: "fixture",
      content: [], stop_reason: null, usage: { input_tokens: 10, output_tokens: 0 } } },
    { type: "content_block_start", index: 0, content_block: tool
      ? { type: "tool_use", id: "call_1", name, input: {} } : { type: "text", text: "" } },
    { type: "content_block_delta", index: 0, delta: tool
      ? { type: "input_json_delta", partial_json: args } : { type: "text_delta", text: answer } },
    { type: "content_block_stop", index: 0 },
    { type: "message_delta", delta: { stop_reason: tool ? "tool_use" : "end_turn", stop_sequence: null },
      usage: { output_tokens: 6 } },
    { type: "message_stop" },
  ];
}

async function cli(cwd, state, model, token) {
  const child = spawn(executable, ["--workspace", cwd, "--state-dir", state, "--session", "fixture", "--", "read note"],
    { timeout: 20_000, env: { PATH: process.env.PATH, JAVA_HOME: process.env.JAVA_HOME,
      AUTODEV3_MODEL: model.id, AUTODEV3_BASE_URL: model.baseUrl, AUTODEV3_API_KEY: token, AUTODEV3_API: model.api,
      AUTODEV3_ACCOUNT_ID: account } });
  let out = "", err = "";
  child.stdin.end();
  child.stdout.setEncoding("utf8").on("data", part => { out += part; });
  child.stderr.setEncoding("utf8").on("data", part => { err += part; });
  const [status] = await once(child, "close");
  assert.equal(status, 0, err);
  assert.equal(out.trim(), answer);
  assert(!err.includes(token));
  const files = await readdir(state, { recursive: true, withFileTypes: true });
  assert(files.some(file => file.name.endsWith(".jsonl")));
  for (const file of files.filter(entry => entry.isFile())) {
    assert(!(await readFile(join(file.parentPath, file.name), "utf8")).includes(token));
  }
}

async function node(cwd, _state, model, token) {
  const { session } = await createAgentSession({
    cwd, model, getApiKey: () => token, tools: [createReadTool(cwd)],
    streamFn: model.api !== "openai-codex-responses" ? undefined
      : (selected, context, options) => streamModel(selected, context, { ...options, accountId: account }),
  });
  try {
    await session.prompt("read note");
    assert.equal(session.messages.at(-1).content.at(-1)?.text, answer, session.messages.at(-1).errorMessage);
    assert(!JSON.stringify(session.messages).includes(token));
  } finally {
    session.dispose();
  }
}

const protocols = [
  ["openai-completions", "/v1/chat/completions", completions],
  ["openai-responses", "/v1/responses", responses],
  ["openai-codex-responses", "/v1/codex/responses", responses],
  ["anthropic-messages", "/v1/messages", messages],
  ["mistral-conversations", "/v1/chat/completions", completions],
  ["pi-messages", "/v1/messages", gateway],
];

for (const client of [cli, node]) {
  for (const [api, endpoint, frames] of protocols) {
    test(client.name + " runs a real file tool through " + api + " over loopback", { timeout: 30000 }, async t => {
      const temp = await mkdtemp(join(tmpdir(), "autodev3-wire-"));
      t.after(() => rm(temp, { recursive: true, force: true }));
      const cwd = join(temp, "repo");
      const token = randomUUID();
      const content = randomUUID();
      await mkdir(cwd);
      await writeFile(join(cwd, "note.txt"), content);
      const requests = [];
      const server = createServer(async (request, response) => {
        let body = "";
        for await (const chunk of request) body += chunk;
        requests.push({ path: request.url, headers: request.headers, body: JSON.parse(body) });
        response.writeHead(200, { "content-type": "text/event-stream" });
        for (const event of frames(requests.length === 1)) {
          if (event.type) response.write("event: " + event.type + "\n");
          response.write("data: " + JSON.stringify(event) + "\n\n");
        }
        if (frames === completions) response.write("data: [DONE]\n\n");
        response.end();
      });
      server.listen(0, "127.0.0.1");
      await once(server, "listening");
      t.after(() => { server.closeAllConnections(); server.close(); });
      const model = { provider: "local", api, id: "fixture", contextWindow: 8192, maxTokens: 2048,
        baseUrl: "http://127.0.0.1:" + server.address().port + "/v1" };
      await client(cwd, join(temp, "state"), model, token);
      assert.equal(requests.length, 2);
      for (const { path, headers, body } of requests) {
        assert.equal(path, endpoint);
        if (frames !== gateway) assert.equal(body.stream, true);
        assert.equal(body.model, "fixture");
        const tools = frames === gateway ? body.context.messages.flatMap(m => m.toolsAdded ?? []) : body.tools;
        assert.ok(tools.some(tool => (tool.function ?? tool).name === name));
        assert(!JSON.stringify(body).includes(token));
        assert.equal(headers.authorization, frames === messages ? undefined : "Bearer " + token);
        assert.equal(headers["x-api-key"], frames === messages ? token : undefined);
        assert.equal(headers["chatgpt-account-id"], api === "openai-codex-responses" ? account : undefined);
        if (frames === messages) assert.ok(headers["anthropic-version"]);
      }
      assert(!JSON.stringify(requests[0].body).includes(content));
      const second = requests[1].body;
      let toolResult;
      if (frames === responses) {
        toolResult = second.input.find(item => item.type === "function_call_output");
        assert.equal(toolResult.call_id, "call_1");
      } else if (frames === gateway) {
        toolResult = second.context.messages.find(item => item.role === "toolResult");
        assert.equal(toolResult.toolCallId, callId);
      } else if (frames === completions) {
        toolResult = second.messages.find(item => item.role === "tool");
        assert.equal(toolResult.tool_call_id, callId);
      } else {
        toolResult = second.messages.flatMap(item => item.content).find(item => item.type === "tool_result");
        assert.equal(toolResult.tool_use_id, "call_1");
      }
      assert(JSON.stringify(toolResult).includes(content));
    });
  }
}
