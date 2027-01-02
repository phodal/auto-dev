// Run against a disposable, approval-enabled server. No credentials are printed or included in screenshots.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdirSync } from 'node:fs';
import { setTimeout as delay } from 'node:timers/promises';
import { join, resolve } from 'node:path';
import { pathToFileURL, fileURLToPath } from 'node:url';
const [origin, home, output, packageDir] = process.argv.slice(2);
assert(origin && home && output && packageDir, 'Expected origin, private state, screenshot directory, Playwright package directory');
const { chromium, webkit, devices } = await import(pathToFileURL(resolve(packageDir, 'index.mjs')));
const cli = fileURLToPath(new URL('../../cli/build/install/autodev3/bin/autodev3', import.meta.url));
const run = (...args) => execFileSync(cli, [...args, '--state-dir', home], {encoding: 'utf8', timeout: 20000}).trim();
const browsers = [], errors = [];
mkdirSync(output, { recursive: true });
const capture = (page, name) => page.screenshot({path: join(output, name + '.png'), caret: 'initial'});
async function layout(page) {
  const result = await page.evaluate(() => {
    const controls = ['title','connection','compose','send','approve','deny'];
    const outside = controls.filter(id => {
      const box = document.getElementById(id).getBoundingClientRect();
      return box.width && (box.left < -1 || box.right > innerWidth + 1 || box.bottom > innerHeight + 1);
    });
    return {overflow: document.documentElement.scrollWidth > innerWidth, outside};
  });
  assert.deepEqual(result, {overflow: false, outside: []});
}
async function open(engine, options, name) {
  const browser = await engine.launch();
  browsers.push(browser);
  const page = await browser.newPage({...options, locale:'zh-CN'});
  page.setDefaultTimeout(15000);
  page.on('pageerror', error => errors.push(error.message));
  page.on('console', m => {if (m.type() === 'error' && !m.text().includes('Failed to load resource')) console.error(m.text().slice(0, 260));});
  await page.goto(origin);
  await capture(page, name + '-pair');
  await page.locator('#code').fill(run('server','pair'));
  await page.locator('#join').click();
  await page.locator('[data-online=true]').waitFor();
  await layout(page);
  return page;
}
async function checkReopenedDialog(page) {
  const pending = Promise.withResolvers();
  const timeout = setTimeout(() => pending.reject(Error('Session creation was not sent')), 15000);
  const intercept = route => {
    if (route.request().method() !== 'POST') return route.continue();
    pending.resolve(route);
  };
  await page.route('**/v1/sessions', intercept);
  try {
    await page.locator('#create').click();
    await page.locator('#newId').fill('cancelled');
    await page.locator('#confirm').click();
    const route = await pending.promise;
    await page.locator('#cancel').click();
    await page.locator('#create').click();
    await page.locator('#newId').fill('another');
    const ready = await page.locator('#confirm').isEnabled();
    const response = page.waitForResponse(reply => reply.request() === route.request());
    await route.fulfill({json:{id:'cancelled'}});
    await (await response).finished();
    await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
    assert.equal(await page.locator('#newSession').isVisible(), true);
    assert.equal(await page.locator('#newId').inputValue(), 'another');
    assert.equal(await page.locator('#title').innerText(), 'main');
    assert(ready, 'Reopened dialog must allow an immediate submission');
    await page.locator('#cancel').click();
  } finally {
    clearTimeout(timeout);
    await page.unroute('**/v1/sessions', intercept);
  }
  console.log('late creation response did not change the new dialog or selection');
}
async function completedReply(requestId) {
  const end = Date.now() + 210000;
  while (Date.now() < end) {
    const result = JSON.parse(run('attach', 'main', '--status', requestId, '--json'));
    assert.equal(result.requestId, requestId);
    if (result.status === 'COMPLETED') {
      assert(result.answer?.trim(), 'Expected a final assistant reply');
      return result.answer.trim();
    }
    assert(['QUEUED','READY','WAITING','RUNNING','VERIFYING'].includes(result.status), result.status);
    await delay(1000);
  }
  throw Error(`Request ${requestId} did not finish`);
}
async function verifyReply(page, turn, answer) {
  // A tool turn may include intermediate assistant text. Check the final reply after this user turn.
  await page.waitForFunction(({turn, answer}) => {
    const log = document.getElementById('messages');
    const last = log.lastElementChild;
    return log.querySelectorAll('.user').length === turn && last?.classList.contains('assistant') &&
      last.querySelector('p').textContent.trim() === answer;
  }, {turn, answer});
}
try {
  const phone = await open(webkit, devices['iPhone 13'], 'phone');
  const desktop = await open(chromium, {viewport: {width:1280,height:800}}, 'desktop');
  await checkReopenedDialog(desktop);
  const send = async (page, text) => {
    await page.locator('#prompt').fill(text);
    await page.locator('#send').click();
    await page.locator('#approval').waitFor();
    assert.equal(await page.locator('#original').textContent(), text);
  };
  const first = '请记住交接编号 WX-7429，只回复这个编号。';
  run('attach','main','--send', first, '--request-id', 'first');
  await phone.locator('#approval').waitFor();
  assert.equal(await phone.locator('#original').textContent(), first);
  await desktop.locator('#approval').waitFor();
  await layout(phone);
  await capture(phone, 'phone-approve');
  await desktop.context().setOffline(true);
  await phone.locator('#approve').click();
  const answer = await completedReply('first');
  await verifyReply(phone, 1, answer);
  assert.match(answer,/WX-7429/);
  console.log('phone approved submitted request, provider returned the code');
  await desktop.getByText('正在重连').waitFor();
  await desktop.context().setOffline(false);
  await verifyReply(desktop, 1, answer);
  await phone.reload();
  await verifyReply(phone, 1, answer);
  const second = '刚才的交接编号是什么？只回复编号。';
  await send(desktop, second);
  await phone.locator('#approval').waitFor();
  const recallId = await phone.locator('#requestId').textContent();
  await phone.locator('#approve').click();
  const recalled = await completedReply(recallId);
  await verifyReply(desktop, 2, recalled);
  assert.match(recalled,/WX-7429/);
  await verifyReply(phone, 2, recalled);
  console.log('desktop reconnected, mobile reloaded, conversation recalled on both');
  await send(phone, '请读取 README.md，原样回复文件里的一行内容。');
  await desktop.locator('#approval').waitFor();
  await capture(phone, 'phone-handoff');
  await capture(desktop, 'desktop-handoff');
  const readId = await desktop.locator('#requestId').textContent();
  await desktop.locator('#approve').click();
  const readback = await completedReply(readId);
  await verifyReply(phone, 3, readback);
  assert.match(readback,/indigo voyage 7284/);
  await verifyReply(desktop, 3, readback);
  for (const [name,page] of [['desktop', desktop],['phone',phone]]) {
    await layout(page);
    await capture(page,name+'-chat');
  }
  console.log('desktop approved mobile submission, read-only workspace checked');
  await phone.locator('#prompt').fill('草稿不应串到另一个会话');
  await phone.locator('#showMenu').click();
  await phone.locator('#create').click();
  await phone.locator('#newId').fill('_review');
  await phone.locator('#confirm').click();
  await phone.getByText('请检查会话名称，首尾须为英文字母或数字。').waitFor();
  await phone.locator('#newId').fill('review.1');
  await phone.locator('#confirm').click();
  await phone.locator('#empty').waitFor();
  assert.equal(await phone.locator('#prompt').inputValue(), '');
  // Simulate a lost acknowledgement after the server has already accepted the request.
  const sent = [];
  await phone.route('**/sessions/review.1/submissions', async route => {
    sent.push(route.request().postDataJSON().requestId);
    if (sent.length > 1) return route.continue();
    const response = await route.fetch();
    assert.equal(response.status(), 202);
    await route.abort();
  });
  const literal = '<strong>保留原文</strong>';
  await phone.locator('#prompt').fill(literal);
  await phone.locator('#send').click();
  await phone.getByText('提交未确认，直接重试会保留请求编号。').waitFor();
  // A temporary proxy error must not replace the unresolved submission notice.
  await phone.route('**/sessions/review.1', route => route.fulfill({status: 502}), {times: 1});
  await phone.locator('#pollError').waitFor();
  assert.match(await phone.locator('#pollError').textContent(), /502/);
  await phone.locator('#pollError').waitFor({state:'hidden'});
  await phone.locator('#connection[data-online=true]').waitFor();
  assert.match(await phone.locator('#problem').textContent(), /提交未确认/);
  assert.equal(await phone.locator('#prompt').inputValue(), literal);
  await phone.locator('#send').click();
  await phone.locator('#approval').waitFor();
  await phone.waitForFunction(() => document.getElementById('prompt').value === '');
  assert.equal(sent.length, 2);
  assert.equal(sent[0], sent[1]);
  assert.equal(await phone.locator('#original').textContent(), literal);
  assert.equal(await phone.locator('#original strong').count(), 0);
  await desktop.locator('nav button[title="review.1"][data-waiting="true"]').waitFor({timeout:20000});
  assert.equal(await desktop.locator('#title').innerText(), 'main');
  assert.equal(await desktop.locator('#approval').isVisible(),false);
  const portrait = phone.viewportSize();
  await phone.setViewportSize({width:320,height:568});
  await layout(phone);
  await capture(phone, 'phone-narrow');
  await phone.setViewportSize(portrait);
  await phone.waitForFunction(() => Math.abs(document.getElementById('app').clientHeight - visualViewport.height) <= 1);
  await layout(phone);
  await phone.setViewportSize({width:320,height:568});
  await layout(phone);
  run('attach','review.1','--send','队列里第二条','--request-id','behind');
  await phone.getByText('另有 1 条消息排队中').waitFor();
  assert.equal(await phone.locator('#original').textContent(), literal);
  await phone.locator('#deny').click();
  await phone.getByText('队列里第二条',{exact:true}).waitFor();
  await phone.locator('#deny').click();
  await phone.getByText('上一次请求已拒绝').waitFor();
  await phone.locator('#showMenu').click();
  await phone.getByRole('button',{name:'main',exact:true}).click();
  await verifyReply(phone, 3, readback);
  assert.equal(await phone.locator('#prompt').inputValue(), '草稿不应串到另一个会话');
  await phone.locator('#showMenu').click();
  await phone.locator('#logout').click();
  await phone.locator('#login').waitFor();
  assert.equal(await phone.evaluate(() => sessionStorage.length), 0);
  await desktop.locator('#logout').click();
  await desktop.locator('#login').waitFor();
  assert.deepEqual(errors, []);
  console.log('320px, lost response retry, waiting badge, FIFO decisions, drafts, logout passed');
} finally {
  await Promise.allSettled(browsers.map(b => b.close()));
  if (errors.length) console.error(errors);
}
