// 通用 headless Edge / CDP 冒烟（V3 前端迁移各阶段复用）
// 用法: node cdp-smoke.mjs <cdpWsUrl> <pageUrl> <outPng>
// 输出逐项检查：Vue 挂载、canvas 非零、/state 轮询连通、外网请求（应为 0）、JS 异常（应为 0）
const [wsUrl, pageUrl, outPng] = process.argv.slice(2);
const fs = await import('node:fs/promises');
const sleep = ms => new Promise(r => setTimeout(r, ms));

const ws = new WebSocket(wsUrl);
let id = 0;
const pending = new Map();
const exceptions = [];
const consoleErrors = [];
const requests = [];
ws.addEventListener('message', ev => {
  const msg = JSON.parse(ev.data);
  if (msg.id && pending.has(msg.id)) { pending.get(msg.id)(msg); pending.delete(msg.id); }
  if (msg.method === 'Runtime.exceptionThrown') {
    const d = msg.params && msg.params.exceptionDetails;
    exceptions.push((d && (d.exception && d.exception.description || d.text)) || 'unknown');
  }
  if (msg.method === 'Runtime.consoleAPICalled' && msg.params.type === 'error') {
    consoleErrors.push((msg.params.args || []).map(a => a.value || a.description || '').join(' '));
  }
  if (msg.method === 'Network.requestWillBeSent') {
    requests.push(msg.params.request.url);
  }
});
await new Promise((res, rej) => { ws.addEventListener('open', res); ws.addEventListener('error', rej); });
function call(method, params = {}) {
  const myId = ++id;
  return new Promise(res => { pending.set(myId, res); ws.send(JSON.stringify({ id: myId, method, params })); });
}
async function ev(expr) {
  const r = await call('Runtime.evaluate', { expression: expr, returnByValue: true, awaitPromise: true });
  if (r.result && r.result.exceptionDetails) return 'EX:' + (r.result.exceptionDetails.text || '');
  return r.result && r.result.result ? r.result.result.value : r;
}

await call('Runtime.enable');
await call('Page.enable');
await call('Network.enable');
await call('Page.navigate', { url: pageUrl });
await sleep(5000);

const info = await ev(`JSON.stringify({
  title: document.title,
  appChildren: (document.getElementById('app') || {}).children ? document.getElementById('app').children.length : -1,
  hasShell: !!document.querySelector('.v3-app'),
  probe: (document.querySelector('.v3-app') || {getAttribute(){return null}}).getAttribute('data-probe'),
  canvas: (() => { const c = document.getElementById('simCanvas'); return c ? { w: c.clientWidth, h: c.clientHeight, bw: c.width, bh: c.height } : null; })(),
  metrics: Array.from(document.querySelectorAll('.v3-metric')).map(e => e.textContent.trim()),
  conn: (document.querySelector('.v3-conn') || {}).textContent ? document.querySelector('.v3-conn').textContent.trim() : null,
  connOk: !!document.querySelector('.v3-conn.ok')
})`);
console.log('page         :', info);

const external = requests.filter(u => !/^(http:\/\/(127\.0\.0\.1|localhost)[:/]|data:|blob:|about:)/.test(u));
console.log('requests     :', requests.length, 'external:', external.length);
if (external.length) console.log('externalList :', JSON.stringify(external.slice(0, 10)));
console.log('exceptions   :', exceptions.length ? exceptions.join(' || ') : 'none');
console.log('consoleErrors:', consoleErrors.length ? consoleErrors.join(' || ') : 'none');

if (outPng) {
  const shot = await call('Page.captureScreenshot', { format: 'png' });
  await fs.writeFile(outPng, Buffer.from(shot.result.data, 'base64'));
  console.log('png          :', outPng, (await fs.stat(outPng)).size, 'bytes');
}
ws.close();