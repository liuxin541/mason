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

// V3-3a：干预台四块（默认页签 dock）— 剂量曲线 / 参数预设 / 指挥广播 / 就地避险 + 统计页模块读数 + __doseDebug
const dock = await ev(`JSON.stringify((() => {
  const t = id => { const e = document.getElementById(id); return e ? (e.textContent || '').trim() : null; };
  const cv = document.getElementById('dose-canvas');
  const dd = (typeof window.__doseDebug === 'function') ? window.__doseDebug() : null;
  const inDock = id => { const e = document.getElementById(id); return !!(e && e.closest('#dockBody')); };
  return {
    dockOrder: Array.from(document.querySelectorAll('#dockBody > *')).map(e => e.id),
    inDockOk: ['doseRow', 'psRow', 'gdRow', 'hdRow'].every(inDock),
    dockPageDisplay: (document.getElementById('rpPageDock') || { style: {} }).style.display,
    hasModuleInfo: !!document.querySelector('#rpPageInfo #moduleInfo'),
    moduleInfoText: t('moduleInfo'),
    doseCanvas: cv ? { w: cv.width, h: cv.height, cw: cv.clientWidth } : null,
    doseStat: t('doseStat'),
    psOptions: document.querySelectorAll('#psSel option').length,
    psSel: (document.getElementById('psSel') || {}).value,
    psStatus: t('psStatus'),
    gdOptions: document.querySelectorAll('#gdExitSel option').length,
    gdExitSel: (document.getElementById('gdExitSel') || {}).value,
    gdStatus: t('gdStatus'),
    hdOptions: document.querySelectorAll('#hdScope option').length,
    hdSteps: (document.getElementById('hdSteps') || {}).value,
    hdStatus: t('hdStatus'),
    dose: dd ? { n: dd.n, first: dd.first, tail: dd.tail, fork: dd.fork } : null
  };
})())`);
console.log('dock         :', dock);

// 真引擎交互：参数预设一键应用（/reconfigure hot + /hold + 剂量变更点）与指挥广播/撤销
let ivx = null;
if (engine === 'new') {
  // 新引擎会在打开页面后几十秒内把预算跑完（终止后 guidance 不回显）→ 先 pause/reset 再手动推步，交互才可复现
  await ev(`(async () => {
    const p = c => fetch('/command', { method: 'POST', headers: { 'Content-Type': 'application/x-www-form-urlencoded' }, body: 'cmd=' + c });
    await p('pause'); await new Promise(r => setTimeout(r, 400));
    await p('reset'); await new Promise(r => setTimeout(r, 1200));
    await p('pause'); for (let i = 0; i < 3; i++) await p('step');
  })()`);
  await sleep(1400);
  await ev(`document.getElementById('psApplyBtn').click()`);
  await sleep(1500);
  await ev(`document.getElementById('gdSetBtn').click()`);
  await sleep(1000);
  await ev(`(async () => {
    const p = c => fetch('/command', { method: 'POST', headers: { 'Content-Type': 'application/x-www-form-urlencoded' }, body: 'cmd=' + c });
    await p('step'); await p('step');
  })()`);
  await sleep(1600);
  ivx = await ev(`JSON.stringify((() => {
    const t = id => { const e = document.getElementById(id); return e ? (e.textContent || '').trim() : null; };
    const col = id => { const e = document.getElementById(id); return e ? e.style.color : null; };
    const dd = window.__doseDebug ? window.__doseDebug() : null;
    return {
      psStatus: t('psStatus'), psColor: col('psStatus'),
      gdStatus: t('gdStatus'), gdColor: col('gdStatus'),
      fork: dd ? dd.fork : null, n: dd ? dd.n : -1
    };
  })())`);
  console.log('ivx          :', ivx);
  await ev(`document.getElementById('gdClearBtn').click()`);
  await sleep(1400);
  console.log('ivxClear     :', await ev(`JSON.stringify({ gdStatus: (document.getElementById('gdStatus') || {}).textContent, fork: (window.__doseDebug() || {}).fork })`));
}

// V3-4 隐藏页停轮询：默认在 dock 页签，清零计数后等 2.4s —— LLM 三面板应完全没发请求（runs=0 且 skipped>0），/state 照常
// 先在页面里清零计数，再等三面板各「到点被跳过」一次（headless 软件渲染帧长，定时器会被推迟，最多等 15s）
await ev(`window.__perfResetPolls && window.__perfResetPolls()`);
await sleep(1200);
const gateDock = await ev(`(async () => {
  for (let i = 0; i < 60; i++) {
    const p = (window.__perfDebug ? window.__perfDebug() : {}).polls || {};
    const skipOk = p.skipped && (p.skipped.analyst || 0) > 0 && (p.skipped.commander || 0) > 0 && (p.skipped.generator || 0) > 0;
    const stateOk = p.runs && (p.runs.state || 0) > 0;
    if (skipOk && stateOk) break;
    await new Promise(r => setTimeout(r, 250));
  }
  return JSON.stringify(window.__perfDebug ? window.__perfDebug().polls : null);
})()`);
console.log('gateDock     :', gateDock);

// 切到 AI 页：等一轮轮询（2s）让三块面板落状态
await ev(`document.querySelector('#rpTabs .rp-tab[data-rp="ai"]').click()`);
await sleep(2800);
const gateAi = await ev(`JSON.stringify(window.__perfDebug ? window.__perfDebug().polls : null)`);
console.log('gateAi       :', gateAi);
const ai = await ev(`JSON.stringify((() => {
  const ids = ['llmBadge','llmHead','llmHint','llmAdvice','llmSituation','llmRisks','llmSuggestions','llmDigestBox','llmDigestPre',
    'cmdBadge','cmdHead','cmdHint','cmdStatus','reviewBadge','reviewHead','reviewStatus','reviewHint','reviewResult','reviewDigestBox','reviewDigestPre',
    'debriefBadge','debriefHead','debriefStatus','debriefHint','debriefResult','debriefDigestBox','debriefDigestPre',
    'genBadge','genReq','genBtn','genStatus','genHint','genHistory','genList'];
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
    reviewBadge: t('reviewBadge'), reviewHead: t('reviewHead'), reviewStatus: t('reviewStatus'), reviewHint: t('reviewHint'), reviewResult: t('reviewResult'),
    reviewDisabled: (document.getElementById('reviewBtn') || {}).disabled,
    debriefBadge: t('debriefBadge'), debriefHead: t('debriefHead'), debriefStatus: t('debriefStatus'), debriefHint: t('debriefHint'), debriefResult: t('debriefResult'),
    debriefDisabled: (document.getElementById('debriefBtn') || {}).disabled,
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
  compText: ((document.getElementById('engComponents') || {}).textContent || '').trim().slice(0, 120),
  compSels: ['engCompAgents','engCompFire','engCompSmoke','engCompEnv','engCompEnvRenderer'].filter(id => document.getElementById(id)),
  agentOpts: document.querySelectorAll('[data-agentopt]').length,
  agentOptTypes: Array.from(new Set(Array.from(document.querySelectorAll('[data-agentopt]')).map(e => e.getAttribute('data-agentopt-type')))),
  applyDisabled: (document.getElementById('engCompApply') || {}).disabled,
  hotDisabled: (document.getElementById('engCompHot') || {}).disabled,
  compMsg: ((document.getElementById('engCompMsg') || {}).textContent || '').trim(),
  envRenderers: Array.from(document.querySelectorAll('#engCompEnvRenderer option')).map(o => o.value)
})`);
console.log('engineModal  :', eng);
// 新引擎：改一个「热」数字参数 → ⚡ 立即生效（不清零）→ 应回「已热更新 1 项」并在面板出现「运行期覆盖」
let hotRes = null;
if (engine === 'new') {
  hotRes = await ev(`(async () => {
    const nums = Array.from(document.querySelectorAll('#engAgentOpts input[type="number"][data-agentopt]'));
    const hot = nums.filter(el => {
      const row = el.parentElement && el.parentElement.parentElement && el.parentElement.parentElement.parentElement;
      return row && row.textContent.indexOf('热') >= 0;
    });
    if (!hot.length) return JSON.stringify({ ok: false, why: 'no hot number', nums: nums.length });
    const el = hot[0];
    const key = el.getAttribute('data-agentopt');
    const old = el.value;
    const mx = el.max !== '' ? Number(el.max) : 100;
    const mn = el.min !== '' ? Number(el.min) : 0;
    const step = el.step === 'any' ? Math.max(0.05, (mx - mn) / 20) : 1;
    let nv = Number(old) + step;
    if (nv > mx) nv = Math.max(mn, Number(old) - step);
    nv = Number(nv.toFixed(3));
    el.value = String(nv);
    el.dispatchEvent(new Event('input', { bubbles: true }));
    await new Promise(r => setTimeout(r, 250));
    document.getElementById('engCompHot').click();
    await new Promise(r => setTimeout(r, 1800));
    return JSON.stringify({ ok: true, key, old, nv, msg: ((document.getElementById('engCompMsg')||{}).textContent||'').trim(), hasOverride: (document.getElementById('engComponents')||{}).textContent.indexOf('运行期覆盖') >= 0 });
  })()`);
  console.log('hotUpdate    :', hotRes);
}
await ev(`document.getElementById('engCancelBtn').click()`);

// V3-3b：平面图页（楼层信息条 / 小地图 / 工具栏 / 缩略条 / 放大弹窗 / 点击定位）
await ev(`document.querySelector('#rpTabs .rp-tab[data-rp="plan"]').click()`);
await sleep(1600);
const plan = await ev(`JSON.stringify((() => {
  const t = id => { const e = document.getElementById(id); return e ? (e.textContent || '').trim() : null; };
  const cv = document.getElementById('minimap');
  const pd = (typeof window.__planDebug === 'function') ? window.__planDebug() : null;
  const paintStats = c => {
    if (!c || !c.width || !c.height) return { w: 0, h: 0, painted: -1 };
    let painted = -1;
    try {
      const d = c.getContext('2d').getImageData(0, 0, c.width, c.height).data;
      let n = 0, tot = 0;
      for (let i = 0; i < d.length; i += 4 * 97) { tot++; if (d[i] > 20 || d[i+1] > 20 || d[i+2] > 20) n++; }
      painted = tot ? Math.round(100 * n / tot) : 0;
    } catch (e) { painted = -2; }
    return { w: c.width, h: c.height, cw: c.clientWidth, painted };
  };
  const strip = document.getElementById('floor-thumb-strip');
  return {
    pageDisplay: (document.getElementById('rpPagePlan') || { style: {} }).style.display,
    minimap: paintStats(cv),
    toolButtons: ['btn-legend','btn-grid','btn-overlay','btn-scale','btn-fit','btn-focus','btn-zoom','btn-monitor'].filter(id => document.getElementById(id)).length,
    floorControls: ['floor-down','floor-up','floor-label'].filter(id => document.getElementById(id)).length,
    fiFloor: t('fi-floor'), fiArea: t('fi-area'), fiPersons: t('fi-persons'), fiExits: t('fi-exits'), fiStatus: t('fi-status'),
    fiStatusClass: (document.getElementById('fi-status') || {}).className,
    floorLabel: t('floor-label'),
    thumbCanvases: strip ? strip.querySelectorAll('canvas').length : -1,
    thumbDisplay: strip ? strip.style.display : null,
    legendDisplay: (document.getElementById('minimap-legend') || { style: {} }).style.display,
    zoomModalDisplay: (document.getElementById('zoom-modal') || { style: {} }).style.display,
    pd: pd ? { floors: pd.floors, floorRange: pd.floorRange, currentFloorZ: pd.currentFloorZ, scale: pd.scale, hasData: pd.hasData, thumbCount: pd.thumbCount, floorLabel: pd.floorLabel } : null
  };
})())`);
console.log('plan         :', plan);

// 平面图交互：图例开关 → 点击小地图定位（相机移动）→ 放大弹窗（打开/悬停/切层/ESC）→ 悬停体素提示
const planX = await ev(`(async () => {
  const sleep = ms => new Promise(r => setTimeout(r, ms));
  const cv = document.getElementById('minimap');
  const camBefore = (() => { try { const h = window.__mason3d(); return { x: h.camera.position.x, z: h.camera.position.z }; } catch (e) { return null; } })();
  document.getElementById('btn-legend').click();
  await sleep(120);
  const legendAfter = (document.getElementById('minimap-legend') || { style: {} }).style.display;
  document.getElementById('btn-legend').click();
  const rect = cv.getBoundingClientRect();
  const cx = rect.left + rect.width * 0.45, cy = rect.top + rect.height * 0.45;
  cv.dispatchEvent(new MouseEvent('mousemove', { clientX: cx, clientY: cy, bubbles: true }));
  await sleep(120);
  const tip = document.getElementById('minimap-tooltip');
  const tipShow = tip ? tip.style.display : null;
  const tipHtml = tip ? tip.innerHTML : '';
  cv.dispatchEvent(new MouseEvent('mouseleave', { bubbles: false }));
  cv.dispatchEvent(new MouseEvent('click', { clientX: cx, clientY: cy, bubbles: true }));
  await sleep(450);
  const camAfter = (() => { try { const h = window.__mason3d(); return { x: h.camera.position.x, z: h.camera.position.z }; } catch (e) { return null; } })();
  document.getElementById('btn-zoom').click();
  await sleep(750);
  const zc = document.getElementById('zoom-canvas');
  let zp = -1;
  if (zc && zc.width && zc.height) {
    try {
      const d = zc.getContext('2d').getImageData(0, 0, zc.width, zc.height).data;
      let n = 0, tot = 0;
      for (let i = 0; i < d.length; i += 4 * 97) { tot++; if (d[i] > 20 || d[i+1] > 20 || d[i+2] > 20) n++; }
      zp = tot ? Math.round(100 * n / tot) : 0;
    } catch (e) { zp = -2; }
  }
  const zoomOpen = {
    display: (document.getElementById('zoom-modal') || { style: {} }).style.display,
    canvas: zc ? { w: zc.width, h: zc.height } : null, painted: zp,
    floorLabel: ((document.getElementById('zoom-floor-label') || {}).textContent || '').trim()
  };
  // 放大弹窗悬停 tooltip
  const zr = zc.getBoundingClientRect();
  zc.dispatchEvent(new MouseEvent('mousemove', { clientX: zr.left + zr.width * 0.5, clientY: zr.top + zr.height * 0.5, bubbles: true }));
  await sleep(150);
  const ztip = document.getElementById('zoom-tooltip');
  const zoomTip = { show: ztip ? ztip.style.display : null, html: ztip ? ztip.innerHTML : '' };
  // 楼层切换（多层时标签变化；单层时保持 F1）
  const fl0 = zoomOpen.floorLabel;
  document.getElementById('zoom-floor-up').click();
  await sleep(120);
  const fl1 = ((document.getElementById('zoom-floor-label') || {}).textContent || '').trim();
  document.getElementById('zoom-fit').click();
  await sleep(120);
  // ESC 关闭
  document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }));
  await sleep(180);
  const afterEsc = (document.getElementById('zoom-modal') || { style: {} }).style.display;
  // 监控按钮在旧页默认停用：点击只提示（不应抛错/打开弹窗）
  document.getElementById('btn-monitor').click();
  await sleep(80);
  return JSON.stringify({ legendAfter, tipShow, tipHtml, camBefore, camAfter, zoomOpen, zoomTip, fl0, fl1, afterEsc });
})()`);
console.log('planX        :', planX);

// V3-3b(下)：地图管理弹窗（#mapBtn 打开 → DOM 契约 → 编辑器开关 → 关闭）
const mapM = await ev(`(async () => {
  const sleep = ms => new Promise(r => setTimeout(r, ms));
  const modal = document.getElementById('mapModal');
  const before = modal ? modal.style.display : null;
  document.getElementById('mapBtn').click();
  await sleep(900);
  const q = id => document.getElementById(id);
  const canv = q('editorCanvas');
  let painted = -1;
  if (canv && canv.width && canv.height) {
    try {
      const d = canv.getContext('2d').getImageData(0, 0, canv.width, canv.height).data;
      let n = 0, tot = 0;
      for (let i = 0; i < d.length; i += 4 * 97) { tot++; if (d[i] > 20 || d[i+1] > 20 || d[i+2] > 20) n++; }
      painted = tot ? Math.round(100 * n / tot) : 0;
    } catch (e) { painted = -2; }
  }
  // 边界按钮开关（文本切换）
  const bb = q('drawBoundaryBtn');
  const bTxt0 = bb ? (bb.textContent || '').trim() : null;
  if (bb) bb.click();
  await sleep(120);
  const bTxt1 = bb ? (bb.textContent || '').trim() : null;
  if (bb) bb.click();
  await sleep(80);
  const fb = q('drawFireBtn');
  const f0 = fb ? (fb.textContent || '').trim() : null;
  if (fb) fb.click();
  await sleep(80);
  const f1 = fb ? (fb.textContent || '').trim() : null;
  if (fb) fb.click();
  const md = (typeof window.__mapModalDebug === 'function') ? window.__mapModalDebug() : null;
  const afterOpen = modal ? modal.style.display : null;
  const reqIds = ['mapList','agentModuleSel','exitFlowChk','coordDiscover','coordShare','coordTrust','cmpScenarioSel','cmpRunBtn','cmpSeeds','cmpMatrixBtn','cmpMatrixCancelBtn','cmpMatrixResumeBtn','cmpStatus','cmpMatrixStatus','editorCanvas','drawEmptyBtn','drawWallBtn','drawCombustBtn','drawDoorBtn','drawExitBtn','drawBoundaryBtn','drawFireBtn','clearMapBtn','newMapName','saveNewMapBtn','imageInput','thresholdSlider','generateMapBtn'];
  const missing = reqIds.filter(id => !q(id));
  const headerText = ((modal && modal.querySelector('.modal-header h2')) || {}).textContent || '';
  const closeBtn = modal ? modal.querySelector('.close') : null;
  if (closeBtn) closeBtn.click();
  await sleep(150);
  const afterClose = modal ? modal.style.display : null;
  const mdClosed = (typeof window.__mapModalDebug === 'function') ? window.__mapModalDebug() : null;
  return JSON.stringify({ before, afterOpen, afterClose, missing, headerText: headerText.trim(), bTxt0, bTxt1, f0, f1, painted, canv: canv ? { w: canv.width, h: canv.height } : null, md, mdClosedOpen: mdClosed ? mdClosed.open : null });
})()`);
console.log('mapModal     :', mapM);

// V3-6：Blender 外观模型（/models/three_story_building.glb）
//   新引擎 / 老引擎：切到 blender-glb 应加载成功（buildingSource=blender-glb 且有楼体），再切回原渲染器；
//   noai 桩：没有 /models 路由 → 安全回退（不崩溃、无 console error、buildingSource 不为 blender-glb）。
const blender = await ev(`(async () => {
  const h = window.__mason3d ? window.__mason3d() : null;
  if (!h || typeof h.setEnvRenderer !== 'function' || typeof window.__stageInfo !== 'function') {
    return JSON.stringify({ ok: false, why: 'no renderer handle' });
  }
  const prev = h.getEnvRenderer();
  h.setEnvRenderer('blender-glb');
  let info = null;
  for (let i = 0; i < 40; i++) {
    await new Promise(r => setTimeout(r, 200));
    info = window.__stageInfo();
    if (info && (info.buildingSource === 'blender-glb')) break;
    if (info && info.buildingSource === null && info.building === false && i > 8) break; // noai：回退后无楼体
  }
  h.setEnvRenderer(prev);
  let back = null;
  for (let i = 0; i < 50; i++) {
    await new Promise(r => setTimeout(r, 200));
    back = window.__stageInfo ? window.__stageInfo() : null;
    if (back && back.buildingSource === prev) break;
    if (back && back.building === false && i > 10) break; // noai：无 /models 路由
  }
  return JSON.stringify({ ok: true, prev, info, back: back ? { src: back.buildingSource, building: back.building } : null });
})()`);
console.log('blender      :', blender);

// V3-7：教学楼精细模型（/models/teaching_building.glb）+ 按 C 剖切（隐藏 Exterior_*/Windows_*，不隐藏整栋）
const teaching = await ev(`(async () => {
  const h = window.__mason3d ? window.__mason3d() : null;
  if (!h || typeof h.setEnvRenderer !== 'function' || typeof window.__stageInfo !== 'function') {
    return JSON.stringify({ ok: false, why: 'no renderer handle' });
  }
  const prev = h.getEnvRenderer();
  h.setEnvRenderer('teaching-glb');
  let info = null;
  for (let i = 0; i < 50; i++) {
    await new Promise(r => setTimeout(r, 200));
    info = window.__stageInfo();
    if (info && info.buildingSource === 'teaching-glb') break;
    if (info && info.buildingSource === null && info.building === false && i > 10) break; // noai
  }
  let cut = null;
  if (info && info.buildingSource === 'teaching-glb') {
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'c', bubbles: true }));
    await new Promise(r => setTimeout(r, 300));
    const g = window.__mason3d().buildingGroup;
    const shellHidden = [];
    const innerHidden = [];
    g.traverse(o => {
      if (!o.name) return;
      if (/^(Exterior_|Windows_)/.test(o.name)) shellHidden.push(!o.visible);
      else if (/^(Interior_|Stair_|Furniture_|Exit_|Slabs_)/.test(o.name)) innerHidden.push(!o.visible);
    });
    cut = { shell: shellHidden.length, shellHidden: shellHidden.filter(Boolean).length, inner: innerHidden.length, innerHidden: innerHidden.filter(Boolean).length, groupVisible: g.visible };
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'c', bubbles: true }));
    await new Promise(r => setTimeout(r, 300));
    const g2 = window.__mason3d().buildingGroup;
    let restored = 0, shellN = 0;
    g2.traverse(o => { if (o.name && /^(Exterior_|Windows_)/.test(o.name)) { shellN++; if (o.visible) restored++; } });
    cut.restored = restored; cut.shellN = shellN;
  }
  h.setEnvRenderer(prev);
  await new Promise(r => setTimeout(r, 600));
  return JSON.stringify({ ok: true, prev, info, cut });
})()`);
console.log('teaching     :', teaching);

// V3-7b：顶栏模型下拉直接可选 Blender 模型（教学楼精细 / 外观模型），不必进引擎弹窗
const topModel = await ev(`(async () => {
  const waitFor = async (fn, ms) => { const t0 = Date.now(); while (Date.now() - t0 < ms) { try { if (fn()) return true; } catch (e) {} await new Promise(r => setTimeout(r, 100)); } return false; };
  const txt = (id) => ((document.getElementById(id) || {}).textContent || '').trim();
  const planNow = () => Object.assign({
    fiFloor: txt('fi-floor'), floorLabel: txt('floor-label'),
    thumbs: document.querySelectorAll('#floor-thumb-strip canvas').length,
    modelTag: txt('fi-model-tag'),
    floorSel: (document.getElementById('floorSelect') || {}).value,
    foldedBtn: !!document.getElementById('btn-folded-plan')
  }, (window.__planDebug ? window.__planDebug() : {}));
  const openPlanTab = async () => { document.querySelector('#rpTabs .rp-tab[data-rp="plan"]').click(); await new Promise(r => setTimeout(r, 250)); };
  const waitStateExitLabel = async (needle, ms) => {
    const t0 = Date.now();
    while (Date.now() - t0 < ms) {
      await new Promise(r => setTimeout(r, 200));
      try {
        const st = await (await fetch('/state', { cache: 'no-store' })).json();
        if (st && Array.isArray(st.exits) && st.exits.some(e => (((e && e.label) || '').indexOf(needle) >= 0))) return true;
      } catch (e) {}
    }
    return false;
  };
  const s = document.getElementById('modelSelect');
  if (!s) return JSON.stringify({ ok: false, why: 'no select' });
  const opts = Array.from(s.options).map(o => o.value);
  const label = () => ((document.getElementById('currentModel') || {}).textContent || '').trim();
  s.value = 'teaching'; s.dispatchEvent(new Event('change', { bubbles: true }));
  let info = null;
  for (let i = 0; i < 40; i++) {
    await new Promise(r => setTimeout(r, 200));
    info = window.__stageInfo ? window.__stageInfo() : null;
    if (info && info.buildingSource === 'teaching-glb') break;
    if (info && info.building === false && i > 12) break; // noai 桩回退
  }
  const labelTeaching = label();
  const srcTeaching = info && info.buildingSource;
  let envT = null, stT = null;
  try {
    envT = await (await fetch('/environment', { cache: 'no-store' })).json();
    stT = await (await fetch('/state', { cache: 'no-store' })).json();
  } catch (e) { /* noai/legacy：无 /environment 或 /state 不同结构 */ }
  // V3-9：教学楼楼层下拉（F1 外门出口 / F2 楼梯口）+ 3D 楼层聚焦
  const exitLabels = (st) => (st && Array.isArray(st.exits) ? st.exits.map(e => (e && e.label) || '') : []);
  const floorSel = document.getElementById('floorSelect');
  const floorOpts = floorSel ? Array.from(floorSel.options).map(o => o.value) : [];
  let f2 = null, floorBack = null, planF2 = null, planF1 = null, planStepUp = null, planStepBack = null, folded = null, foldedExit = null;
  if (floorSel && envT && envT.source === 'blender-plan') {
    floorSel.value = '2'; floorSel.dispatchEvent(new Event('change', { bubbles: true }));
    let st2 = null, e2 = null;
    for (let i = 0; i < 50; i++) {
      await new Promise(r => setTimeout(r, 200));
      try {
        e2 = await (await fetch('/environment', { cache: 'no-store' })).json();
        st2 = await (await fetch('/state', { cache: 'no-store' })).json();
      } catch (err) {}
      if (st2 && exitLabels(st2).some(x => x.indexOf('楼梯') >= 0)) break;
    }
    const vis = { l2: 0, other: 0, shell: 0, groundExit: 0 };
    const sc = window.__scene;
    const scanVis = () => {
      if (!sc) return;
      sc.traverse((o) => {
        if (!o.isMesh) return;
        const n = o.name || '';
        const m = n.match(/_L(\\d+)(?:_|$)/);
        if (m) {
          if (Number(m[1]) === 2) { if (o.visible) vis.l2++; }
          else if (o.visible) vis.other++;
        }
        if (/^(Exterior_|Windows_)/.test(n) && o.visible) vis.shell++;
        if (/^Exit_(Door|Sign)_/.test(n) && o.visible) vis.groundExit++;
      });
    };
    // 3D 显隐随楼层切换异步刷新，等 L2 节点可见后再采样，避免刚切层帧竞态
    for (let k = 0; k < 15; k++) {
      scanVis();
      if (vis.l2 > 0) break;
      await new Promise(r => setTimeout(r, 200));
    }
    f2 = { envSource: e2 && e2.source, nx: e2 && e2.grid && e2.grid.nx, ny: e2 && e2.grid && e2.grid.ny,
      persons: st2 && st2.persons ? st2.persons.length : -1, labels: exitLabels(st2), vis };
    // V3-13：平面图跟随教学楼模型驱动（F1~F4 标签/缩略条/模型驱动标识）
    await openPlanTab();
    await waitFor(() => txt('fi-floor').indexOf('F2') >= 0 && txt('floor-label') === 'F2' &&
      document.querySelectorAll('#floor-thumb-strip canvas').length === 4, 5000);
    planF2 = planNow();
    floorSel.value = '1'; floorSel.dispatchEvent(new Event('change', { bubbles: true }));
    let st1 = null, e1 = null;
    for (let i = 0; i < 50; i++) {
      await new Promise(r => setTimeout(r, 200));
      try {
        e1 = await (await fetch('/environment', { cache: 'no-store' })).json();
        st1 = await (await fetch('/state', { cache: 'no-store' })).json();
      } catch (err) {}
      if (st1 && exitLabels(st1).some(x => x.indexOf('正面') >= 0)) break;
    }
    floorBack = { envSource: e1 && e1.source, labels: exitLabels(st1), persons: st1 && st1.persons ? st1.persons.length : -1 };
    await openPlanTab();
    await waitFor(() => txt('fi-floor').indexOf('F1') >= 0 && txt('floor-label') === 'F1', 5000);
    planF1 = planNow();
    // V3-13：平面图自己的楼层按钮（▲/▼ 与缩略条）驱动教学楼楼层切换并等待 /state 出口标签变化
    const upBtn = document.getElementById('floor-up');
    if (upBtn) {
      upBtn.click();
      await waitStateExitLabel('楼梯', 10000);
      planStepUp = planNow();
      const downBtn = document.getElementById('floor-down');
      if (downBtn) {
        downBtn.click();
        await waitStateExitLabel('正面', 10000);
        planStepBack = planNow();
      }
    }
  }
  // V3-10：全楼逐层汇总（按钮 → /buildingSummary → 面板 4 行 + 112 人）
  let summary = null;
  if (envT && envT.source === 'blender-plan') {
    const btn = document.getElementById('buildingSummaryBtn');
    if (btn) {
      btn.click();
      let panel = null;
      for (let i = 0; i < 100; i++) {
        await new Promise(r => setTimeout(r, 300));
        panel = document.getElementById('buildingSummaryPanel');
        if (panel && panel.innerText.indexOf('合计：') >= 0) break;
      }
      const rows = panel ? Array.from(panel.querySelectorAll('tbody tr')).map(tr => tr.innerText.replace(/\\s+/g, ' ').trim()) : [];
      const text = panel ? panel.innerText.replace(/\\s+/g, ' ').trim() : '';
      summary = { rows, text };
      const closeBtn = document.getElementById('buildingSummaryClose');
      if (closeBtn) closeBtn.click();
    }
  }
  // V3-13：折展全楼同场平面（🧬 全楼同场 → /buildingAllPlan → 回放时间轴 0→终帧）
  const countDrawn = () => {
    try {
      const c = document.getElementById('minimap');
      if (!c) return 0;
      const ctx = c.getContext('2d');
      const im = ctx.getImageData(0, 0, c.width, c.height).data;
      let n = 0;
      for (let i = 0; i < im.length; i += 16) {
        if (im[i] + im[i + 1] + im[i + 2] > 90) n++;
      }
      return n;
    } catch (e) { return -1; }
  };
  const foldedBtn = document.getElementById('btn-folded-plan');
  if (foldedBtn) {
    foldedBtn.click();
    await waitFor(() => { const pd = window.__planDebug ? window.__planDebug() : null; return !!(pd && pd.foldedMode && pd.foldedFrameCount > 0); }, 30000);
    await new Promise(r => setTimeout(r, 250));
    const start = planNow();
    const startDrawn = countDrawn();
    const slider = document.getElementById('folded-plan-slider');
    if (slider) {
      slider.value = slider.max;
      slider.dispatchEvent(new Event('input', { bubbles: true }));
      await new Promise(r => setTimeout(r, 400));
    }
    const end = planNow();
    const endDrawn = countDrawn();
    folded = { start, end, startDrawn, endDrawn, label: txt('folded-plan-label'), legend: txt('folded-plan-legend'), title: txt('minimap-title') };
    const exBtn = document.getElementById('folded-plan-exit');
    if (exBtn) { exBtn.click(); await new Promise(r => setTimeout(r, 400)); }
    foldedExit = planNow();
  }
  s.value = 'building'; s.dispatchEvent(new Event('change', { bubbles: true }));
  for (let i = 0; i < 40; i++) {
    await new Promise(r => setTimeout(r, 200));
    info = window.__stageInfo ? window.__stageInfo() : info;
    if (info && info.buildingSource === 'bim-glb') break;
  }
  let envBack = null;
  try { envBack = await (await fetch('/environment', { cache: 'no-store' })).json(); } catch (e) {}
  return JSON.stringify({ ok: true, opts, floorOpts, f2, floorBack, planF2, planF1, planStepUp, planStepBack, folded, foldedExit, summary, labelTeaching, srcTeaching, labelBack: label(), info: window.__stageInfo ? window.__stageInfo() : null,
    envT: envT ? { source: envT.source, nx: envT.grid && envT.grid.nx, ny: envT.grid && envT.grid.ny, obs: envT.grid && envT.grid.obstacleCount, modelUrl: envT.render && envT.render.modelUrl } : null,
    exitLabelsT: exitLabels(stT),
    personsT: stT && stT.persons ? stT.persons.length : -1,
    envBackSource: envBack ? envBack.source : null });
})()`);
console.log('topModel     :', topModel);

const checks = [];
const push = (name, ok, detail) => { checks.push({ name, ok: !!ok, detail }); };
const sh = JSON.parse(shell);
push('vue-mounted', sh.appChildren > 0 && sh.hasContainer, 'container=' + sh.hasContainer);
push('canvas-nonzero', sh.canvas && sh.canvas.w > 0 && sh.canvas.h > 0 && sh.canvas.bw > 0, JSON.stringify(sh.canvas));
push('topbar-engine-btn', (sh.engineBtn || '').indexOf('⚙️ 引擎：') === 0, sh.engineBtn);
push('rp-tabs-4', JSON.stringify(sh.rpTabs) === JSON.stringify(['dock', 'info', 'plan', 'ai']), JSON.stringify(sh.rpTabs));
push('control-bar-9+5', sh.controlBtns === 9 && sh.speedBtns === 5, sh.controlBtns + '/' + sh.speedBtns);
push('engine-modal-hidden-initially', sh.engineModal && sh.modalDisplay === 'none', sh.modalDisplay);

// V3-6：Blender 外观模型接入 + 程序化回退
{
  const en = JSON.parse(eng);
  const bl = JSON.parse(blender);
  if (engine === 'noai') {
    push('blender-glb-fallback-noai', bl.ok && bl.info && bl.info.buildingSource !== 'blender-glb' && bl.info.building === false,
      JSON.stringify(bl.info && { src: bl.info.buildingSource, b: bl.info.building }));
    const tg = JSON.parse(teaching);
    push('teaching-glb-fallback-noai', tg.ok && tg.info && tg.info.buildingSource !== 'teaching-glb' && tg.info.building === false,
      JSON.stringify(tg.info && { src: tg.info.buildingSource, b: tg.info.building }));
  } else {
    push('blender-glb-option', Array.isArray(en.envRenderers) && en.envRenderers.indexOf('blender-glb') >= 0, JSON.stringify(en.envRenderers));
    push('blender-glb-loaded', bl.ok && bl.info && bl.info.buildingSource === 'blender-glb' && bl.info.building === true,
      JSON.stringify(bl.info && { src: bl.info.buildingSource, b: bl.info.building }));
    push('blender-glb-restore', bl.back && bl.back.src === bl.prev && bl.back.src !== 'blender-glb',
      JSON.stringify({ prev: bl.prev, back: bl.back }));
    const tg = JSON.parse(teaching);
    push('teaching-glb-option', Array.isArray(en.envRenderers) && en.envRenderers.indexOf('teaching-glb') >= 0, JSON.stringify(en.envRenderers));
    push('teaching-glb-loaded', tg.ok && tg.info && tg.info.buildingSource === 'teaching-glb' && tg.info.building === true,
      JSON.stringify(tg.info && { src: tg.info.buildingSource, b: tg.info.building }));
    push('teaching-glb-cutaway', tg.cut && tg.cut.shell > 0 && tg.cut.shellHidden === tg.cut.shell && tg.cut.inner > 0 && tg.cut.innerHidden === 0 &&
      tg.cut.groupVisible === true && tg.cut.restored === tg.cut.shellN, JSON.stringify(tg.cut));
    const tm = JSON.parse(topModel);
    push('top-model-blender-options', tm.ok && tm.opts.indexOf('blender') >= 0 && tm.opts.indexOf('teaching') >= 0, JSON.stringify(tm.opts));
    push('top-model-teaching-loads', tm.ok && tm.srcTeaching === 'teaching-glb' && tm.labelTeaching.indexOf('教学楼') >= 0,
      JSON.stringify({ src: tm.srcTeaching, label: tm.labelTeaching }));
    push('top-model-floor-select', tm.ok && Array.isArray(tm.floorOpts) && tm.floorOpts.join(',') === '1,2,3,4',
      JSON.stringify(tm.floorOpts));
    if (engine === 'new') {
      push('top-model-teaching-drives-scenario', tm.ok && tm.envT && tm.envT.source === 'blender-plan' &&
        tm.envT.nx === 51 && tm.envT.ny === 31 && tm.envT.obs > 200 && tm.envT.modelUrl === '/models/teaching_building.glb' &&
        Array.isArray(tm.exitLabelsT) && tm.exitLabelsT.some(x => x.indexOf('正面') >= 0),
        JSON.stringify({ env: tm.envT, exits: tm.exitLabelsT }));
      // 注：/state 的 persons 为当前活动人员；轮询到 F2 时可能已有少数人到达楼梯口撤离（实测 25/28），
// 因此这里校验「0<活动人数≤28」+ 场景标识，总人数 28 由 BlenderPlanTest 精确断言。
      push('top-model-floor2-drives-scenario', tm.ok && tm.f2 && tm.f2.envSource === 'blender-plan' &&
        tm.f2.nx === 51 && tm.f2.ny === 31 && tm.f2.persons > 0 && tm.f2.persons <= 28 &&
        tm.f2.labels.some(x => x.indexOf('楼梯') >= 0),
        JSON.stringify(tm.f2));
      push('top-model-floor2-focus', tm.ok && tm.f2 && tm.f2.vis && tm.f2.vis.l2 > 0 &&
        tm.f2.vis.other === 0 && tm.f2.vis.shell === 0 && tm.f2.vis.groundExit === 0,
        JSON.stringify(tm.f2 && tm.f2.vis));
      push('top-model-floor1-restore', tm.ok && tm.floorBack && tm.floorBack.envSource === 'blender-plan' &&
        tm.floorBack.persons > 0 && tm.floorBack.persons <= 28 && tm.floorBack.labels.some(x => x.indexOf('正面') >= 0),
        JSON.stringify(tm.floorBack));
      push('top-model-building-summary', tm.ok && tm.summary && Array.isArray(tm.summary.rows) && tm.summary.rows.length === 4 &&
        tm.summary.rows.join('|').indexOf('L1') >= 0 && tm.summary.rows.join('|').indexOf('L4') >= 0 &&
        tm.summary.text.indexOf('112') >= 0 && tm.summary.text.indexOf('跨层联动估算') >= 0 &&
        tm.summary.text.indexOf('估算全楼撤离完成') >= 0 &&
        tm.summary.text.indexOf('全楼同场微观耦合') >= 0 && tm.summary.text.indexOf('同场撤离完成') >= 0 &&
        tm.summary.text.indexOf('撤离 112/112') >= 0 && tm.summary.text.indexOf('F4 出生 28/28') >= 0,
        JSON.stringify(tm.summary ? { rows: tm.summary.rows, text: tm.summary.text.slice(0, 320) } : null));
      // V3-13：平面图跟上模型驱动（F1~F4 标签/缩略条/平面图楼层按钮）与折展全楼同场回放
      push('top-model-plan-follows-f2', tm.ok && tm.planF2 && tm.planF2.modelDriven === true &&
        tm.planF2.fiFloor.indexOf('F2') >= 0 && tm.planF2.floorLabel === 'F2' &&
        tm.planF2.thumbs === 4 && tm.planF2.thumbCount === 4 && tm.planF2.modelTag.indexOf('模型驱动') >= 0 &&
        tm.planF2.fiExits === '2',
        JSON.stringify(tm.planF2));
      push('top-model-plan-follows-f1', tm.ok && tm.planF1 && tm.planF1.fiFloor.indexOf('F1') >= 0 &&
        tm.planF1.floorLabel === 'F1' && tm.planF1.thumbs === 4 && tm.planF1.fiExits === '4',
        JSON.stringify(tm.planF1));
      push('top-model-plan-floor-controls', tm.ok &&
        tm.planStepUp && tm.planStepUp.floorSel === '2' && tm.planStepUp.fiFloor.indexOf('F2') >= 0 &&
        tm.planStepUp.floorLabel === 'F2' &&
        tm.planStepBack && tm.planStepBack.floorSel === '1' && tm.planStepBack.fiFloor.indexOf('F1') >= 0 &&
        tm.planStepBack.floorLabel === 'F1',
        JSON.stringify({ up: tm.planStepUp, back: tm.planStepBack }));
      push('top-model-folded-plan', tm.ok && tm.folded && tm.folded.start && tm.folded.end &&
        tm.folded.start.foldedMode === true && tm.folded.start.foldedAvailable === true &&
        tm.folded.start.foldedFrameCount > 100 && tm.folded.start.foldedGridLabel.indexOf('59×124') >= 0 &&
        tm.folded.end.foldedMode === true && tm.folded.end.foldedEvac === 112 && tm.folded.end.foldedActive === 0 &&
        tm.folded.startDrawn > 500 && tm.folded.endDrawn > 200 &&
        (tm.folded.label || '').indexOf('撤离 112/112') >= 0 &&
        (tm.folded.legend || '').indexOf('楼梯井') >= 0 && (tm.folded.legend || '').indexOf('F4') >= 0,
        JSON.stringify(tm.folded));
      push('top-model-folded-plan-exit', tm.ok && tm.foldedExit && tm.foldedExit.foldedMode === false &&
        tm.foldedExit.fiFloor.indexOf('F1') >= 0 && tm.foldedExit.floorLabel === 'F1',
        JSON.stringify(tm.foldedExit));
    } else {
      // 旧引擎没有 /scenarios 与 /loadScenario：顶栏选教学楼只换渲染器，网格保持原样（明确降级）
      push('top-model-legacy-render-only', tm.ok && tm.envT && tm.envT.source !== 'blender-plan', JSON.stringify(tm.envT));
    }
    push('top-model-back-bim', tm.ok && tm.info && tm.info.buildingSource === 'bim-glb' && tm.labelBack === 'BIM大楼模型' &&
      tm.envBackSource !== 'blender-plan',
      JSON.stringify({ src: tm.info && tm.info.buildingSource, label: tm.labelBack, envBack: tm.envBackSource }));
  }
}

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

// V3-17：逃生人员第一视角小窗（按钮打开/跟随/切换/关闭；三引擎同构）
const ac = JSON.parse(await ev(`(async () => {
  const btn = document.getElementById('agentCamBtn');
  const had = !!document.getElementById('agentCamWindow');
  if (!btn) return JSON.stringify({ had, noBtn: true });
  btn.click();
  await new Promise(r => setTimeout(r, 1000));
  const win = document.getElementById('agentCamWindow');
  const c = document.getElementById('agentCamCanvas');
  const txt = id => ((document.getElementById(id) || {}).textContent || '').trim();
  const who0 = txt('agentCamWho');
  const hint0 = txt('agentCamHint');
  const empty = !!document.getElementById('agentCamEmpty');
  const info0 = window.__stageInfo ? window.__stageInfo() : null;
  const canvas = c ? { w: c.clientWidth, h: c.clientHeight, bw: c.width, bh: c.height } : null;
  const frames0 = info0 ? info0.agentCamFrames : 0;
  let who1 = who0;
  let changed = false;
  const next = document.getElementById('agentCamNext');
  if (next && !next.disabled) {
    next.click();
    await new Promise(r => setTimeout(r, 450));
    who1 = txt('agentCamWho');
    changed = who1.length > 0 && who1 !== who0;
  }
  const close = document.getElementById('agentCamClose');
  if (close) close.click();
  await new Promise(r => setTimeout(r, 300));
  const closed = !document.getElementById('agentCamWindow');
  const info1 = window.__stageInfo ? window.__stageInfo() : null;
  return JSON.stringify({ btnText: (btn.textContent || '').trim(), had, opened: !!win, canvas, who0, who1, changed, hint0, empty, frames0,
    openInfo: !!(info0 && info0.agentCamOpen), closed, openAfterClose: !!(info1 && info1.agentCamOpen) });
})()`));
console.log('agent-cam    :', JSON.stringify(ac));
push('agent-cam-dom', !!ac.btnText && ac.had === false && ac.noBtn !== true, JSON.stringify({ btn: ac.btnText, had: ac.had }));
push('agent-cam-opens', ac.opened === true && !!ac.canvas && ac.canvas.w > 0 && ac.canvas.h > 0, JSON.stringify(ac.canvas));
if (engine === 'noai') {
  push('agent-cam-no-person', ac.empty === true && ac.frames0 === 0, JSON.stringify({ empty: ac.empty, frames: ac.frames0 }));
} else {
  push('agent-cam-follows', ac.who0.length > 0 && ac.openInfo === true && ac.frames0 > 0, JSON.stringify({ who: ac.who0, open: ac.openInfo, frames: ac.frames0, hint: ac.hint0 }));
  push('agent-cam-cycle', ac.changed === true, JSON.stringify({ from: ac.who0, to: ac.who1 }));
}
push('agent-cam-closes', ac.closed === true && ac.openAfterClose === false, JSON.stringify({ closed: ac.closed, openAfter: ac.openAfterClose }));

// V3-4 性能埋点 + 隐藏页停轮询（三引擎同构）
const perf = JSON.parse(await ev(`JSON.stringify(window.__perfDebug ? window.__perfDebug() : null)`));
console.log('perf         :', JSON.stringify(perf && { marks: perf.marks, ttiMs: perf.ttiMs, frame: perf.frame, render: perf.render }));
{
  const mk = (perf && perf.marks) || {};
  const need = ['script-start', 'vue-mounted', 'stage-ready', 'state-first', 'three-first-frame', 'tti'];
  const missingMarks = need.filter(k => typeof mk[k] !== 'number');
  push('perf-marks', missingMarks.length === 0, 'missing=' + JSON.stringify(missingMarks));
  push('perf-tti', !!perf && perf.ttiMs >= 0, perf ? ('ttiMs=' + perf.ttiMs + ' firstFrameMs=' + perf.firstFrameMs) : 'null');
  const fr = (perf && perf.frame) || {};
  push('perf-frame-stats', fr.fps > 0 && fr.avgMs > 0 && fr.windows > 0, JSON.stringify(fr));
  const rd = (perf && perf.render) || {};
  push('perf-render-stats', rd.calls > 0 && rd.frame > 0, JSON.stringify({ calls: rd.calls, tris: rd.triangles, frame: rd.frame }));
  const gd = gateDock ? JSON.parse(gateDock) : null;
  const ga = gateAi ? JSON.parse(gateAi) : null;
  const zero = (o, k) => !o || !o[k];
  push('poll-gate-dock', !!gd && zero(gd.runs, 'analyst') && zero(gd.runs, 'commander') && zero(gd.runs, 'generator') &&
    gd.skipped.analyst > 0 && gd.skipped.commander > 0 && gd.skipped.generator > 0 && gd.runs.state > 0, JSON.stringify(gd));
  push('poll-gate-ai', !!ga && ga.runs.analyst > 0 && ga.runs.commander > 0 && ga.runs.generator > 0, JSON.stringify(ga && { runs: ga.runs }));
}

// V3-3a：干预台 DOM 契约（三引擎同构）
const dk = JSON.parse(dock);
push('dock-four-rows-order', dk.inDockOk && JSON.stringify(dk.dockOrder) === JSON.stringify(['doseRow', 'psRow', 'gdRow', 'hdRow']), JSON.stringify(dk.dockOrder));
push('dock-page-flex', dk.dockPageDisplay === 'flex', dk.dockPageDisplay);
push('dock-dose-canvas', dk.doseCanvas && dk.doseCanvas.w > 0 && dk.doseCanvas.h > 0 && dk.doseCanvas.cw >= 200, JSON.stringify(dk.doseCanvas));
push('dock-dose-sampled', dk.dose && dk.dose.n >= 1 && dk.dose.first && typeof dk.dose.first.dose === 'number', JSON.stringify(dk.dose && { n: dk.dose.n, first: dk.dose.first }));
push('dock-dose-stat', !!dk.doseStat && dk.doseStat.indexOf('剂量 ') === 0 && dk.doseStat.indexOf(' 人') > 0, (dk.doseStat || '').slice(0, 60));
push('dock-presets-9', dk.psOptions === 9 && dk.psSel === 'base', dk.psOptions + '/' + dk.psSel);
push('dock-hold-form', dk.hdOptions === 7 && dk.hdSteps === '5' && dk.hdStatus === '未下发', dk.hdOptions + '/' + dk.hdSteps + '/' + dk.hdStatus);
push('moduleInfo-in-info-page', dk.hasModuleInfo, String(dk.hasModuleInfo));
if (engine === 'new') {
  push('dock-exit-select-populated', dk.gdOptions >= 1 && !!dk.gdExitSel, dk.gdOptions + '/' + dk.gdExitSel);
  push('dock-guidance-idle', (dk.gdStatus || '').indexOf('无指引') === 0, dk.gdStatus);
} else {
  // legacy 的 /state 不带 exits（无指挥广播原语）；noai 桩同样不带：下拉为空、状态保持「无指引」
  push('dock-exits-empty-' + engine, dk.gdOptions === 0 && (dk.gdStatus || '').indexOf('无指引') === 0, dk.gdOptions + '/' + dk.gdStatus);
}
if (engine === 'new') {
  push('moduleInfo-text-clean', (dk.moduleInfoText || '').indexOf('协同模块（default）') === 0 && dk.moduleInfoText.indexOf('undefined') < 0, (dk.moduleInfoText || '').slice(0, 80));
}
if (engine === 'new' && ivx) {
  const x = JSON.parse(ivx);
  push('new-preset-applied', (x.psStatus || '').indexOf('已应用：基线') === 0 && x.psColor === 'rgb(136, 255, 136)', x.psStatus + ' / ' + x.psColor);
  push('new-preset-dose-fork', !!x.fork && (x.fork.label || '').indexOf('基线') >= 0 && x.fork.slope >= 0, JSON.stringify(x.fork));
  push('new-guidance-broadcast', (x.gdStatus || '').indexOf('指引：') === 0, x.gdStatus);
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
  push('noai-review-unsupported', a.reviewBadge === '不支持' && a.reviewStatus === '当前引擎不支持全楼诊断' && a.reviewDisabled === true, a.reviewBadge + ' / ' + a.reviewStatus);
  push('noai-review-hint', (a.reviewHint || '').indexOf('当前引擎不提供 AI 能力') >= 0, (a.reviewHint || '').slice(0, 40));
  push('noai-debrief-unsupported', a.debriefBadge === '不支持' && a.debriefStatus === '当前引擎不支持复盘报告' && a.debriefDisabled === true, a.debriefBadge + ' / ' + a.debriefStatus);
  push('noai-debrief-hint', (a.debriefHint || '').indexOf('当前引擎不提供 AI 能力') >= 0, (a.debriefHint || '').slice(0, 40));
} else if (engine === 'legacy') {
  // 老引擎已补 /llm/* 只读分析（engine=legacy-mason），但无干预原语 / 无场景生成：
  // 白名单能力由服务端字段表达（heuristic/llm 按钮禁用、gen 返回 engineUnsupported），面板仍走正常 JSON 渲染。
  push('legacy-analyst-json', !!a.llmBadge && a.llmBadge !== '不支持' && a.llmBadge !== '--', a.llmBadge);
  const disModes = a.cmdBtns.filter(b => b.disabled).map(b => b.mode).join(',');
  push('legacy-cmd-capability-restricted', disModes === 'heuristic,llm', disModes);
  push('legacy-gen-unsupported', a.genStatus === '当前引擎不支持场景生成' && a.genDisabled === true, a.genStatus + ' / disabled=' + a.genDisabled);
  push('legacy-review-unsupported', a.reviewBadge === '不支持' && a.reviewStatus === '当前引擎不支持全楼诊断' && a.reviewDisabled === true, a.reviewBadge + ' / ' + a.reviewStatus);
  push('legacy-review-hint', (a.reviewHint || '').indexOf('新引擎') >= 0, (a.reviewHint || '').slice(0, 50));
  push('legacy-debrief-unsupported', a.debriefBadge === '不支持' && a.debriefStatus === '当前引擎不支持复盘报告' && a.debriefDisabled === true, a.debriefBadge + ' / ' + a.debriefStatus);
  push('legacy-debrief-hint', (a.debriefHint || '').indexOf('新引擎') >= 0, (a.debriefHint || '').slice(0, 50));
  // 有本地 key（config/llm.properties）时「立即分析」应可点；无 key 时灰置并提示未配置
  const noKey = (a.llmHint || '').indexOf('未配置 LLM') >= 0
  push('legacy-analyze-key-consistent', noKey ? a.analyzeDisabled === true : a.analyzeDisabled === false,
    (a.llmHint || '').slice(0, 40) + ' / disabled=' + a.analyzeDisabled);
} else {
  push('new-llm-badge-json', !!a.llmBadge && a.llmBadge !== '不支持' && a.llmBadge !== '--', a.llmBadge);
  push('new-llm-hint-not-unsupported', (a.llmHint || '').indexOf('当前引擎不提供 AI 能力') < 0, a.llmHint.slice(0, 60));
  push('new-cmd-badge-json', !!a.cmdBadge && a.cmdBadge !== '不支持' && a.cmdBadge !== '--', a.cmdBadge);
  push('new-gen-badge-json', !!a.genBadge && a.genBadge !== '不支持' && a.genBadge !== '--', a.genBadge + ' / ' + a.genStatus);
  push('new-gen-status-not-unsupported', a.genStatus !== '当前引擎不支持场景生成', a.genStatus);
  const reviewReady = a.reviewBadge === '可用' || a.reviewBadge === '已完成'
  push('new-review-badge-json', reviewReady || a.reviewBadge === '未配置', a.reviewBadge + ' / ' + a.reviewStatus);
  push('new-review-btn-consistent', a.reviewDisabled === !reviewReady, 'disabled=' + a.reviewDisabled + ' badge=' + a.reviewBadge);
  push('new-review-status-not-unsupported', a.reviewStatus !== '当前引擎不支持全楼诊断', a.reviewStatus);
  push('new-review-hint-not-unsupported', (a.reviewHint || '').indexOf('当前引擎不提供 AI 能力') < 0, (a.reviewHint || '').slice(0, 50));
  const debriefReady = a.debriefBadge === '可用' || a.debriefBadge === '已完成'
  push('new-debrief-badge-json', debriefReady || a.debriefBadge === '未配置', a.debriefBadge + ' / ' + a.debriefStatus);
  push('new-debrief-btn-consistent', a.debriefDisabled === !debriefReady, 'disabled=' + a.debriefDisabled + ' badge=' + a.debriefBadge);
  push('new-debrief-status-not-unsupported', a.debriefStatus !== '当前引擎不支持复盘报告', a.debriefStatus);
  push('new-debrief-hint-not-unsupported', (a.debriefHint || '').indexOf('当前引擎不提供 AI 能力') < 0, (a.debriefHint || '').slice(0, 50));
}

const inf = JSON.parse(info);
push('info-tab-shows-flex', inf.pageInfoDisplay === 'flex', inf.pageInfoDisplay);
push('info-state-grid', inf.hasGrid === true, (inf.info || '').slice(0, 60));
push('info-tab-switch-on', inf.tabOn === 'info', inf.tabOn);

const e = JSON.parse(eng);
push('engine-modal-opens', e.modalDisplay !== 'none' && e.rows >= 2 && e.tests >= 2, JSON.stringify(e));
// V3-3a：引擎弹窗构件区 —— 新引擎出完整清单（智能体+参数控件）；老引擎只支持环境构件（节点选择+渲染器）；
// noai 桩 /components 回退 HTML → 明确提示不支持且按钮禁用
if (engine === 'new') {
  push('comp-list-loaded', e.compSels.indexOf('engCompAgents') >= 0 && e.agentOpts > 0 && e.compText.indexOf('没有 /components') < 0, JSON.stringify({ sels: e.compSels, n: e.agentOpts, t: e.compText }));
  push('comp-option-controls', e.agentOptTypes.length >= 1 && ['boolean', 'layer', 'enum', 'int', 'float'].some(t => e.agentOptTypes.indexOf(t) >= 0), JSON.stringify(e.agentOptTypes));
  push('comp-buttons-enabled', e.applyDisabled === false && e.hotDisabled === false, JSON.stringify({ a: e.applyDisabled, h: e.hotDisabled }));
  if (hotRes) {
    const h = JSON.parse(hotRes);
    push('comp-hot-update', h.ok && (h.msg || '').indexOf('已热更新 1 项') === 0 && h.hasOverride === true, JSON.stringify(h));
  }
} else if (engine === 'legacy') {
  push('comp-env-only-legacy', JSON.stringify(e.compSels) === JSON.stringify(['engCompEnv', 'engCompEnvRenderer']) && e.compText.indexOf('环境构件') >= 0 && e.agentOpts === 0, JSON.stringify({ sels: e.compSels, n: e.agentOpts, t: e.compText.slice(0, 60) }));
  push('comp-buttons-enabled', e.applyDisabled === false && e.hotDisabled === false, JSON.stringify({ a: e.applyDisabled, h: e.hotDisabled }));
} else {
  push('comp-unsupported-notice', e.compText.indexOf('没有 /components 接口') >= 0, e.compText);
  push('comp-buttons-disabled', e.applyDisabled === true && e.hotDisabled === true, JSON.stringify({ a: e.applyDisabled, h: e.hotDisabled }));
}

// V3-3b：平面图 DOM 契约 + 绘制 + 交互（三引擎同构：legacy/noai 也有 /state 网格或空场景）
const pl = JSON.parse(plan);
push('plan-tab-shows-flex', pl.pageDisplay === 'flex', pl.pageDisplay);
push('plan-minimap-sized', pl.minimap && pl.minimap.w >= 200 && pl.minimap.h >= 200 && pl.minimap.cw > 0, JSON.stringify(pl.minimap));
push('plan-toolbar-8-buttons', pl.toolButtons === 8 && pl.floorControls === 3, pl.toolButtons + '/' + pl.floorControls);
push('plan-floor-info-bar', !!pl.fiFloor && /^F\d+ 层$/.test(pl.fiFloor) && pl.fiArea !== '--' && pl.fiArea !== '' && pl.floorLabel === 'F1', JSON.stringify({ f: pl.fiFloor, a: pl.fiArea, l: pl.floorLabel }));
push('plan-initial-legend-hidden', pl.legendDisplay === 'none' || pl.legendDisplay === '', pl.legendDisplay);
push('plan-zoom-modal-initial-hidden', pl.zoomModalDisplay === 'none' || pl.zoomModalDisplay === '', pl.zoomModalDisplay);
push('plan-debug-exposed', !!pl.pd && pl.pd.hasData === true && Array.isArray(pl.pd.floors) && pl.pd.floors.length >= 1, JSON.stringify(pl.pd && pl.pd.floors));
if (engine === 'new') {
  // 楼层数与场景有关（单层场景 floors=[0]；多层场景 floors>1 且有缩略条）——校验「缩略条数与楼层数一致、显示规则正确」
  const nf = pl.pd ? pl.pd.floors.length : 0;
  push('plan-floors-thumbs-consistent', nf >= 1 && pl.thumbCanvases === nf && pl.thumbDisplay === (nf > 1 ? 'flex' : 'none'), JSON.stringify({ floors: pl.pd && pl.pd.floors, thumbs: pl.thumbCanvases, disp: pl.thumbDisplay }));
  push('plan-minimap-painted', pl.minimap && pl.minimap.painted >= 5, String(pl.minimap && pl.minimap.painted));
} else if (engine === 'legacy') {
  push('plan-legacy-thumbs-consistent', pl.pd && pl.thumbCanvases === pl.pd.floors.length && pl.thumbDisplay === (pl.pd.floors.length > 1 ? 'flex' : 'none'), JSON.stringify({ floors: pl.pd && pl.pd.floors, thumbs: pl.thumbCanvases, disp: pl.thumbDisplay }));
  push('plan-minimap-painted', pl.minimap && pl.minimap.painted >= 2, String(pl.minimap && pl.minimap.painted));
} else {
  // noai 桩：/state 已给出空网格？→ 有数据时能画，无数据时平面图保持初始（不报错）
  push('plan-noai-safe', pl.pageDisplay === 'flex' && pl.minimap && pl.minimap.painted >= 0, JSON.stringify(pl.minimap));
}
const px = JSON.parse(planX);
push('plan-legend-toggle', px.legendAfter === 'block', px.legendAfter);
push('plan-minimap-tooltip', px.tipShow === 'block' && (px.tipHtml || '').indexOf('体素(') === 0, px.tipShow + ' / ' + (px.tipHtml || '').slice(0, 50));
push('plan-click-focus-camera', px.camBefore && px.camAfter && (Math.abs(px.camAfter.x - px.camBefore.x) > 0.01 || Math.abs(px.camAfter.z - px.camBefore.z) > 0.01), JSON.stringify({ b: px.camBefore, a: px.camAfter }));
// noai 桩是极小空场景（墙线只占 ~1% 像素），只要求画布已按弹窗尺寸建立并完成绘制（painted>=0）
push('plan-zoom-opens-painted', px.zoomOpen.display === 'flex' && px.zoomOpen.canvas && px.zoomOpen.canvas.w >= 300 && px.zoomOpen.canvas.h >= 200 && px.zoomOpen.painted >= (engine === 'noai' ? 0 : 5), JSON.stringify(px.zoomOpen));
push('plan-zoom-tooltip', px.zoomTip.show === 'block' && (px.zoomTip.html || '').indexOf('温度') >= 0, px.zoomTip.show + ' / ' + (px.zoomTip.html || '').slice(0, 50));
push('plan-zoom-esc-closes', px.afterEsc === 'none', px.afterEsc);
if (engine === 'new') {
  // 多层场景：▲ 应切到 F2；单层场景：保持 F1（不越界）
  if (pl.pd && pl.pd.floors.length > 1) push('plan-zoom-floor-step', px.fl0 === 'F1' && px.fl1 === 'F2', px.fl0 + '→' + px.fl1);
  else push('plan-zoom-floor-single-stays', px.fl0 === 'F1' && px.fl1 === 'F1', px.fl0 + '→' + px.fl1);
}

// V3-3b(下)：地图管理弹窗
const mp = JSON.parse(mapM);
push('map-modal-opens', mp.before === 'none' && mp.afterOpen === 'block' && mp.headerText === '🗺️ 地图管理', mp.before + '→' + mp.afterOpen + ' / ' + mp.headerText);
push('map-modal-dom-complete', mp.missing.length === 0, 'missing=' + mp.missing.join(','));
push('map-modal-editor-canvas', mp.canv && mp.canv.w === 600 && mp.canv.h === 400 && mp.painted >= 0, JSON.stringify(mp.canv) + ' painted=' + mp.painted);
push('map-modal-boundary-toggle', mp.bTxt0 === '🟨 边界' && mp.bTxt1 === '🟨 取消边界', mp.bTxt0 + '→' + mp.bTxt1);
push('map-modal-fire-toggle', mp.f0 === '🔥 火源' && mp.f1 === '🔥 取消火源', mp.f0 + '→' + mp.f1);
push('map-modal-debug-exposed', !!mp.md && mp.md.open === true && Array.isArray(mp.md.maps) && Array.isArray(mp.md.modules), mp.md ? JSON.stringify({ maps: mp.md.maps.length, modules: mp.md.modules.length }) : 'null');
push('map-modal-closes', mp.afterClose === 'none' && mp.mdClosedOpen === false, mp.afterClose + ' / open=' + mp.mdClosedOpen);
if (engine === 'new') {
  push('map-modal-new-modules', mp.md && mp.md.modules.indexOf('default') >= 0 && mp.md.modules.indexOf('mock') < 0 && mp.md.curModuleQuery.indexOf('module=') >= 0, mp.md ? JSON.stringify({ m: mp.md.modules, q: mp.md.curModuleQuery }) : 'null');
  push('map-modal-new-scenarios', mp.md && mp.md.cmpScenarios.length >= 1 && !!mp.md.cmpSel && mp.md.editorReady === true, mp.md ? JSON.stringify({ n: mp.md.cmpScenarios.length, sel: mp.md.cmpSel, er: mp.md.editorReady }) : 'null');
}

// 截图前回到平面图页（让截图展示 V3-3b 交付面）
await ev(`document.querySelector('#rpTabs .rp-tab[data-rp="plan"]').click()`);
await sleep(500);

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