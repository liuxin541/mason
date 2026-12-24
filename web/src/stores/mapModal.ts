/**
 * V3-3b(下) 地图管理弹窗 store：地图列表/加载、实验模块与协同参数、同场景对照实验（/compare）、
 * 多种子矩阵（/compareMatrix + 轮询 + 取消/续跑）、绘制编辑器（120×80 障碍编辑、边界、火源、/saveMap、
 * /setBoundary、/setFireSources）、图片生成地图（/uploadMapImage）。
 *
 * 从旧页（web/legacy/fireescape.v1.html）移植：
 *   mapBtn/modal 关闭（6141–6165）、initEditor/drawEditor（6167–6213）、loadAgentModules（6215–6234）、
 *   loadCompareScenarios/renderCompare/renderMatrix/pollMatrix/matrixButtons/cancelMatrix/resumeMatrix/
 *   runMatrix/runCompare/experimentQuery/loadMapList（6778–6979）、编辑器按钮与事件（6981–7116）。
 *
 * 约定：与旧页同，写接口（/saveMap /loadMap /setBoundary /setFireSources /uploadMapImage）沿用「不解析响应体、只看 HTTP 2xx」；
 * 对照实验与矩阵按 JSON 解析。`#moduleInfo` 在旧页已被 mountInterventionDock 搬进统计页，弹窗里不再重复渲染。
 */
import { reactive } from 'vue'
import { addLog } from '@/stores/ui'
import { fetchText, getJson, postJson } from '@/api/http'
import { pollStateOnce } from '@/stores/sim'
import { refreshModuleInfo } from '@/stores/intervention'
import { stageSetControlsEnabled } from '@/stores/bridge'

export interface ModuleItem {
  id: string
  version?: string
}

export interface CompareRow {
  module: string
  status: string
  evacCompletionTime?: number | null
  evacuated?: number
  rerouteAvg?: number
  incapacitated?: number
  finalStep?: number
}

export interface CompareResp {
  ok?: boolean
  error?: string
  scenario?: string
  exitFlow?: boolean
  rows?: CompareRow[]
}

export interface MatrixSummaryItem {
  runs: number
  evacuatedAvg: number
  evacTimeAvg: number
  completedRuns: number
  rerouteAvg: number
}

export interface MatrixResp {
  ok?: boolean
  error?: string
  jobId?: string
  state?: string
  progress?: number
  total?: number
  scenario?: string
  exitFlow?: boolean
  summary?: Record<string, MatrixSummaryItem>
  rows?: unknown[]
}

export const mm = reactive({
  open: false,
  maps: [] as string[],
  modules: [] as ModuleItem[],
  curModule: '' as string,
  exitFlow: true,
  cmpScenarios: [] as string[],
  cmpSel: '' as string,
  cmpSeeds: '1,7,20261209',
  cmpStatus: '',
  cmpResultHtml: '',
  cmpMatrixStatus: '',
  cmpMatrixResultHtml: '',
  matrixRunning: false,
  matrixResumable: false,
  coordDiscover: '6',
  coordShare: '4',
  coordTrust: '0.3',
  newMapName: 'newmap.map',
  threshold: 128,
  drawingBoundary: false,
  drawingFire: false,
  /** 编辑器就绪（/state 已拿到 obstacle） */
  editorReady: false,
  /** 当前引擎不提供 /listMaps（老引擎 / noai 桩） */
  mapsUnsupported: false,
  /** 当前引擎不提供 /modules（老引擎 / noai 桩） */
  modulesUnsupported: false
})

// ---- 编辑器普通变量（不进响应式：大数组 / canvas / 绘制状态） ----
const EDITOR_W = 120
const EDITOR_H = 80
let editorCanvas: HTMLCanvasElement | null = null
let editorCtx: CanvasRenderingContext2D | null = null
let editorObstacles: number[][] | null = null
let currentDrawType = 0
let boundaryPoints: number[][] = []
let editorFireSources: { x: number; y: number }[] = []
let matrixTimer: ReturnType<typeof setInterval> | null = null
let matrixJobId: string | null = null

export function setEditorCanvas(el: HTMLCanvasElement | null): void {
  editorCanvas = el
  editorCtx = el ? el.getContext('2d') : null
}

// ================================================================
// 弹窗开关
// ================================================================
export function openMapModal(): void {
  mm.open = true
  stageSetControlsEnabled(false)
  void loadMapList()
  void loadAgentModules()
  initEditor()
}

export function closeMapModal(): void {
  mm.open = false
  stageSetControlsEnabled(true)
}

// ================================================================
// 地图列表（旧页 loadMapList）
// ================================================================
export async function loadMapList(): Promise<void> {
  try {
    const data = await getJson<{ maps?: string[] }>('/listMaps')
    mm.mapsUnsupported = false
    mm.maps = Array.isArray(data.maps) ? data.maps : []
  } catch {
    // 引擎不提供 /listMaps（老引擎 / noai 桩）——不记错误日志，弹窗内给不支持提示
    mm.mapsUnsupported = true
    mm.maps = []
  }
}

export async function clickMap(map: string): Promise<void> {
  if (!confirm(`加载地图 ${map} 会重置当前模拟，确定吗？`)) return
  try {
    const r = await fetchText(`/loadMap?name=${encodeURIComponent(map)}${experimentQuery()}`, { method: 'POST', timeoutMs: 120000 })
    if (!r.ok) {
      addLog(`加载失败: HTTP ${r.status}`, 'error')
      return
    }
    addLog(`已加载地图: ${map}`, 'info')
    closeMapModal()
    void pollStateOnce()
  } catch (e) {
    addLog(`加载失败: ${e}`, 'error')
  }
}

// ================================================================
// 实验模块 / 对照场景（旧页 loadAgentModules / loadCompareScenarios）
// ================================================================
export async function loadAgentModules(): Promise<void> {
  try {
    const data = await getJson<{ current?: string; modules?: ModuleItem[]; exitFlowEnabled?: boolean }>('/modules')
    const cur = (data.current || '').trim()
    mm.modulesUnsupported = false
    // 占位模块 mock 不进实验下拉
    mm.modules = (data.modules || []).filter((m) => m.id !== 'mock')
    mm.curModule = cur
    mm.exitFlow = !!data.exitFlowEnabled
    void refreshModuleInfo()
    await loadCompareScenarios()
  } catch {
    // 引擎不提供 /modules（老引擎 / noai 桩）——不记错误日志，弹窗内给不支持提示
    mm.modulesUnsupported = true
    mm.modules = []
  }
}

export async function loadCompareScenarios(): Promise<void> {
  try {
    const data = await getJson<{ maps?: string[] }>('/listMaps')
    const keep = mm.cmpSel
    const list = Array.isArray(data.maps) ? data.maps : []
    mm.cmpScenarios = list
    mm.cmpSel = keep && list.indexOf(keep) >= 0 ? keep : list[0] || ''
  } catch {
    /* 静默：旧页同 */
  }
}

/** 旧页 experimentQuery：module / exitFlow，coordinated 时附三个协同参数 */
export function experimentQuery(): string {
  let q = ''
  if (mm.curModule) q += `&module=${encodeURIComponent(mm.curModule)}`
  q += `&exitFlow=${mm.exitFlow ? 'true' : 'false'}`
  if (mm.curModule === 'coordinated') {
    if (mm.coordDiscover) q += `&coordDiscover=${encodeURIComponent(mm.coordDiscover)}`
    if (mm.coordShare) q += `&coordShare=${encodeURIComponent(mm.coordShare)}`
    if (mm.coordTrust) q += `&coordTrust=${encodeURIComponent(mm.coordTrust)}`
  }
  return q
}

// ================================================================
// 对照实验（旧页 runCompare / renderCompare）
// ================================================================
export function renderCompare(resp: CompareResp | null): void {
  if (!resp || !resp.ok) {
    mm.cmpResultHtml = `<span style="color:#f66;">对比失败：${(resp && resp.error) || '未知错误'}</span>`
    return
  }
  const rows = resp.rows || []
  let html = `<div style="margin-bottom:4px;color:#8bd;">${resp.scenario} ｜ 出口通行模型：${resp.exitFlow ? '开' : '关'}</div>`
  html +=
    '<table style="border-collapse:collapse;font-size:12px;"><tr>' +
    ['模块', '状态', '完成时间(s)', '撤离', '改选均值', '失能', '末步']
      .map((h) => `<th style="border:1px solid #444;padding:2px 6px;color:#9cf;">${h}</th>`)
      .join('') +
    '</tr>'
  rows.forEach((r) => {
    const t = r.evacCompletionTime && r.evacCompletionTime > 0 ? r.evacCompletionTime.toFixed(1) : '未完成'
    html +=
      '<tr>' +
      `<td style="border:1px solid #444;padding:2px 6px;">${r.module}</td>` +
      `<td style="border:1px solid #444;padding:2px 6px;">${r.status}</td>` +
      `<td style="border:1px solid #444;padding:2px 6px;">${t}</td>` +
      `<td style="border:1px solid #444;padding:2px 6px;">${r.evacuated}</td>` +
      `<td style="border:1px solid #444;padding:2px 6px;">${r.rerouteAvg}</td>` +
      `<td style="border:1px solid #444;padding:2px 6px;">${r.incapacitated}</td>` +
      `<td style="border:1px solid #444;padding:2px 6px;">${r.finalStep}</td>` +
      '</tr>'
  })
  html += '</table>'
  mm.cmpResultHtml = html
}

export async function runCompare(): Promise<void> {
  if (!mm.cmpSel) {
    mm.cmpStatus = '请先选择场景'
    return
  }
  mm.cmpStatus = '运行中…（两次全量仿真）'
  try {
    const resp = await postJson<CompareResp>(
      `/compare?name=${encodeURIComponent(mm.cmpSel)}&exitFlow=${mm.exitFlow ? 'true' : 'false'}`,
      undefined,
      300000
    )
    mm.cmpStatus = resp.ok ? '完成' : '失败'
    renderCompare(resp)
    addLog(`对比完成: ${resp.scenario || ''}`, 'info')
  } catch (e) {
    mm.cmpStatus = '失败'
    addLog('对比失败: ' + e, 'error')
  }
}

// ================================================================
// 多种子矩阵（旧页 runMatrix / pollMatrix / matrixButtons / cancelMatrix / resumeMatrix / renderMatrix）
// ================================================================
export function renderMatrix(resp: MatrixResp | null): void {
  if (!resp || !resp.ok) {
    mm.cmpMatrixResultHtml = `<span style="color:#f66;">矩阵失败：${(resp && resp.error) || '未知错误'}</span>`
    return
  }
  const sum = resp.summary || {}
  let html = `<div style="margin-bottom:4px;color:#8bd;">${resp.scenario} ｜ 出口通行模型：${resp.exitFlow ? '开' : '关'} ｜ 进度 ${resp.progress}/${resp.total}</div>`
  if (Object.keys(sum).length) {
    html +=
      '<table style="border-collapse:collapse;font-size:12px;margin-bottom:8px;"><tr>' +
      ['模块', '运行次数', '平均撤离', '平均完成时间(s)', '完成次数', '平均改选']
        .map((h) => `<th style="border:1px solid #444;padding:2px 6px;color:#9cf;">${h}</th>`)
        .join('') +
      '</tr>'
    ;['default', 'coordinated'].forEach((k) => {
      const a = sum[k]
      if (!a) return
      const t = a.evacTimeAvg > 0 ? a.evacTimeAvg.toFixed(1) : '—'
      html +=
        '<tr>' +
        `<td style="border:1px solid #444;padding:2px 6px;">${k}</td>` +
        `<td style="border:1px solid #444;padding:2px 6px;">${a.runs}</td>` +
        `<td style="border:1px solid #444;padding:2px 6px;">${a.evacuatedAvg}</td>` +
        `<td style="border:1px solid #444;padding:2px 6px;">${t}</td>` +
        `<td style="border:1px solid #444;padding:2px 6px;">${a.completedRuns}</td>` +
        `<td style="border:1px solid #444;padding:2px 6px;">${a.rerouteAvg}</td>` +
        '</tr>'
    })
    html += '</table>'
  }
  mm.cmpMatrixResultHtml = html
}

function stopMatrixTimer(): void {
  if (matrixTimer) {
    clearInterval(matrixTimer)
    matrixTimer = null
  }
}

export function pollMatrix(jobId: string): void {
  matrixJobId = jobId
  stopMatrixTimer()
  matrixTimer = setInterval(() => {
    void (async () => {
      try {
        const resp = await getJson<MatrixResp>(`/compareMatrix?jobId=${encodeURIComponent(jobId)}`)
        if (!resp.ok) {
          mm.cmpMatrixStatus = '失败'
          stopMatrixTimer()
          renderMatrix(resp)
          return
        }
        mm.cmpMatrixStatus = `${resp.state} ${resp.progress}/${resp.total}`
        renderMatrix(resp)
        // done/failed/cancelled/interrupted 都是终态；interrupted 来自进程重启后的恢复
        if (['done', 'failed', 'cancelled', 'interrupted'].indexOf(resp.state || '') >= 0) {
          stopMatrixTimer()
          matrixButtons(resp.state || '')
        }
      } catch {
        mm.cmpMatrixStatus = '轮询失败'
        stopMatrixTimer()
      }
    })()
  }, 1200)
}

/** 只有运行中给「取消」；被取消/中断的给「继续」（续跑跳过已完成组合） */
export function matrixButtons(state: string): void {
  const running = state === 'running' || state === '提交中'
  mm.matrixRunning = running
  mm.matrixResumable = state === 'cancelled' || state === 'interrupted'
}

export async function cancelMatrix(): Promise<void> {
  if (!matrixJobId) return
  try {
    const resp = await postJson<{ ok?: boolean; error?: string }>(`/cancelMatrix?jobId=${encodeURIComponent(matrixJobId)}`, undefined, 15000)
    mm.cmpMatrixStatus = resp.ok ? '已请求取消（当前这一局跑完即停）' : resp.error || '取消失败'
    if (resp.ok) pollMatrix(matrixJobId)
  } catch (e) {
    mm.cmpMatrixStatus = '取消失败'
    addLog('取消失败: ' + e, 'error')
  }
}

export async function resumeMatrix(): Promise<void> {
  if (!matrixJobId) return
  try {
    const resp = await postJson<{ ok?: boolean; error?: string }>(
      `/compareMatrix?jobId=${encodeURIComponent(matrixJobId)}&resume=1`,
      undefined,
      15000
    )
    if (!resp.ok) {
      mm.cmpMatrixStatus = resp.error || '续跑失败'
      return
    }
    mm.cmpMatrixStatus = '续跑中…'
    matrixButtons('running')
    pollMatrix(matrixJobId)
  } catch (e) {
    mm.cmpMatrixStatus = '续跑失败'
    addLog('续跑失败: ' + e, 'error')
  }
}

export async function runMatrix(): Promise<void> {
  if (!mm.cmpSel) {
    mm.cmpMatrixStatus = '请先选择场景'
    return
  }
  mm.cmpMatrixStatus = '提交中…'
  const seeds = (mm.cmpSeeds || '').trim()
  try {
    const resp = await postJson<MatrixResp>(
      `/compareMatrix?name=${encodeURIComponent(mm.cmpSel)}&seeds=${encodeURIComponent(seeds)}&exitFlow=${mm.exitFlow ? 'true' : 'false'}`,
      undefined,
      15000
    )
    if (!resp.ok) {
      mm.cmpMatrixStatus = '提交失败'
      renderMatrix(resp)
      return
    }
    mm.cmpMatrixStatus = `已提交 ${resp.jobId}`
    matrixButtons('running')
    pollMatrix(resp.jobId || '')
  } catch (e) {
    mm.cmpMatrixStatus = '提交失败'
    addLog('矩阵提交失败: ' + e, 'error')
  }
}

// ================================================================
// 绘制编辑器（旧页 initEditor / drawEditor / handleEditorClick / syncFireSources）
// ================================================================
export function initEditor(): void {
  if (editorCanvas) {
    editorCanvas.width = 600
    editorCanvas.height = 400
  }
  void (async () => {
    try {
      const d = await getJson<{
        obstacle?: number[][][] | number[][]
        fireSources?: { x: number; y: number }[]
      }>('/state')
      // 为了兼容编辑器，取 Z=0 的 obstacle 作为编辑对象
      const obs = d.obstacle as number[][][] | undefined
      editorObstacles = (obs && Array.isArray(obs[0]) ? (obs[0] as unknown as number[][]) : (obs as unknown as number[][])) || null
      editorFireSources = Array.isArray(d.fireSources) ? d.fireSources.map((f) => ({ x: f.x, y: f.y })) : []
      mm.editorReady = !!editorObstacles
      drawEditor()
    } catch (e) {
      addLog('初始化编辑器失败: ' + e, 'error')
    }
  })()
}

export function drawEditor(): void {
  if (!editorObstacles || !editorCanvas || !editorCtx) return
  const ctx = editorCtx
  const cellW = editorCanvas.width / EDITOR_W
  const cellH = editorCanvas.height / EDITOR_H
  ctx.clearRect(0, 0, editorCanvas.width, editorCanvas.height)
  for (let i = 0; i < EDITOR_W; i++) {
    for (let j = 0; j < EDITOR_H; j++) {
      const val = editorObstacles[i]?.[j]
      if (val === 1) ctx.fillStyle = '#4a4a5a'
      else if (val === 2) ctx.fillStyle = '#ff8c00'
      else if (val === 3) ctx.fillStyle = '#2196f3'
      else if (val === 4) ctx.fillStyle = '#4caf50'
      else if (val === 5) ctx.fillStyle = '#ff1744'
      else ctx.fillStyle = '#111'
      ctx.fillRect(i * cellW, j * cellH, cellW, cellH)
      ctx.strokeStyle = '#333'
      ctx.strokeRect(i * cellW, j * cellH, cellW, cellH)
    }
  }
  for (const f of editorFireSources) {
    const x = f.x * cellW + cellW / 2
    const y = f.y * cellH + cellH / 2
    ctx.fillStyle = '#ff1744'
    ctx.beginPath()
    ctx.arc(x, y, Math.min(cellW, cellH) / 2.5, 0, 2 * Math.PI)
    ctx.fill()
    ctx.strokeStyle = '#fff'
    ctx.lineWidth = 1
    ctx.stroke()
  }
}

export function setDrawType(t: number): void {
  currentDrawType = t
}

function syncFireSources(): void {
  if (editorFireSources.length === 0) return
  const coords = editorFireSources.map((f) => [f.x, f.y])
  void fetchText('/setFireSources', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ sources: coords })
  })
    .then(() => addLog('火源已更新', 'info'))
    .catch((err) => addLog('更新火源失败: ' + err, 'error'))
}

function handleEditorClick(e: MouseEvent, isRight: boolean): void {
  if (!editorCanvas || !editorObstacles) return
  const rect = editorCanvas.getBoundingClientRect()
  const scaleX = editorCanvas.width / rect.width
  const scaleY = editorCanvas.height / rect.height
  const mouseX = (e.clientX - rect.left) * scaleX
  const mouseY = (e.clientY - rect.top) * scaleY
  const cellW = editorCanvas.width / EDITOR_W
  const cellH = editorCanvas.height / EDITOR_H
  const gridX = Math.floor(mouseX / cellW)
  const gridY = Math.floor(mouseY / cellH)
  if (gridX < 0 || gridX >= EDITOR_W || gridY < 0 || gridY >= EDITOR_H) return

  if (mm.drawingFire) {
    const idx = editorFireSources.findIndex((f) => f.x === gridX && f.y === gridY)
    if (idx >= 0) editorFireSources.splice(idx, 1)
    else editorFireSources.push({ x: gridX, y: gridY })
    drawEditor()
    syncFireSources()
    return
  }
  if (isRight) {
    if (!editorObstacles[gridX]) editorObstacles[gridX] = []
    editorObstacles[gridX][gridY] = 0
  } else {
    if (!editorObstacles[gridX]) editorObstacles[gridX] = []
    editorObstacles[gridX][gridY] = currentDrawType
  }
  drawEditor()
}

export function editorClick(e: MouseEvent): void {
  // 边界绘制模式下单击 = 记录一个边界点（旧页在边界模式下点击也会同时画格子；dblclick 才提交边界）
  if (mm.drawingBoundary && editorCanvas) {
    const rect = editorCanvas.getBoundingClientRect()
    const cellW = editorCanvas.width / EDITOR_W
    const cellH = editorCanvas.height / EDITOR_H
    const gridX = Math.floor(((e.clientX - rect.left) * (editorCanvas.width / rect.width)) / cellW)
    const gridY = Math.floor(((e.clientY - rect.top) * (editorCanvas.height / rect.height)) / cellH)
    boundaryPoints.push([gridX, gridY])
  }
  handleEditorClick(e, false)
}

export function editorContextMenu(e: MouseEvent): void {
  e.preventDefault()
  handleEditorClick(e, true)
}

export function editorDblClick(): void {
  if (!mm.drawingBoundary || boundaryPoints.length < 3) return
  void fetchText('/setBoundary', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ points: boundaryPoints })
  })
    .then((r) => {
      if (!r.ok) throw new Error('HTTP ' + r.status)
      addLog('边界已设置', 'info')
      mm.drawingBoundary = false
      initEditor()
      closeMapModal()
      void pollStateOnce()
    })
    .catch((err) => addLog('设置边界失败: ' + err, 'error'))
}

export function clearMap(): void {
  if (!editorObstacles) return
  if (!confirm('清除所有障碍物？')) return
  for (let i = 0; i < EDITOR_W; i++) {
    for (let j = 0; j < EDITOR_H; j++) {
      if (!editorObstacles[i]) editorObstacles[i] = []
      editorObstacles[i][j] = 0
    }
  }
  drawEditor()
}

export function saveNewMap(): void {
  let name = (mm.newMapName || '').trim() || 'custom.map'
  if (!name.endsWith('.map')) name += '.map'
  void fetchText('/saveMap', {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: `name=${encodeURIComponent(name)}`
  })
    .then((r) => {
      if (!r.ok) throw new Error('HTTP ' + r.status)
      addLog(`地图已保存: ${name}`, 'info')
      void loadMapList()
    })
    .catch((e) => addLog(`保存失败: ${e}`, 'error'))
}

export function toggleBoundary(): void {
  mm.drawingBoundary = !mm.drawingBoundary
  boundaryPoints = []
  addLog(mm.drawingBoundary ? '进入边界绘制模式：点击画点，双击闭合' : '退出边界绘制模式', 'info')
  drawEditor()
}

export function toggleFire(): void {
  mm.drawingFire = !mm.drawingFire
  addLog(mm.drawingFire ? '进入火源绘制模式' : '退出火源绘制模式', 'info')
  drawEditor()
}

// ================================================================
// 图片生成地图（旧页 generateMapBtn）
// ================================================================
export function generateMapFromFile(file: File | null | undefined): void {
  if (!file) {
    addLog('请先选择一张图片', 'error')
    return
  }
  const reader = new FileReader()
  reader.onload = function (ev) {
    const result = String((ev.target && ev.target.result) || '')
    const base64 = result.split(',')[1]
    const threshold = parseInt(String(mm.threshold), 10)
    void fetchText('/uploadMapImage', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ imageData: base64, threshold: threshold })
    })
      .then((response) => {
        if (response.ok) {
          addLog('地图已从图片生成并应用', 'info')
          closeMapModal()
          void pollStateOnce()
          initEditor()
        } else {
          addLog('生成地图失败: ' + response.status, 'error')
        }
      })
      .catch((err) => addLog('请求失败: ' + err, 'error'))
  }
  reader.readAsDataURL(file)
}

/** 组件卸载/测试清理：停掉矩阵轮询 */
export function disposeMapModal(): void {
  stopMatrixTimer()
}

/** 调试快照（挂 window.__mapModalDebug） */
export function mapModalDebug(): Record<string, unknown> {
  return {
    open: mm.open,
    maps: mm.maps.slice(),
    modules: mm.modules.map((m) => m.id),
    curModule: mm.curModule,
    exitFlow: mm.exitFlow,
    cmpScenarios: mm.cmpScenarios.slice(),
    cmpSel: mm.cmpSel,
    cmpStatus: mm.cmpStatus,
    cmpMatrixStatus: mm.cmpMatrixStatus,
    matrixRunning: mm.matrixRunning,
    matrixResumable: mm.matrixResumable,
    editorReady: mm.editorReady,
    drawingBoundary: mm.drawingBoundary,
    drawingFire: mm.drawingFire,
    newMapName: mm.newMapName,
    curModuleQuery: experimentQuery()
  }
}