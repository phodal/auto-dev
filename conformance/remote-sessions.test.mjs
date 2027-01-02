import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { once } from 'node:events';
import { mkdir, mkdtemp, readFile, readdir, rm, stat, writeFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { setTimeout as delay } from 'node:timers/promises';
import { fileURLToPath } from 'node:url';

const cli = fileURLToPath(new URL('../cli/build/install/autodev3/bin/autodev3', import.meta.url));
async function until(check, why) {
  const end = Date.now() + 30000;
  while (Date.now() < end) {
    const result = await check();
    if (result) return result;
    await delay(100);
  }
  throw Error(why);
}

async function fixture(t, usage) {
  const root = await mkdtemp(join(tmpdir(), 'autodev-remote-'));
  const home = join(root, 'server'), other = join(root, 'device'), repo = join(root, 'repo');
  await mkdir(repo);
  await writeFile(join(repo, 'README.md'), 'read-only test');
  const key = 'fixture-only-model-key';
  const calls = [], children = new Set();
  const provider = createServer(async (request, response) => {
    const chunks = [];
    for await (const chunk of request) chunks.push(chunk);
    const body = JSON.parse(Buffer.concat(chunks));
    calls.push({body, authorized: request.headers.authorization === `Bearer ${key}`});
    const summary = body.messages.some(message => message.role === 'system' && message.content.includes('context summarization assistant'));
    const choice = { delta: { content: summary ? 'checkpoint-928' : 'reply ' + calls.length }, finish_reason: 'stop' };
    response.writeHead(200, {'Content-Type': 'text/event-stream'});
    response.end('data: ' + JSON.stringify({choices:[choice], usage}) + '\n\ndata: [DONE]\n\n');
  });
  provider.listen(0, '127.0.0.1');
  await once(provider, 'listening');
  const env = {PATH:process.env.PATH, JAVA_HOME:process.env.JAVA_HOME, HOME:root, JAVA_OPTS:'-Duser.home="'+root+'"'};
  const model = {AUTODEV3_MODEL:'fixture', AUTODEV3_API_KEY:key, AUTODEV3_BASE_URL:`http://127.0.0.1:${provider.address().port}/v1`};
  t.after(async () => {
    const left = [...children];
    for (const child of left) child.process.kill();
    await Promise.allSettled(left.map(child => child.closed));
    provider.closeAllConnections(); provider.close();
    await rm(root, {recursive:true,force:true});
  });
  function start(args, dir, extra = {}) {
    const child = spawn(cli, [...args, '--state-dir', dir], {cwd:repo, env:{...env,...extra}});
    const state = {process:child, out:'', err:'', closed:once(child,'close')};
    children.add(state);
    child.on('close', () => children.delete(state));
    child.stdout.setEncoding('utf8').on('data', text => state.out += text);
    child.stderr.setEncoding('utf8').on('data', text => state.err += text);
    return state;
  }
  async function run(dir, args, {input='',status=0,extra={}} = {}) {
    const child = start(args,dir,extra);
    child.process.stdin.end(input);
    const timer = setTimeout(() => child.process.kill('SIGKILL'),30000);
    const [code] = await child.closed.finally(() => clearTimeout(timer));
    assert(!child.err.includes(key) && !child.out.includes(key));
    assert.equal(code,status,child.err);
    return child.out.trim();
  }
  async function serve(...options) {
    const server = start(['server','--port','0',...options],home,model);
    const origin = await until(() => {
      if (server.process.exitCode != null) throw Error(server.err);
      return server.out.match(/http:\/\/127\.0\.0\.1:\d+\n/)?.[0].trim();
    },'Server did not start');
    const {token} = JSON.parse(await readFile(join(home,'owner.json'),'utf8'));
    assert(!server.err.includes(token) && !server.out.includes(token));
    const headers = {Authorization:'Bearer '+token};
    const snapshot = async () => {
      const response = await fetch(origin+'/v1/sessions/main',{headers});
      assert.equal(response.status,200);
      return response.json();
    };
    const wait = (status, id) => until(async () => {
      const data = await snapshot();
      return data.current?.status === status && (!id || data.current.requestId === id) && data;
    },'Did not reach '+status);
    return {origin,wait,snapshot,async stop() {
      server.process.kill(); await server.closed;
      assert.doesNotMatch(server.err, /Exception in thread/);
      assert(!server.err.includes(key) && !server.err.includes(token));
      assert(!(await readdir(home)).includes('owner.json'));
    }};
  }
  return {calls,home,other,repo,model,serve,run,start};
}

test('distributed server, paired CLI, approval after restart and idempotent handoff', {timeout:120000}, async t => {
  const {home,other,model,serve,run,start,calls} = await fixture(t);
  const first = await serve('--approval');
  const page = await fetch(first.origin);
  assert.match(await page.text(), /一次性配对码/);
  const pair = async origin => {
    const code = await run(home,['server','pair']);
    assert.match(code,/^[A-Z2-9]{4}(-[A-Z2-9]{4}){2}$/);
    await run(other,['pair','--server',origin],{input:code+'\n'});
    await run(other,['pair','--server',origin],{input:code+'\n',status:1});
    if (process.platform !== 'win32') assert.equal((await stat(join(other,'device.json'))).mode & 0o777,0o600);
  };
  await pair(first.origin);
  assert.equal(await run(other,['sessions']),'main');
  assert.equal(await run(other,['sessions','--create','project']),'main\nproject');
  const request = ['attach','main','--send','记住这条消息','--request-id','review.1','--json'];
  assert.equal(JSON.parse(await run(home,request)).requestId,'review.1');
  const pending = await first.wait('WAITING');
  assert.equal(pending.current.text,'记住这条消息');
  assert.deepEqual(JSON.parse(await run(other,['attach','main','--once','--json'])),pending);
  assert.equal(calls.length,0);
  await run(home,['server','--port','0','--approval'],{extra:model,status:1});
  const oldDevice = JSON.parse(await readFile(join(other,'device.json'),'utf8'));
  await first.stop();
  await run(home,['server','--port','0','--approval'],{extra:{...model,AUTODEV3_MODEL:'changed'},status:2});
  const second = await serve('--approval');
  assert.equal((await second.wait('WAITING')).current.untilMillis,pending.current.untilMillis);
  assert.equal((await fetch(second.origin+'/v1/sessions',{headers:{Authorization:'Bearer '+oldDevice.token}})).status,401);
  await pair(second.origin);
  const watcher = start(['attach','main'],other);
  await until(() => watcher.err.includes('记住这条消息'),'Interactive watcher did not show approval input');
  watcher.process.stdin.write('/approve review.1\n');
  await second.wait('COMPLETED');
  await until(() => watcher.out.includes('reply 1'),'Interactive client did not display the answer');
  watcher.process.stdin.end('/quit\n');
  assert.deepEqual(await watcher.closed,[0,null]);
  assert.equal(JSON.parse(await run(other,request)).answer,'reply 1');
  await run(other,['attach','main','--send','changed','--request-id','review.1'],{status:1});
  assert.equal(JSON.parse(await run(home,['attach','main','--status','review.1','--json'])).status,'COMPLETED');
  assert.equal(await run(other,['attach','main','--approve','review.1']),'DUPLICATE');
  await run(other,['attach','main','--deny','review.1'],{status:1});
  await run(home,['attach','main','--send','second','--request-id','r2']);
  await second.wait('WAITING','r2');
  await run(other,['attach','main','--deny','r2']);
  const denied = await second.wait('DENIED');
  assert.equal(denied.messages.length,2);
  assert.equal(calls.length,1);
  assert(calls[0].authorized);
  assert.deepEqual(calls[0].body.tools ?? [],[]);
  assert(!JSON.stringify(calls).includes(model.AUTODEV3_API_KEY));
  const idle = start(['attach','main'],other);
  await until(() => idle.err.includes('/quit'),'Interactive client was not ready');
  await run(other,['logout']);
  await until(() => idle.process.exitCode !== null,'Revoked device blocked on terminal input');
  assert.deepEqual(await idle.closed,[1,null]);
  assert.match(idle.err,/授权已失效/);
  assert(!(await readdir(other)).includes('device.json'));
  await run(other,['sessions'],{status:2});
  await second.stop();
});

test('workspace is opt-in and only the four read tools reach the model', {timeout:60000}, async t => {
  const {home,repo,model,serve,run,calls} = await fixture(t);
  await run(home,['server','--workspace',repo,'--allow-shell'],{extra:model,status:2});
  await run(join(repo,'private'),['server','--workspace',repo],{extra:model,status:2});
  const server = await serve('--workspace',repo);
  await run(home,['attach','main','--send','inspect']);
  await server.wait('COMPLETED');
  assert.deepEqual(calls[0].body.tools.map(tool => tool.function.name).sort(),['find','grep','ls','read']);
  await server.stop();
});

test('interactive attach reconnects after proxy errors and logout remains retryable', {timeout:60000}, async t => {
  const {other,run,start} = await fixture(t);
  let polls = 0, exits = 0;
  const proxy = createServer((req, res) => {
    req.resume();
    if (req.url === '/v1/pair') return res.end(JSON.stringify({token: 'a'.repeat(43)}));
    if (req.url === '/v1/logout') return res.writeHead(++exits === 1 ? 503 : 204).end();
    if (req.url !== '/v1/sessions/main') return res.writeHead(404).end();
    if (++polls === 2) return res.writeHead(502).end();
    const messages = polls > 2 ? [{role:'assistant', text:'reconnected'}] : [];
    res.end(JSON.stringify({id:'main', revision:polls, messages, current:null, queued:0}));
  });
  proxy.listen(0,'127.0.0.1');
  await once(proxy,'listening');
  t.after(() => { proxy.closeAllConnections(); proxy.close(); });
  await run(other,['pair','--server',`http://127.0.0.1:${proxy.address().port}`],{input:'fixture\n'});
  const watcher = start(['attach','main'],other);
  await until(() => {
    assert.equal(watcher.process.exitCode, null, watcher.err);
    return watcher.out.includes('reconnected');
  }, 'Interactive attach did not recover from a 502');
  assert.match(watcher.err,/正在重连/);
  watcher.process.stdin.end('/quit\n');
  assert.deepEqual(await watcher.closed,[0,null]);
  await run(other,['logout'],{status:1});
  assert((await readdir(other)).includes('device.json'));
  await run(other,['logout']);
  assert.equal(exits,2);
  assert(!(await readdir(other)).includes('device.json'));
});

test('remote compaction preserves the completed answer and resumes from the summary', {timeout:60000}, async t => {
  const {home,model,serve,run,calls} = await fixture(t, {prompt_tokens:90,completion_tokens:5,total_tokens:95});
  Object.assign(model, {AUTODEV3_CONTEXT_WINDOW:'100', AUTODEV3_RESERVE_TOKENS:'10', AUTODEV3_KEEP_RECENT_TOKENS:'1'});
  const first = await serve();
  const args = ['attach','main','--send','save this','--request-id','original','--json'];
  await run(home,args);
  const done = await first.wait('COMPLETED','original');
  assert.deepEqual(done.messages.map(message => message.text), ['save this','reply 1']);
  assert(calls.length > 1, 'Expected summary generation');
  assert(calls.every(call => call.authorized));
  const afterSummary = calls.length;
  await first.stop();
  await run(home,['server','--port','0'],{extra:{...model,AUTODEV3_KEEP_RECENT_TOKENS:'2'},status:2});
  const second = await serve();
  assert.equal(JSON.parse(await run(home,args)).answer,'reply 1');
  assert.equal(calls.length, afterSummary);
  await run(home,['attach','main','--send','continue','--request-id','next']);
  const continued = await second.wait('COMPLETED','next');
  assert.match(JSON.stringify(calls[afterSummary].body.messages), /checkpoint-928/);
  assert.equal(continued.messages.at(-1).text, `reply ${afterSummary+1}`);
  await second.stop();
});

test('interactive attach reconnects when a proxy sends headers but stalls the body', {timeout:60000}, async t => {
  const {other,run,start} = await fixture(t);
  let polls = 0;
  const proxy = createServer((req,res) => {
    req.resume();
    if (req.url === '/v1/pair') return res.end(JSON.stringify({token:'b'.repeat(43)}));
    assert.equal(req.url, '/v1/sessions/main');
    if (++polls === 2) {
      res.writeHead(200, {'Content-Type':'application/json'});
      res.write('{');
      return;
    }
    const messages = polls > 2 ? [{role:'assistant',text:'back online'}] : [];
    res.end(JSON.stringify({id:'main', revision:polls, messages, current:null, queued:0}));
  });
  proxy.listen(0,'127.0.0.1');
  await once(proxy,'listening');
  t.after(() => { proxy.closeAllConnections(); proxy.close(); });
  await run(other,['pair','--server',`http://127.0.0.1:${proxy.address().port}`],{input:'fixture\n'});
  const watcher = start(['attach','main'],other);
  await until(() => {
    assert.equal(watcher.process.exitCode, null, watcher.err);
    return watcher.out.includes('back online');
  }, 'Interactive attach blocked on a partial response');
  assert.match(watcher.err,/正在重连/);
  watcher.process.stdin.end('/quit\n');
  assert.deepEqual(await watcher.closed,[0,null]);
});
