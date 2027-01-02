// Run against a disposable, approval-enabled server. No credentials are printed or included in screenshots.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdirSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { pathToFileURL, fileURLToPath } from 'node:url';
const [origin, home, output, packageDir] = process.argv.slice(2);
assert(origin && home && output && packageDir, 'Expected origin, private state, screenshot directory, Playwright package directory');
const { chromium, webkit, devices } = await import(pathToFileURL(resolve(packageDir, 'index.mjs')));
const cli = fileURLToPath(new URL('../../cli/build/install/autodev3/bin/autodev3', import.meta.url));
const run = (...args) => execFileSync(cli, [...args, '--state-dir', home], {encoding: 'utf8', timeout: 20000}).trim();
const browsers = [], errors = [];
mkdirSync(output, { recursive: true });
const capture = (page, name) => page.screenshot({path: join(output, name + '.png'), animations: 'disabled'});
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
const waitForReply = async (page, count) => {
  await page.waitForFunction(n => document.querySelectorAll('.assistant').length === n || document.getElementById('status').textContent.includes('失败'), count, {timeout: 210000});
  assert.equal(await page.locator('.assistant').count(), count);
  return (await page.locator('.assistant p').last().innerText()).trim();
};
try {
  const phone = await open(webkit, devices['iPhone 13'], 'phone');
  const desktop = await open(chromium, {viewport: {width:1280,height:800}}, 'desktop');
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
  const answer = await waitForReply(phone, 1);
  assert.match(answer,/WX-7429/);
  console.log('phone approved submitted request, provider returned the code');
  await desktop.context().setOffline(false);
  assert.equal(await waitForReply(desktop, 1), answer);
  await phone.reload();
  assert.equal(await waitForReply(phone, 1), answer);
  const second = '刚才的交接编号是什么？只回复编号。';
  await send(desktop, second);
  await phone.locator('#approval').waitFor();
  await phone.locator('#approve').click();
  const recalled = await waitForReply(desktop, 2);
  assert.match(recalled,/WX-7429/);
  assert.equal(await waitForReply(phone, 2), recalled);
  console.log('desktop reconnected, mobile reloaded, conversation recalled on both');
  await send(phone, '请读取 README.md，原样回复文件里的一行内容。');
  await desktop.locator('#approval').waitFor();
  await capture(phone, 'phone-handoff');
  await capture(desktop, 'desktop-handoff');
  await desktop.locator('#approve').click();
  const readback = await waitForReply(phone, 3);
  assert.match(readback,/indigo voyage 7284/);
  assert.equal(await waitForReply(desktop,3), readback);
  for (const [name,page] of [['desktop', desktop],['phone',phone]]) {
    await layout(page);
    await capture(page,name+'-chat');
  }
  console.log('desktop approved mobile submission, read-only workspace checked');
  await phone.locator('#prompt').fill('草稿不应串到另一个会话');
  await phone.locator('#showMenu').click();
  await phone.locator('#create').click();
  await phone.locator('#newId').fill('review');
  await phone.locator('#confirm').click();
  await phone.locator('#empty').waitFor();
  assert.equal(await phone.locator('#prompt').inputValue(), '');
  await send(phone, '<strong>保留原文</strong>');
  assert.equal(await phone.locator('#original strong').count(), 0);
  await phone.setViewportSize({width:320,height:568});
  await layout(phone);
  await phone.locator('#deny').click();
  await phone.getByText('上一次请求已拒绝').waitFor();
  await phone.locator('#showMenu').click();
  await phone.getByRole('button',{name:'main',exact:true}).click();
  await waitForReply(phone,3);
  assert.equal(await phone.locator('#prompt').inputValue(), '草稿不应串到另一个会话');
  await phone.locator('#showMenu').click();
  await phone.locator('#logout').click();
  await phone.locator('#login').waitFor();
  assert.equal(await phone.evaluate(() => sessionStorage.length), 0);
  await desktop.locator('#logout').click();
  await desktop.locator('#login').waitFor();
  assert.deepEqual(errors, []);
  console.log('320px, original text, denial, drafts, logout passed');
} finally {
  await Promise.allSettled(browsers.map(b => b.close()));
  if (errors.length) console.error(errors);
}
