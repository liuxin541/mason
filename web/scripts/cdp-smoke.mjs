// 通用 headless Edge / CDP 冒烟（V3 前端迁移各阶段复用）
// 用法: node cdp-smoke.mjs <cdpWsUrl> <pageUrl> <outPng> [engine:new|legacy]
// 输出逐项检查：Vue 挂载、布局容器、canvas 非零、/state 轮询（统计页）、右栏页签切换、
// AI 三面板 DOM 契约 + 引擎自适应（new=支持 AI / legacy=不支持降级）、外网请求（应为 0）、JS 异常（应为 0）
const [wsUrl, pageUrl, outPng, engine = 'new'] = process.argv.slice(2);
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

const shell = await ev(`JSON.stringify({
  title: document.title,
  appChildren: (document.getElementById('app') || {}).children ? document.getElementById('app').children.length : -1,
  hasContainer: !!document.querySelector('.container'),
  canvas: (() => { const c = document.getElementById('simCanvas'); return c ? { w: c.clientWidth, h: c.clientHeight, bw: c.width, bh: c.height } : null; })(),
  engineBtn: ((document.getElementById('engineBtn') || {}).textContent || '').trim(),
  rpTabs: Array.from(document.querySelectorAll('#rpTabs .rp-tab')).map(e => e.getAttribute('data-rp')),
  modelSelect: !!document.getElementById('modelSelect'),
  currentModel: (document.getElementById('currentModel') || {}).textContent,
  controlBtns: ['startBtn','pauseBtn','resumeBtn','stepBtn','resetBtn','mapBtn','togglePersonsBtn','btn-fit3d','noFireBtn'].filter(id => document.getElementById(id)).length,
  speedBtns: document.querySelectorAll('.speed-btn').length,
  engineModal: !!document.getElementById('engineModal'),
  modalDisplay: (document.getElementById('engineModal') || { style: {} }).style.display
})`);
console.log('shell        :', shell);

// V3-2：正式 three 渲染层（window.__mason3d / __stageInfo / __frameScene + loadingTip + 默认 BIM 模式）
const three = await ev(`JSON.stringify((() => {
  const h = (typeof window.__mason3d === 'function') ? window.__mason3d() : null;
  const info = (typeof window.__stageInfo === 'function') ? window.__stageInfo() : null;
  const tip = document.getElementById('loadingTip');
  const r = h && h.renderer ? h.renderer.info.render : null;
  return {
    hasHandle: !!h,
    hasInfo: !!info,
    hasFrameFn: typeof window.__frameScene === 'function' && !!(h && typeof h.frameScene === 'function'),
    frames: r ? r.frame : -1,
    triangles: r ? r.triangles : -1,
    sceneChildren: h && h.scene ? h.scene.children.length : -1,
    hasCamera: !!(h && h.camera && isFinite(h.camera.position.x)),
    hasControls: !!(h && h.controls && h.controls.target),
    loadingTipDisplay: tip ? tip.style.display : null,
    modelSelect: (document.getElementById('modelSelect') || {}).value,
    modelLabel: ((document.getElementById('currentModel') || {}).textContent || '').trim(),
    info
  };
})())`);
console.log('three        :', three);

// 切到 AI 页：等一轮轮询（2s）让三块面板落状态
await ev(`document.querySelector('#rpTabs .rp-tab[data-rp="ai"]').click()`);
await sleep(2800);
const ai = await ev(`JSON.stringify((() => {
  const ids = ['llmBadge','llmHead','llmHint','llmAdvice','llmSituation','llmRisks','llmSuggestions','llmDigestBox','llmDigestPre',
    'cmdBadge','cmdHead','cmdHint','cmdStatus','genBadge','genReq','genBtn','genStatus','genHint','genHistory','genList'];
  const missing = ids.filter(id => !document.getElementById(id));
  const t = id => { const e = document.getElementById(id); return e ? (e.textContent || '').trim() : null; };
  return {
    missing,
    pageAiDisplay: (document.getElementById('rpPageAi') || { style: {} }).style.display,
    llmBadge: t('llmBadge'), llmHead: t('llmHead'), llmHint: t('llmHint'),
    llmHintColor: (document.getElementById('llmHint') || { style: {} }).style.color,
    llmHintDisplay: (document.getElementById('llmHint') || { style: {} }).style.display,
    llmAdviceDisplay: (document.getElementById('llmAdvice') || { style: {} }).style.display,
    analyzeDisabled: (document.getElementById('llmAnalyzeBtn') || {}).disabled,
    cmdBadge: t('cmdBadge'), cmdHead: t('cmdHead'), cmdHint: t('cmdHint'),
    cmdBtns: Array.from(document.querySelectorAll('.cmd-mode-btn')).map(b => ({ mode: b.getAttribute('data-mode'), disabled: b.disabled, opacity: b.style.opacity })),
    genBadge: t('genBadge'), genStatus: t('genStatus'), genHint: t('genHint'), genList: t('genList'),
    genDisabled: (document.getElementById('genBtn') || {}).disabled
  };
})())`);
console.log('ai           :', ai);

// 切到统计页：应显示 /state 实时网格
await ev(`document.querySelector('#rpTabs .rp-tab[data-rp="info"]').click()`);
await sleep(1400);
const info = await ev(`JSON.stringify({
  pageInfoDisplay: (document.getElementById('rpPageInfo') || { style: {} }).style.display,
  info: (document.getElementById('infoContent') || {}).textContent,
  hasGrid: !!document.querySelector('#infoContent .stat-grid'),
  tabOn: (document.querySelector('#rpTabs .rp-tab.on') || {}).getAttribute ? document.querySelector('#rpTabs .rp-tab.on').getAttribute('data-rp') : null
})`);
console.log('info         :', info);

// 切回干预台占位 + 打开引擎弹窗（不切换，只看列表与探测）
await ev(`document.querySelector('#rpTabs .rp-tab[data-rp="dock"]').click()`);
await ev(`document.getElementById('engineBtn').click()`);
await sleep(1200);
const eng = await ev(`JSON.stringify({
  modalDisplay: (document.getElementById('engineModal') || { style: {} }).style.display,
  rows: document.querySelectorAll('#engList label').length,
  tests: Array.from(document.querySelectorAll('#engList button[data-act="test"]')).length,
  compNote: (document.getElementById('engComponents') || {}).textContent
})`);
console.log('engineModal  :', eng);
await ev(`document.getElementById('engCancelBtn').click()`);

const checks = [];
const push = (name, ok, detail) => { checks.push({ name, ok: !!ok, detail }); };
const sh = JSON.parse(shell);
push('vue-mounted', sh.appChildren > 0 && sh.hasContainer, 'container=' + sh.hasContainer);
push('canvas-nonzero', sh.canvas && sh.canvas.w > 0 && sh.canvas.h > 0 && sh.canvas.bw > 0, JSON.stringify(sh.canvas));
push('topbar-engine-btn', (sh.engineBtn || '').indexOf('⚙️ 引擎：') === 0, sh.engineBtn);
push('rp-tabs-4', JSON.stringify(sh.rpTabs) === JSON.stringify(['dock', 'info', 'plan', 'ai']), JSON.stringify(sh.rpTabs));
push('control-bar-9+5', sh.controlBtns === 9 && sh.speedBtns === 5, sh.controlBtns + '/' + sh.speedBtns);
push('engine-modal-hidden-initially', sh.engineModal && sh.modalDisplay === 'none', sh.modalDisplay);

const th = JSON.parse(three);
push('three-handle-exposed', th.hasHandle && th.hasInfo && th.hasFrameFn, JSON.stringify({ h: th.hasHandle, i: th.hasInfo, f: th.hasFrameFn }));
push('three-render-loop', th.frames > 0 && th.triangles >= 0, 'frames=' + th.frames + ' triangles=' + th.triangles);
push('three-scene-graph', th.sceneChildren >= 4 && th.hasCamera && th.hasControls, JSON.stringify({ c: th.sceneChildren, cam: th.hasCamera, ctl: th.hasControls }));
push('three-loading-tip-hidden', th.loadingTipDisplay === 'none', th.loadingTipDisplay);
push('three-default-bim-mode', th.modelSelect === 'building' && th.modelLabel === 'BIM大楼模型' && th.info && th.info.modelMode === 'building', JSON.stringify({ sel: th.modelSelect, label: th.modelLabel, mode: th.info && th.info.modelMode }));
push('three-canvas-sized', th.info && th.info.canvasW > 0 && th.info.canvasH > 0, JSON.stringify(th.info && { w: th.info.canvasW, h: th.info.canvasH }));
if (engine === 'noai') {
  // 无 /environment 与 /smokeVolume 的桩：楼体/烟雾网格应为空，但渲染循环仍正常（占位空场景）
  push('noai-no-smoke-mesh', th.info && th.info.smokeMesh === false, String(th.info && th.info.smokeMesh));
  push('noai-no-building', th.info && th.info.building === false, String(th.info && th.info.building));
} else {
  // 真引擎：/state 已带网格 → 应有墙体实例或楼体；/smokeVolume 已回数据 → 应有体积烟雾网格
  push('three-world-populated', th.info && (th.info.voxelCount > 0 || th.info.building || th.info.persons > 0), JSON.stringify(th.info && { vox: th.info.voxelCount, b: th.info.building, p: th.info.persons }));
  push('three-smoke-volume-mesh', th.info && th.info.smokeMesh === true, JSON.stringify(th.info && th.info.smokeDims));
  push('three-camera-framed', th.info && th.info.cameraFramed === true, String(th.info && th.info.cameraFramed));
}

const a = JSON.parse(ai);
push('ai-dom-complete', a.missing.length === 0, a.missing.join(','));
push('ai-tab-shows-flex', a.pageAiDisplay === 'flex', a.pageAiDisplay);
push('ai-cmd-3-buttons', a.cmdBtns.length === 3 && a.cmdBtns.map(b => b.mode).join('|') === 'off|heuristic|llm', JSON.stringify(a.cmdBtns.map(b => b.mode)));

if (engine === 'noai') {
  // 无 /llm 接口的一体化引擎：/llm/* 回退首页 HTML → 三面板统一降级为「不支持」
  push('noai-llm-badge-unsupported', a.llmBadge === '不支持', a.llmBadge);
  push('noai-analyze-disabled', a.analyzeDisabled === true, String(a.analyzeDisabled));
  push('noai-llm-hint', (a.llmHint || '').indexOf('当前引擎不提供 AI 能力') >= 0, a.llmHint.slice(0, 40));
  push('noai-cmd-unsupported', a.cmdBadge === '不支持' && (a.cmdHint || '').indexOf('当前引擎不提供 AI 能力') >= 0, a.cmdBadge);
  push('noai-cmd-btns-disabled', a.cmdBtns.every(b => b.disabled), JSON.stringify(a.cmdBtns));
  push('noai-gen-unsupported', a.genBadge === '不支持' && a.genStatus === '当前引擎不支持场景生成' && a.genDisabled === true, a.genBadge + ' / ' + a.genStatus);
  push('noai-gen-hint', (a.genHint || '').indexOf('当前引擎不提供 AI 能力') >= 0, a.genHint.slice(0, 40));
} else if (engine === 'legacy') {
  // 老引擎已补 /llm/* 只读分析（engine=legacy-mason），但无干预原语 / 无场景生成：
  // 白名单能力由服务端字段表达（heuristic/llm 按钮禁用、gen 返回 engineUnsupported），面板仍走正常 JSON 渲染。
  push('legacy-analyst-json', !!a.llmBadge && a.llmBadge !== '不支持' && a.llmBadge !== '--', a.llmBadge);
  const disModes = a.cmdBtns.filter(b => b.disabled).map(b => b.mode).join(',');
  push('legacy-cmd-capability-restricted', disModes === 'heuristic,llm', disModes);
  push('legacy-gen-unsupported', a.genStatus === '当前引擎不支持场景生成' && a.genDisabled === true, a.genStatus + ' / disabled=' + a.genDisabled);
  push('legacy-analyze-disabled-no-key', a.analyzeDisabled === true, String(a.analyzeDisabled));
} else {
  push('new-llm-badge-json', !!a.llmBadge && a.llmBadge !== '不支持' && a.llmBadge !== '--', a.llmBadge);
  push('new-llm-hint-not-unsupported', (a.llmHint || '').indexOf('当前引擎不提供 AI 能力') < 0, a.llmHint.slice(0, 60));
  push('new-cmd-badge-json', !!a.cmdBadge && a.cmdBadge !== '不支持' && a.cmdBadge !== '--', a.cmdBadge);
  push('new-gen-badge-json', !!a.genBadge && a.genBadge !== '不支持' && a.genBadge !== '--', a.genBadge + ' / ' + a.genStatus);
  push('new-gen-status-not-unsupported', a.genStatus !== '当前引擎不支持场景生成', a.genStatus);
}

const inf = JSON.parse(info);
push('info-tab-shows-flex', inf.pageInfoDisplay === 'flex', inf.pageInfoDisplay);
push('info-state-grid', inf.hasGrid === true, (inf.info || '').slice(0, 60));
push('info-tab-switch-on', inf.tabOn === 'info', inf.tabOn);

const e = JSON.parse(eng);
push('engine-modal-opens', e.modalDisplay !== 'none' && e.rows >= 2 && e.tests >= 2, JSON.stringify(e));

const external = requests.filter(u => !/^(https?:\/\/(127\.0\.0\.1|localhost)([:/]|$)|data:|blob:|about:)/.test(u));
push('no-external-requests', external.length === 0, JSON.stringify(external.slice(0, 5)));
push('no-js-exceptions', exceptions.length === 0, exceptions.join(' || '));
push('no-console-errors', consoleErrors.length === 0, consoleErrors.join(' || '));

console.log('requests     :', requests.length, 'external:', external.length);
for (const c of checks) console.log((c.ok ? 'PASS ' : 'FAIL ') + c.name + (c.ok ? '' : '  → ' + c.detail));
const failed = checks.filter(c => !c.ok);
console.log('summary      :', (checks.length - failed.length) + '/' + checks.length, 'passed');

if (outPng) {
  const shot = await call('Page.captureScreenshot', { format: 'png' });
  await fs.writeFile(outPng, Buffer.from(shot.result.data, 'base64'));
  console.log('png          :', outPng, (await fs.stat(outPng)).size, 'bytes');
}
ws.close();
if (failed.length) process.exitCode = 1;