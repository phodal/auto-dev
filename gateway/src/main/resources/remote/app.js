const el = id => document.getElementById(id);
const small = matchMedia('(max-width: 740px)');
const storageKey = 'autodev.remote';
const drafts = new Map();
let token = sessionStorage.getItem(storageKey);
let selected = sessionStorage.getItem('autodev.session') || 'main';
let view, etag, refreshTimer, refreshController;
let lastList = 0, generation = 0, deciding = false;
const labels = {
  QUEUED: '请求已排队', READY: '准备执行', RUNNING: '正在处理…', VERIFYING: '正在核对执行结果…',
  TIMED_OUT: '上一次请求已超过审批期限', DENIED: '上一次请求已拒绝', CANCELLED: '上一次请求已取消',
  UNKNOWN: '执行结果未知，队列已暂停。请在服务端核对。', FAILED: '执行失败，队列已暂停。请在服务端核对或新建会话。',
};
class HttpError extends Error {
  constructor(status) {
    super(({401: '授权已失效，请重新配对。', 404: '未找到会话。', 409: '请求已变更，请核对最新状态。',
      400: '请检查提交的内容。', 413: '消息过长，请分段发送。'})[status] || `服务暂时不可用（HTTP ${status}）`);
    this.status = status;
  }
}
async function api(path, {body, tag, signal, bearer = token} = {}) {
  const headers = {};
  if (bearer) headers.Authorization = `Bearer ${bearer}`;
  if (body) headers['Content-Type'] = 'application/json';
  if (tag) headers['If-None-Match'] = tag;
  const controller = new AbortController();
  const abort = () => controller.abort();
  signal?.addEventListener('abort', abort, {once: true});
  const timer = setTimeout(abort, 15000);
  try {
    if (signal?.aborted) abort();
    const response = await fetch(`/v1${path}`, {method: body ? 'POST' : 'GET', headers,
      body: body ? JSON.stringify(body) : undefined, signal: controller.signal, cache: 'no-store', redirect: 'error', credentials: 'omit'});
    if (response.status === 304) return null;
    if (response.status === 401 && bearer && bearer === token) reset('授权已失效，请重新配对。');
    if (!response.ok) throw new HttpError(response.status);
    return {data: response.headers.get('Content-Type')?.includes('application/json') ? await response.json() : null,
      tag: response.headers.get('ETag')};
  } finally {
    clearTimeout(timer);
    signal?.removeEventListener('abort', abort);
  }
}
function menu(open) {
  open = small.matches && open;
  el('sidebar').classList.toggle('open', open);
  el('room').inert = open;
  el('shade').hidden = !open;
  el('showMenu').setAttribute('aria-expanded', String(open));
  if (open) el('hideMenu').focus();
}
function connection(online, text) {
  el('connection').dataset.online = online;
  el('connection').textContent = text;
}
function reset(message = '') {
  generation++;
  clearTimeout(refreshTimer);
  refreshController?.abort();
  token = view = etag = null;
  selected = 'main';
  el('model').removeAttribute('title');
  el('requestId').removeAttribute('title');
  sessionStorage.removeItem(storageKey);
  sessionStorage.removeItem('autodev.session');
  drafts.clear();
  menu(false);
  el('newSession').close();
  delete el('sessions').dataset.ids;
  el('app').hidden = true;
  el('login').hidden = false;
  for (const id of ['model', 'title', 'messages', 'original', 'sessions', 'requestId', 'problem', 'pollError', 'status']) el(id).replaceChildren();
  el('prompt').value = el('code').value = el('newId').value = '';
  el('pairError').textContent = message;
  el('code').focus();
}
function draft() {
  if (!drafts.has(selected)) drafts.set(selected, {text: '', retry: null});
  return drafts.get(selected);
}
function resize() {
  const field = el('prompt');
  const sending = draft().sending;
  field.style.height = 'auto';
  field.style.height = `${field.scrollHeight}px`;
  el('send').disabled = !view || sending || !field.value.trim() || ['UNKNOWN', 'FAILED'].includes(view.current?.status);
  field.readOnly = sending;
  el('approve').disabled = el('deny').disabled = deciding;
}
function select(id) {
  generation++;
  selected = id;
  sessionStorage.setItem('autodev.session', id);
  menu(false);
  view = etag = null;
  deciding = false;
  lastList = 0;
  el('title').textContent = id;
  el('messages').replaceChildren();
  el('prompt').value = draft().text;
  el('problem').textContent = draft().retry ? '上一次提交未确认，原文重试会保留请求编号。' : '';
  el('status').textContent = el('original').textContent = el('pollError').textContent = '';
  el('empty').hidden = el('approval').hidden = true;
  connection(false, '连接中');
  resize();
  refresh();
}
function list(data) {
  el('model').textContent = el('model').title = data.model;
  el('policy').textContent = (data.readOnly ? '工作区只读' : '仅对话') + (data.approval ? ' · 逐条审批' : '');
  const nav = el('sessions');
  const ids = data.sessions.map(row => row.id);
  if (!ids.includes(selected)) { select(ids[0] || 'main'); return; }
  if (JSON.stringify(ids) !== nav.dataset.ids) {
    nav.dataset.ids = JSON.stringify(ids);
    nav.replaceChildren(...ids.map(id => {
      const button = document.createElement('button');
      const name = document.createElement('span');
      const icon = el('create').querySelector('svg').cloneNode(true);
      icon.querySelector('use').setAttribute('href', '#chat');
      name.textContent = button.title = id;
      button.append(icon, name);
      button.onclick = () => id === selected ? menu(false) : select(id);
      return button;
    }));
  }
  for (const [index, item] of Array.from(nav.children).entries()) {
    item.setAttribute('aria-current', String(item.title === selected));
    item.dataset.waiting = String(data.sessions[index].waiting);
  }
  markWaiting();
}
function markWaiting() {
  let count = 0;
  for (const item of el('sessions').children) {
    if (item.title === selected && view) item.dataset.waiting = String(view.current?.status === 'WAITING');
    if (item.title !== selected && item.dataset.waiting === 'true') count++;
  }
  el('showMenu').dataset.waiting = String(count > 0);
  el('showMenu').setAttribute('aria-label', count ? `会话列表，另有 ${count} 个会话待审批` : '会话列表');
}
function render(data) {
  const timeline = el('timeline');
  const follow = !view || timeline.scrollHeight - timeline.clientHeight - timeline.scrollTop < 72;
  const log = el('messages');
  const lines = data.messages;
  let common = 0;
  while (common < lines.length && view?.messages[common]?.text === lines[common].text &&
         view.messages[common].role === lines[common].role) common++;
  while (log.childElementCount > common) log.lastElementChild.remove();
  for (const line of lines.slice(common)) {
    const article = document.createElement('article');
    article.className = line.role;
    article.setAttribute('aria-label', line.role === 'user' ? '你' : 'AutoDev');
    if (line.role === 'assistant') {
      const icon = new Image(30, 30);
      icon.src = '/icon.svg'; icon.alt = '';
      article.append(icon);
    }
    const text = document.createElement('p');
    text.textContent = line.text;
    article.append(text);
    log.append(article);
  }
  const current = data.current;
  const waiting = current?.status === 'WAITING';
  el('empty').hidden = !!(lines.length || current);
  el('approval').hidden = !waiting;
  if (waiting) {
    if (el('requestId').title !== current.requestId) el('original').scrollTop = 0;
    el('original').textContent = current.text;
    el('requestId').textContent = el('requestId').title = current.requestId;
    const time = new Date(current.untilMillis).toLocaleTimeString('zh-CN', {hour12: false});
    el('deadline').textContent = `${time} 截止`;
  }
  const queued = data.queued ? `另有 ${data.queued} 条消息排队中` : '';
  el('status').textContent = [labels[current?.status], queued].filter(Boolean).join(' · ');
  view = data;
  markWaiting();
  resize();
  if (follow) timeline.scrollTop = timeline.scrollHeight;
}
async function refresh() {
  clearTimeout(refreshTimer);
  refreshController?.abort();
  if (!token || document.hidden) return;
  const {signal} = refreshController = new AbortController();
  let delay = 1250;
  try {
    if (Date.now() - lastList > 8000) {
      const result = await api('/sessions', {signal});
      if (signal.aborted) return;
      lastList = Date.now();
      list(result.data);
    }
    if (signal.aborted) return;
    const result = await api(`/sessions/${encodeURIComponent(selected)}`, {tag: etag, signal});
    if (signal.aborted) return;
    if (result && result.data.id !== selected) throw Error('Session mismatch');
    if (result) {
      render(result.data);
      etag = result.tag;
    }
    el('pollError').textContent = '';
    connection(true, '已连接');
  } catch (error) {
    if (signal.aborted) return;
    connection(false, '正在重连');
    el('pollError').textContent = error instanceof HttpError ? error.message : '';
    delay = 3000;
  } finally {
    if (!signal.aborted && token) refreshTimer = setTimeout(refresh, delay);
  }
}
function enter() {
  el('login').hidden = true;
  el('app').hidden = false;
  delete el('sessions').dataset.ids;
  select(selected);
}
el('pair').onsubmit = async event => {
  event.preventDefault();
  if (!window.isSecureContext) { el('pairError').textContent = '请使用受信的 HTTPS 或本机回环地址。'; return; }
  el('join').disabled = true;
  el('pairError').textContent = '';
  try {
    const result = await api('/pair', {body: {code: el('code').value}, bearer: null});
    token = result.data.token;
    sessionStorage.setItem(storageKey, token);
    el('code').value = '';
    enter();
  } catch (error) {
    el('pairError').textContent = error.status === 401 ? '配对码无效或已过期，请重新生成。' : '连接失败，请检查服务和网络。';
  } finally { el('join').disabled = false; }
};
el('logout').onclick = async () => {
  const bearer = token;
  reset();
  try { await api('/logout', {body: {}, bearer}); } catch {
    if (!token) el('pairError').textContent = '本机已退出，服务端撤销未确认。重启服务可撤销所有设备。';
  }
};
el('showMenu').onclick = () => menu(true);
el('hideMenu').onclick = el('shade').onclick = () => menu(false);
small.onchange = () => menu(false);
document.addEventListener('keydown', event => { if (event.key === 'Escape') menu(false); });
let dialogGeneration = 0;
el('create').onclick = () => {
  menu(false);
  dialogGeneration++;
  el('confirm').disabled = false;
  el('newId').value = el('createError').textContent = '';
  el('newSession').showModal();
  el('newId').focus();
};
el('cancel').onclick = () => el('newSession').close();
el('newForm').onsubmit = async event => {
  event.preventDefault();
  const id = el('newId').value.trim();
  if (!/^[A-Za-z0-9](?:[A-Za-z0-9._-]{0,62}[A-Za-z0-9])?$/.test(id)) {
    el('createError').textContent = '请检查会话名称，首尾须为英文字母或数字。';
    return;
  }
  if (el('confirm').disabled) return;
  const version = generation, opening = dialogGeneration;
  const current = () => generation === version && dialogGeneration === opening && el('newSession').open;
  el('confirm').disabled = true;
  try {
    await api('/sessions', {body: {id}});
    if (!current()) return;
    el('newSession').close();
    select(id);
  } catch (error) {
    if (current()) el('createError').textContent = error instanceof HttpError ? error.message : '创建失败，请检查网络后重试。';
  } finally {
    if (current()) el('confirm').disabled = false;
  }
};
el('prompt').oninput = () => {
  draft().text = el('prompt').value;
  if (draft().retry && draft().retry.text !== draft().text) {
    draft().retry = null;
    el('problem').textContent = '内容已修改，将作为新请求发送。';
  }
  resize();
};
el('prompt').onkeydown = event => {
  if (event.key === 'Enter' && !event.shiftKey && !event.isComposing && event.keyCode !== 229 && !small.matches) {
    event.preventDefault();
    if (!el('send').disabled) el('compose').requestSubmit();
  }
};
el('compose').onsubmit = async event => {
  event.preventDefault();
  if (el('send').disabled) return;
  const item = draft();
  const body = item.retry ||= {requestId: crypto.randomUUID(), text: el('prompt').value};
  item.sending = true;
  resize();
  el('problem').textContent = '';
  try {
    await api(`/sessions/${encodeURIComponent(selected)}/submissions`, {body});
    if (item.retry === body) { item.text = ''; item.retry = null; }
    if (item !== drafts.get(selected)) return;
    el('prompt').value = '';
    el('status').textContent = '请求已提交';
    refresh();
  } catch (error) {
    if (item === drafts.get(selected)) el('problem').textContent = error instanceof HttpError ? error.message : '提交未确认，直接重试会保留请求编号。';
  } finally {
    item.sending = false;
    if (item === drafts.get(selected)) { resize(); if (!small.matches) el('prompt').focus(); }
  }
};
async function decide(approved) {
  const version = generation, request = view?.current;
  if (deciding || request?.status !== 'WAITING') return;
  deciding = true;
  resize();
  el('problem').textContent = '';
  try {
    await api(`/sessions/${encodeURIComponent(selected)}/submissions/${encodeURIComponent(request.requestId)}/decision`,
      {body: {id: `decision-${request.requestId}`, approved}});
  } catch (error) {
    if (generation === version) el('problem').textContent = error instanceof HttpError ? error.message : '审批未确认，正在获取最新状态。';
  } finally {
    if (generation === version) { deciding = false; resize(); refresh(); }
  }
}
el('approve').onclick = () => decide(true);
el('deny').onclick = () => decide(false);
document.addEventListener('visibilitychange', refresh);
window.addEventListener('online', refresh);
window.addEventListener('pageshow', event => { if (event.persisted) refresh(); });
// Keep the composer above the mobile keyboard without disabling pinch zoom.
function fitKeyboard() {
  const viewport = window.visualViewport;
  if (!viewport || viewport.scale !== 1) return;
  el('app').style.setProperty('--viewport', `${viewport.height}px`);
}
window.visualViewport?.addEventListener('resize', fitKeyboard);
fitKeyboard();
if (token) enter();
