/**
 * V3-3b 平面图 store：楼层检测、小地图视图/楼层选择/工具栏选项、楼层信息条、放大弹窗状态，
 * 以及 2D 画布重绘调度（绘制纯函数在 render2d/minimap.ts）。
 *
 * 从旧页（web/legacy/fireescape.v1.html）移植：
 *   updateFloorInfo/hasFireOnFloor/hasSmokeOnFloor（1212–1283）、ensurePlanViewReady/resizePlanViewCanvas/
 *   fitMinimapToContent（2261–2315）、detectFloors/pickDefaultFloor（3783–3896）、voxelToScreen/screenToVoxel/
 *   zoomScreenToVoxel（3899–3919）、buildThumbStrip/drawThumbStrip（4359–4403）、updateFloorLabel/楼层切换（4425–4460）、
 *   工具栏按钮（4463–4490）、放大弹窗（4515–4944）、小地图交互（4948–5061）。
 *
 * 约定：/state 原始大数组只放在本模块普通变量 currentData 里，不进 Vue 响应式；
 * 房间监控在旧页默认停用（MONITOR_ENABLED=false，点 📹 只提示「房间监控功能已停用」），Vue 版保持一致，不迁监控渲染。
 */
import { nextTick, reactive, watch } from 'vue'
import { addLog } from '@/stores/ui'
import { getJson } from '@/api/http'
import { modelFloor, modelPick, switchTeachingFloor, teachingLoadedFloor, teachingScenarioReady } from '@/stores/model'
import { stageFocusVoxel, stageGetCamInfo } from '@/stores/bridge'
import {
  drawFloorLayer,
  drawMinimap as drawMinimapCanvas,
  drawZoomMap as drawZoomCanvas,
  fallbackRangeForZ,
  rangeOfDisplayZ,
  type FloorRange,
  type MinimapRuntime,
  type PlanData,
  type PlanOptions,
  type PlanView
} from '@/render2d/minimap'

export const MONITOR_ENABLED = false

/** V3-13：折展全楼同场平面的楼层配色（下标=出生楼层 1..4） */
const FOLDED_FLOOR_COLORS = ['', '#ffd54f', '#4fc3f7', '#81c784', '#e57373']

interface FoldedFrame {
  step: number
  t: number
  active: number
  evacuated: number
  incapacitated: number
  /** [x, y, state(0=在场 1=撤离 2=失能), originFloor(1..4)] */
  agents: number[][]
}

interface FoldedResp {
  ok?: boolean
  error?: string
  nx?: number
  ny?: number
  cellSizeM?: number
  gridLabel?: string
  agents?: number
  perFloorAgents?: number
  finalStep?: number
  finalTime?: number
  evacuated?: number
  incapacitated?: number
  floors?: { floor: number; y0: number; y1: number }[]
  stairWells?: { x: number; y: number; w: number; h: number; label?: string }[]
  obstacles?: string[]
  exits?: { id: string; label: string; x: number; y: number; z: number }[]
  frames?: FoldedFrame[]
  description?: string
  boundaries?: string
}

let currentData: PlanData | null = null
/** V3-13：教学楼模型驱动时各楼层缓存（供缩略条显示已加载楼层真实平面） */
const teachingCache: (PlanData | null)[] = [null, null, null, null]
/** V3-13：折展全楼同场平面状态 */
let foldedResp: FoldedResp | null = null
let foldedObstacle: number[][][] | null = null
let foldedFrameIdx = 0
let foldedTimer: number | null = null
const view: PlanView = { scale: 1, offsetX: 0, offsetY: 0 }
const options: PlanOptions = { grid: true, overlay: false, scale: true, focus: true }
let floors: number[] = []
let floorRanges: FloorRange[] = []
let currentFloorZ = -1
let lastDetectStep = -1
let voxelSize = 0.5
let minimapReady = false
const lastSize = { w: 0, h: 0, gridW: 0, gridH: 0 }
let hover: { x: number; y: number } | null = null

let minimapCanvas: HTMLCanvasElement | null = null
let minimapCtx: CanvasRenderingContext2D | null = null

// 放大弹窗（独立坐标系）
const zoomView: PlanView = { scale: 1, offsetX: 0, offsetY: 0 }
let zoomFloorZ = -1
let zoomHover: { x: number; y: number } | null = null
let zoomCanvas: HTMLCanvasElement | null = null
let zoomCtx: CanvasRenderingContext2D | null = null
let zoomBody: HTMLElement | null = null
let zoomRedrawPending = false

/** 响应式 UI 状态（仅标量/短字符串，供模板绑定） */
export const planUi = reactive({
  floorLabel: 'F1',
  fiFloor: 'F1 层',
  fiArea: '--',
  fiPersons: '--',
  fiExits: '--',
  fiStatus: '正常',
  fiStatusClass: 'normal',
  optGrid: true,
  optOverlay: false,
  optScale: true,
  optFocus: true,
  legendOpen: false,
  zoomOpen: false,
  zoomFloorLabel: 'F1',
  thumbCount: 0,
  thumbActive: 0,
  /** 楼层缩略条是否显示（>1 层） */
  thumbShow: false,
  /** V3-13：教学楼模型驱动（F1~F4 由顶栏/平面图联动切换） */
  modelDriven: false,
  /** V3-13：折展全楼同场平面按钮可用（模型驱动教学楼已加载） */
  foldedAvailable: false,
  foldedMode: false,
  foldedLoading: false,
  foldedError: '',
  foldedPlaying: false,
  foldedFrameIdx: 0,
  foldedFrameCount: 0,
  foldedTime: '0.0',
  foldedActive: 0,
  foldedEvac: 0,
  foldedAgents: 0,
  foldedFinalTime: 0,
  foldedGridLabel: ''
})

/** 小地图悬停提示（#minimap-tooltip） */
export const miniTip = reactive({ show: false, left: 0, top: 0, html: '' })
/** 放大弹窗悬停提示（#zoom-tooltip） */
export const zoomTip = reactive({ show: false, left: 0, top: 0, html: '' })

export function getPlanData(): PlanData | null {
  return currentData
}

export function setMinimapCanvas(el: HTMLCanvasElement | null): void {
  minimapCanvas = el
  minimapCtx = el ? el.getContext('2d') : null
}

export function setZoomEls(canvas: HTMLCanvasElement | null, body: HTMLElement | null): void {
  zoomCanvas = canvas
  zoomCtx = canvas ? canvas.getContext('2d') : null
  zoomBody = body
}

function refreshVoxelSize(d: PlanData): void {
  const cam = stageGetCamInfo()
  if (cam && cam.dx > 0) voxelSize = cam.dx
  else if (d.voxelSize && d.voxelSize > 0) voxelSize = d.voxelSize
}

function runtime(): MinimapRuntime | null {
  if (!currentData) return null
  return {
    data: currentData,
    view,
    options,
    floors,
    ranges: floorRanges,
    floorZ: currentFloorZ,
    hover,
    voxelSize,
    cam: stageGetCamInfo()
  }
}

/** 当前是否处于「模型驱动教学楼」模式（新引擎成功加载 teaching-building* 场景） */
function isTeachingPlan(): boolean {
  return modelPick.value === 'teaching' && teachingScenarioReady.value
}

function syncPlanUi(): void {
  const idx = floors.indexOf(currentFloorZ)
  const teaching = isTeachingPlan()
  planUi.modelDriven = teaching
  planUi.foldedAvailable = teaching
  if (teaching) {
    const mf = Math.max(1, Math.min(4, Number(modelFloor.value) || 1))
    planUi.floorLabel = 'F' + mf
    planUi.thumbCount = 4
    planUi.thumbShow = !planUi.foldedMode
    planUi.thumbActive = mf - 1
  } else {
    planUi.floorLabel = floors.length === 0 ? 'F1' : 'F' + ((idx < 0 ? 0 : idx) + 1)
    planUi.thumbCount = floors.length
    planUi.thumbShow = planUi.foldedMode ? false : floors.length > 1
    planUi.thumbActive = idx < 0 ? 0 : idx
  }
  planUi.optGrid = options.grid
  planUi.optOverlay = options.overlay
  planUi.optScale = options.scale
  planUi.optFocus = options.focus
}

// ================================================================
// 楼层检测（旧页 3783–3896）
// ================================================================
function pickDefaultFloor(): number {
  if (!currentData || floorRanges.length === 0) return floors[0] || 0
  const persons = currentData.persons || []
  const fireSources = currentData.fireSources || []
  const inRange = (z: number, r: FloorRange): boolean => z >= r.bottom && z < r.top
  let bestWithBoth = -1
  let bestWithPerson = -1
  let bestWithFire = -1
  for (const r of floorRanges) {
    const hasPerson = persons.some((p) => inRange(p[2], r))
    const hasFire = fireSources.some((f) => inRange(f.z, r))
    if (hasPerson && hasFire) {
      bestWithBoth = r.displayZ
      break
    }
    if (hasPerson && bestWithPerson < 0) bestWithPerson = r.displayZ
    if (hasFire && bestWithFire < 0) bestWithFire = r.displayZ
  }
  if (bestWithBoth >= 0) return bestWithBoth
  if (bestWithPerson >= 0) return bestWithPerson
  if (bestWithFire >= 0) return bestWithFire
  return floors[0]
}

function detectFloors(): void {
  if (!currentData) return
  const st = currentData.stride || 1
  const depth = currentData.depth || 1
  const gw = currentData.obstacle && currentData.obstacle[0] ? currentData.obstacle[0].length : Math.ceil((currentData.width || 1) / st)
  const gh =
    currentData.obstacle && currentData.obstacle[0] && currentData.obstacle[0][0]
      ? currentData.obstacle[0][0].length
      : Math.ceil((currentData.height || 1) / st)
  const slabs: number[] = []
  floorRanges = []
  floors = []

  // 1) 收集楼板 slabZ（最前面补 0 作为地面）
  if (currentData.floorSlabs && currentData.floorSlabs.length > 0) {
    for (const z of currentData.floorSlabs) slabs.push(Number(z) | 0)
    if (slabs.length === 0 || slabs[0] > 0) slabs.unshift(0)
  } else {
    for (let z = 0; z < depth; z++) {
      let wallCount = 0
      if (currentData.obstacle && currentData.obstacle[z]) {
        for (let x = 0; x < gw; x++)
          for (let y = 0; y < gh; y++) if (currentData.obstacle[z][x]?.[y] === 1) wallCount++
      }
      if (wallCount > gw * gh * 0.4) slabs.push(z)
    }
  }
  slabs.sort((a, b) => a - b)

  // 1.5) 兜底：floorSlabs 为空时按层高（默认 3m）等分
  if (slabs.length === 0) {
    const layerHeight = Math.max(1, Math.round(3.0 / voxelSize))
    const n = Math.max(1, Math.ceil(depth / layerHeight))
    for (let i = 0; i < n; i++) slabs.push(i * layerHeight)
  }

  // 2) 每层范围 [slabZ, nextSlabZ)；displayZ 从 slabZ+1 开始找（跳过楼板层本身）
  for (let i = 0; i < slabs.length; i++) {
    const slabZ = slabs[i]
    const nextSlab = i + 1 < slabs.length ? slabs[i + 1] : depth
    const bottom = slabZ
    const top = Math.max(bottom + 1, Math.min(depth, nextSlab))
    if (bottom >= depth) break
    const floorThickness = top - bottom
    if (floorThickness <= 1) {
      floorRanges.push({ slabZ, displayZ: bottom, bottom, top })
      floors.push(bottom)
      continue
    }
    let displayZ = Math.min(depth - 1, bottom + 1)
    let found = false
    for (let z = bottom + 1; z < top; z++) {
      let has = false
      if (currentData.obstacle && currentData.obstacle[z]) {
        scan: for (let x = 0; x < gw; x++)
          for (let y = 0; y < gh; y++) {
            if (currentData.obstacle[z][x]?.[y] === 1) {
              has = true
              break scan
            }
          }
      }
      if (!has && currentData.inside && currentData.inside[z]) {
        scan2: for (let x = 0; x < gw; x++)
          for (let y = 0; y < gh; y++) {
            if (currentData.inside[z][x]?.[y] === 1) {
              has = true
              break scan2
            }
          }
      }
      if (has) {
        displayZ = z
        found = true
        break
      }
    }
    if (!found) displayZ = Math.min(depth - 1, bottom + Math.max(1, Math.floor((top - bottom) / 2)))
    floorRanges.push({ slabZ, displayZ, bottom, top })
    floors.push(displayZ)
  }

  // 3) 兜底：整栋虚拟一层
  if (floors.length === 0) {
    const r = { slabZ: -1, displayZ: Math.max(0, Math.floor(depth / 2)), bottom: 0, top: depth }
    floorRanges.push(r)
    floors.push(r.displayZ)
  }

  // 4) 初始或修正 currentFloorZ —— 优先选「有人员/火源的楼层」
  const prevFloor = currentFloorZ
  const preferredFloor = pickDefaultFloor()
  if (prevFloor < 0) {
    currentFloorZ = preferredFloor
  } else if (floors.indexOf(prevFloor) < 0) {
    let best = floors[0]
    let bd = Math.abs(prevFloor - best)
    for (const fz of floors) {
      const d = Math.abs(prevFloor - fz)
      if (d < bd) {
        bd = d
        best = fz
      }
    }
    currentFloorZ = best
  }
  syncPlanUi()
  void nextTick(() => drawThumbStrip())
}

// ================================================================
// 画布尺寸 / 自适应（旧页 2261–2315）
// ================================================================
function fitViewToDims(w: number, h: number): void {
  if (!minimapCanvas || !w || !h) return
  const W = minimapCanvas.width
  const H = minimapCanvas.height
  const margin = 24
  const cell = Math.min(W / w, H / h)
  const sx = (W - margin * 2) / (w * cell)
  const sy = (H - margin * 2) / (h * cell)
  view.scale = Math.max(0.1, Math.min(sx, sy))
  view.offsetX = (W - w * cell * view.scale) / 2
  view.offsetY = (H - h * cell * view.scale) / 2
}

function fitMinimapToContent(): void {
  if (!currentData || !currentData.width) return
  fitViewToDims(currentData.width, currentData.height || 1)
}

function resizePlanViewCanvas(doFit: boolean): boolean {
  if (!minimapCanvas) return false
  const container = minimapCanvas.parentElement
  if (!container) return false
  const availH = container.clientHeight - minimapCanvas.offsetTop
  const cssW = Math.max(120, Math.floor(container.clientWidth - 12))
  const cssH = Math.max(120, Math.floor(availH - 6))
  if (cssW === lastSize.w && cssH === lastSize.h) return false
  const dpr = Math.min(window.devicePixelRatio || 1, 2)
  minimapCanvas.width = Math.max(200, Math.floor(cssW * dpr))
  minimapCanvas.height = Math.max(200, Math.floor(cssH * dpr))
  lastSize.w = cssW
  lastSize.h = cssH
  if (doFit) fitMinimapToContent()
  return true
}

function ensurePlanViewReady(d: PlanData | null): void {
  if (!minimapCanvas || !d || !d.width) return
  const sizeChanged = resizePlanViewCanvas(false)
  const dimsChanged = lastSize.gridW !== d.width || lastSize.gridH !== d.height
  if (!minimapReady || dimsChanged || sizeChanged) {
    fitMinimapToContent()
    minimapReady = true
    lastSize.gridW = d.width
    lastSize.gridH = d.height || 0
  }
}

// ================================================================
// V3-13：折展全楼同场平面（静态网格 + 逐秒轨迹回放）
// ================================================================
function buildFoldedObstacle(d: FoldedResp): number[][][] {
  const nx = d.nx || 0
  const ny = d.ny || 0
  const layer: number[][] = []
  for (let x = 0; x < nx; x++) layer.push(new Array<number>(ny).fill(0))
  const rows = d.obstacles || []
  for (let y = 0; y < ny; y++) {
    const row = rows[y] || ''
    for (let x = 0; x < nx; x++) layer[x][y] = row.charAt(x) === '1' ? 1 : 0
  }
  return [layer]
}

function foldedRuntime(): MinimapRuntime | null {
  if (!foldedResp || !foldedObstacle || !foldedResp.frames) return null
  const f = foldedResp.frames[foldedFrameIdx]
  if (!f) return null
  const persons: number[][] = []
  const personFloors: number[] = []
  for (const a of f.agents) {
    if (!a || a.length < 4) continue
    if (a[2] !== 0) continue
    persons.push([a[0], a[1], 0])
    personFloors.push(a[3])
  }
  const data: PlanData = {
    width: foldedResp.nx || 59,
    height: foldedResp.ny || 124,
    depth: 1,
    stride: 1,
    step: f.step,
    voxelSize: foldedResp.cellSizeM || 0.5,
    obstacle: foldedObstacle,
    exits: (foldedResp.exits || []).map((e) => ({ id: e.id, x: e.x, y: e.y, z: e.z || 0 })),
    persons,
    fireSources: [],
    floorSlabs: [0]
  }
  return {
    data,
    view,
    options,
    floors: [0],
    ranges: [{ slabZ: -1, displayZ: 0, bottom: 0, top: 1 }],
    floorZ: 0,
    hover,
    voxelSize: foldedResp.cellSizeM || 0.5,
    cam: null,
    folded: {
      floors: foldedResp.floors || [],
      stairWells: foldedResp.stairWells || [],
      personFloors,
      personColors: FOLDED_FLOOR_COLORS
    }
  }
}

function updateFoldedUi(): void {
  const d = foldedResp
  if (!d || !d.frames || !d.frames.length) return
  const f = d.frames[foldedFrameIdx]
  if (!f) return
  planUi.foldedFrameIdx = foldedFrameIdx
  planUi.foldedFrameCount = d.frames.length
  planUi.foldedTime = Number(f.t || 0).toFixed(1)
  planUi.foldedActive = f.active || 0
  planUi.foldedEvac = f.evacuated || 0
  planUi.foldedAgents = d.agents || 0
  planUi.foldedFinalTime = d.finalTime || 0
  planUi.foldedGridLabel = d.gridLabel || ''
  if (planUi.foldedMode) {
    planUi.floorLabel = 'F1~F4'
    planUi.fiFloor = 'F1~F4 折展'
    planUi.fiArea = String(Math.round((d.nx || 0) * (d.ny || 0) * (d.cellSizeM || 0.5) * (d.cellSizeM || 0.5)))
    planUi.fiPersons = String(f.active || 0)
    planUi.fiExits = String((d.exits || []).length)
    planUi.fiStatus = `撤离 ${f.evacuated || 0}/${d.agents || 0}`
    planUi.fiStatusClass = 'normal'
  }
}

function stopFoldedPlay(): void {
  if (foldedTimer != null) {
    clearInterval(foldedTimer)
    foldedTimer = null
  }
  planUi.foldedPlaying = false
}

function startFoldedPlay(): void {
  const d = foldedResp
  if (!planUi.foldedMode || !d || !d.frames || d.frames.length === 0) return
  if (foldedFrameIdx >= d.frames.length - 1) foldedFrameIdx = 0
  stopFoldedPlay()
  planUi.foldedPlaying = true
  updateFoldedUi()
  drawMinimapNow()
  foldedTimer = window.setInterval(() => {
    if (!planUi.foldedMode || !foldedResp || !foldedResp.frames) {
      stopFoldedPlay()
      return
    }
    const frames = foldedResp.frames
    if (foldedFrameIdx >= frames.length - 1) {
      stopFoldedPlay()
      return
    }
    foldedFrameIdx++
    updateFoldedUi()
    drawMinimapNow()
    if (foldedFrameIdx >= frames.length - 1) stopFoldedPlay()
  }, 80)
}

function fitFoldedToContent(): void {
  if (!minimapCanvas || !foldedResp) return
  resizePlanViewCanvas(false)
  fitViewToDims(foldedResp.nx || 59, foldedResp.ny || 124)
}

function enterFoldedMode(): void {
  if (!minimapCanvas || !foldedResp) return
  planUi.foldedMode = true
  fitFoldedToContent()
  minimapReady = true
  lastSize.gridW = foldedResp.nx || 0
  lastSize.gridH = foldedResp.ny || 0
  syncPlanUi()
  updateFoldedUi()
  drawMinimapNow()
  void nextTick(() => drawThumbStrip())
  startFoldedPlay()
}

function exitFoldedMode(): void {
  stopFoldedPlay()
  planUi.foldedMode = false
  if (minimapCanvas) {
    resizePlanViewCanvas(false)
    if (currentData && currentData.width) {
      fitMinimapToContent()
      minimapReady = true
      lastSize.gridW = currentData.width
      lastSize.gridH = currentData.height || 0
    }
  }
  syncPlanUi()
  if (currentData) updateFloorInfo(currentData)
  if (minimapCtx && minimapCanvas && currentData) drawMinimapNow()
  void nextTick(() => drawThumbStrip())
  if (planUi.zoomOpen) zoomRequestRedraw()
}

/** 平面图「🧬 全楼同场」按钮：加载并进入/退出折展全楼同场平面回放 */
export async function toggleFoldedPlan(): Promise<void> {
  if (planUi.foldedMode) {
    exitFoldedMode()
    return
  }
  if (planUi.foldedLoading) return
  if (!isTeachingPlan()) {
    addLog('⚠️ 全楼同场平面需先切到 Blender 教学楼（新引擎模型驱动）', 'warn')
    return
  }
  if (foldedResp) {
    enterFoldedMode()
    return
  }
  planUi.foldedLoading = true
  planUi.foldedError = ''
  try {
    const d = await getJson<FoldedResp>('/buildingAllPlan?base=teaching-building', 60000)
    if (!d || !d.ok || !Array.isArray(d.frames) || d.frames.length === 0) {
      throw new Error((d && d.error) || '无折展平面数据')
    }
    foldedResp = d
    foldedFrameIdx = 0
    foldedObstacle = buildFoldedObstacle(d)
    enterFoldedMode()
    addLog(
      `🧬 平面图：已加载折展全楼同场（${d.gridLabel || ''}，${d.frames.length} 帧，${d.agents || 0} 人同场）并开始回放`,
      'info'
    )
  } catch (e) {
    planUi.foldedError = '折展全楼平面加载失败：' + (e instanceof Error ? e.message : String(e))
    addLog('❌ ' + planUi.foldedError, 'error')
  } finally {
    planUi.foldedLoading = false
  }
}

export function foldedTogglePlay(): void {
  if (!planUi.foldedMode || !foldedResp) return
  if (planUi.foldedPlaying) stopFoldedPlay()
  else startFoldedPlay()
}

export function foldedSeek(idx: number): void {
  if (!foldedResp || !foldedResp.frames || !foldedResp.frames.length) return
  stopFoldedPlay()
  foldedFrameIdx = Math.max(0, Math.min(foldedResp.frames.length - 1, Math.round(idx)))
  updateFoldedUi()
  if (planUi.foldedMode) drawMinimapNow()
}

// ================================================================
// 绘制入口
// ================================================================
export function drawMinimapNow(): void {
  if (!minimapCtx || !minimapCanvas || !currentData) return
  const cur = currentData
  const depth = cur.depth || 1
  const stepNow = cur.step ?? -1
  if (floors.length === 0 || lastDetectStep !== stepNow) {
    lastDetectStep = stepNow
    detectFloors()
  }
  if (planUi.foldedMode && foldedResp && foldedObstacle) {
    const frt = foldedRuntime()
    if (frt) drawMinimapCanvas(minimapCtx, minimapCanvas, frt)
    return
  }
  const rt = runtime()
  if (!rt) return
  if (!(currentFloorZ >= 0 && currentFloorZ < depth)) currentFloorZ = Math.min(currentFloorZ < 0 ? 0 : currentFloorZ, depth - 1)
  rt.floorZ = currentFloorZ
  drawMinimapCanvas(minimapCtx, minimapCanvas, rt)
}

function thumbCanvases(): HTMLCanvasElement[] {
  const strip = document.getElementById('floor-thumb-strip')
  if (!strip) return []
  return Array.from(strip.querySelectorAll('canvas'))
}

export function drawThumbStrip(): void {
  const canvases = thumbCanvases()
  if (!canvases.length || !currentData) return
  if (planUi.foldedMode) return
  if (isTeachingPlan()) {
    const activeIdx = Math.max(0, Math.min(4, Number(modelFloor.value) || 1)) - 1
    for (let i = 0; i < 4 && i < canvases.length; i++) {
      const cvs = canvases[i]
      const ctx = cvs.getContext('2d')
      if (!ctx) continue
      ctx.fillStyle = '#05060a'
      ctx.fillRect(0, 0, cvs.width, cvs.height)
      const data = teachingCache[i] || (i === activeIdx ? currentData : null)
      if (data) {
        drawFloorLayer(
          ctx,
          cvs,
          0,
          { walls: true, smoke: false, fire: false, exits: true, sources: true, persons: false, dim: i === activeIdx ? 1.0 : 0.65, range: null },
          data
        )
      } else {
        ctx.strokeStyle = 'rgba(110,140,190,0.35)'
        ctx.lineWidth = 1
        for (let g = 10; g < 60; g += 10) {
          ctx.beginPath(); ctx.moveTo(g, 8); ctx.lineTo(g, 52); ctx.stroke()
          ctx.beginPath(); ctx.moveTo(8, g); ctx.lineTo(52, g); ctx.stroke()
        }
        ctx.fillStyle = '#8fb8e8'
        ctx.font = 'bold 16px sans-serif'
        ctx.textAlign = 'center'
        ctx.textBaseline = 'middle'
        ctx.fillText('F' + (i + 1), 30, 26)
        ctx.font = '9px sans-serif'
        ctx.fillStyle = '#6b8bb0'
        ctx.fillText('点击加载', 30, 43)
      }
    }
    return
  }
  const depth = currentData.depth || 1
  for (let i = 0; i < canvases.length && i < floors.length; i++) {
    const cvs = canvases[i]
    const ctx = cvs.getContext('2d')
    if (!ctx) continue
    ctx.fillStyle = '#000'
    ctx.fillRect(0, 0, cvs.width, cvs.height)
    const isCurrent = floors.indexOf(currentFloorZ) === i
    const r = rangeOfDisplayZ(floorRanges, floors[i]) || fallbackRangeForZ(floors[i], depth, voxelSize)
    drawFloorLayer(
      ctx,
      cvs,
      floors[i],
      { walls: true, smoke: false, fire: false, exits: true, sources: true, persons: false, dim: isCurrent ? 1.0 : 0.5, range: r },
      currentData
    )
  }
}

function hasFireOnFloor(z: number): boolean {
  const fire = currentData?.fire
  if (!fire || !fire[z]) return false
  const layer = fire[z]
  for (let x = 0; x < layer.length; x++) {
    const row = layer[x]
    if (!row) continue
    for (let y = 0; y < row.length; y++) if (row[y] > 500) return true
  }
  return false
}

function hasSmokeOnFloor(z: number): boolean {
  const smoke = currentData?.smoke
  if (!smoke || !smoke[z]) return false
  const layer = smoke[z]
  for (let x = 0; x < layer.length; x++) {
    const row = layer[x]
    if (!row) continue
    for (let y = 0; y < row.length; y++) if (row[y] > 0.3) return true
  }
  return false
}

/** 楼层信息条（旧页 updateFloorInfo） */
export function updateFloorInfo(d: PlanData | null = currentData): void {
  if (!currentData || !d) return
  if (planUi.foldedMode) return
  const cur = currentData
  const teaching = isTeachingPlan()
  const idx = floors.indexOf(currentFloorZ)
  const floorNum = idx >= 0 ? idx + 1 : 1
  planUi.fiFloor = teaching ? `F${Math.max(1, Math.min(4, Number(modelFloor.value) || 1))} 层` : `F${floorNum} 层`
  const area = (cur.width || 0) * (cur.height || 0) * voxelSize * voxelSize
  planUi.fiArea = area.toFixed(0)
  const nextFloorZ = idx >= 0 && idx + 1 < floors.length ? floors[idx + 1] : currentFloorZ + 17
  const persons = d.persons || cur.persons || []
  const personsOnFloor = teaching
    ? persons.length
    : persons.filter((p) => {
        const z = p[2]
        return z >= currentFloorZ && z < nextFloorZ
      }).length
  planUi.fiPersons = String(personsOnFloor)
  const exits = cur.exits || []
  // 模型驱动场景中同一出口由多个门格组成（如 F1 的 4 个外门各 3 格）；/state 出口项用 exitId 标识同一出口
  const uniqueExits = teaching
    ? new Set(
        exits.map((e) => {
          const x = e as { exitId?: string; label?: string }
          return x.exitId || x.label || `${e.x},${e.y}`
        })
      ).size
    : exits.filter((e) => e.z === currentFloorZ).length
  planUi.fiExits = String(uniqueExits)
  let status = '正常'
  let statusClass = 'normal'
  if (hasFireOnFloor(currentFloorZ)) {
    status = '火灾'
    statusClass = 'fire'
  } else if (hasSmokeOnFloor(currentFloorZ)) {
    status = '烟雾'
    statusClass = 'smoke'
  }
  planUi.fiStatus = status
  planUi.fiStatusClass = statusClass
  syncPlanUi()
}

/** 每次 /state 到达时调用（App onState） */
export function planOnState(d: PlanData | null): void {
  if (!d || !d.width) return
  currentData = d
  refreshVoxelSize(d)
  if (isTeachingPlan()) {
    const lf = teachingLoadedFloor.value > 0 ? teachingLoadedFloor.value : (Number(modelFloor.value) || 1)
    if (lf >= 1 && lf <= 4) teachingCache[lf - 1] = d
  }
  if (planUi.foldedMode) {
    void nextTick(() => drawThumbStrip())
    return
  }
  ensurePlanViewReady(d)
  drawMinimapNow()
  void nextTick(() => drawThumbStrip())
  updateFloorInfo(d)
  if (planUi.zoomOpen) zoomRequestRedraw()
}

/** 切到平面图页签时调用（旧页 rpShow('plan') → ensurePlanViewReady + drawMinimap） */
export function planOnShow(): void {
  if (!currentData) return
  if (planUi.foldedMode) {
    fitFoldedToContent()
    drawMinimapNow()
    return
  }
  refreshVoxelSize(currentData)
  ensurePlanViewReady(currentData)
  drawMinimapNow()
  void nextTick(() => drawThumbStrip())
  updateFloorInfo(currentData)
}

// ================================================================
// 楼层切换 / 工具栏
// ================================================================
function requestTeachingFloor(target: number): void {
  const f = Math.max(1, Math.min(4, Math.round(target)))
  if (f === (Number(modelFloor.value) || 1)) return
  switchTeachingFloor(f)
  syncPlanUi()
  if (currentData) updateFloorInfo(currentData)
  if (planUi.zoomOpen) {
    updateZoomFloorLabel()
  }
  drawMinimapNow()
  void nextTick(() => drawThumbStrip())
}

export function floorStep(delta: number): void {
  if (isTeachingPlan()) {
    requestTeachingFloor((Number(modelFloor.value) || 1) + delta)
    return
  }
  if (floors.length === 0) return
  let idx = floors.indexOf(currentFloorZ)
  if (idx < 0) idx = 0
  if (delta > 0) {
    if (idx >= floors.length - 1) return
    currentFloorZ = floors[idx + 1]
    addLog(`🗺️ 切换到楼层 F${idx + 2} (z=${currentFloorZ})`, 'info')
  } else {
    if (idx <= 0) return
    currentFloorZ = floors[idx - 1]
    addLog(`🗺️ 切换到楼层 F${idx} (z=${currentFloorZ})`, 'info')
  }
  syncPlanUi()
  void nextTick(() => drawThumbStrip())
  updateFloorInfo(currentData)
  syncZoomFloor(currentFloorZ)
  drawMinimapNow()
}

export function selectFloorIndex(i: number): void {
  if (isTeachingPlan()) {
    requestTeachingFloor(i + 1)
    return
  }
  if (i < 0 || i >= floors.length) return
  currentFloorZ = floors[i]
  addLog(`🗺️ 跳转楼层 F${i + 1} (z=${currentFloorZ})`, 'info')
  syncPlanUi()
  void nextTick(() => drawThumbStrip())
  updateFloorInfo(currentData)
  syncZoomFloor(currentFloorZ)
  drawMinimapNow()
}

export function toggleOption(key: keyof PlanOptions): void {
  options[key] = !options[key]
  syncPlanUi()
  if (key === 'focus') addLog(options.focus ? '🎯 点击地图定位已开启' : '点击定位已关闭', 'info')
  drawMinimapNow()
  if (planUi.zoomOpen) zoomRequestRedraw()
}

export function toggleLegend(): void {
  planUi.legendOpen = !planUi.legendOpen
}

export function fitView(): void {
  if (planUi.foldedMode && foldedResp) {
    fitFoldedToContent()
  } else {
    resizePlanViewCanvas(false)
    fitMinimapToContent()
  }
  addLog('🗺️ 平面图已自动适配视图', 'info')
  drawMinimapNow()
}

/** 房间监控（旧页默认停用：只提示） */
export function toggleMonitorMode(): void {
  if (!MONITOR_ENABLED) {
    addLog('房间监控功能已停用', 'warn')
    return
  }
}

// ================================================================
// 小地图交互（旧页 4948–5061）
// ================================================================
let panning = false
let panLastX = 0
let panLastY = 0

function canvasPos(e: MouseEvent): { mx: number; my: number; rect: DOMRect } | null {
  if (!minimapCanvas) return null
  const rect = minimapCanvas.getBoundingClientRect()
  const mx = (e.clientX - rect.left) * (minimapCanvas.width / rect.width)
  const my = (e.clientY - rect.top) * (minimapCanvas.height / rect.height)
  return { mx, my, rect }
}

function screenToVoxel(sx: number, sy: number, cellW: number, cellH: number): { x: number; y: number } {
  const vx = Math.floor((sx - view.offsetX) / (cellW * view.scale))
  const vy = Math.floor((sy - view.offsetY) / (cellH * view.scale))
  return { x: vx, y: vy }
}

export function minimapWheel(e: WheelEvent): void {
  if (!minimapCanvas) return
  e.preventDefault()
  const p = canvasPos(e)
  if (!p) return
  const oldScale = view.scale
  const factor = e.deltaY < 0 ? 1.15 : 0.87
  let ns = oldScale * factor
  ns = Math.max(0.5, Math.min(8, ns))
  view.offsetX = p.mx - (p.mx - view.offsetX) * (ns / oldScale)
  view.offsetY = p.my - (p.my - view.offsetY) * (ns / oldScale)
  view.scale = ns
  drawMinimapNow()
}

export function minimapMouseDown(e: MouseEvent): void {
  if (e.button === 2 && minimapCanvas) {
    e.preventDefault()
    panning = true
    panLastX = e.clientX
    panLastY = e.clientY
    minimapCanvas.classList.add('dragging')
  }
}

export function minimapDocMouseMove(e: MouseEvent): void {
  if (!panning || !minimapCanvas) return
  const rect = minimapCanvas.getBoundingClientRect()
  const dx_ = (e.clientX - panLastX) * (minimapCanvas.width / rect.width)
  const dy_ = (e.clientY - panLastY) * (minimapCanvas.height / rect.height)
  view.offsetX += dx_
  view.offsetY += dy_
  panLastX = e.clientX
  panLastY = e.clientY
  drawMinimapNow()
}

export function minimapDocMouseUp(): void {
  if (panning && minimapCanvas) {
    panning = false
    minimapCanvas.classList.remove('dragging')
  }
}

export function minimapClick(e: MouseEvent): void {
  if (!minimapCanvas || !currentData) return
  if (planUi.foldedMode) return
  const p = canvasPos(e)
  if (!p) return
  const w = currentData.width || 1
  const h = currentData.height || 1
  const cellW = Math.min(minimapCanvas.width / w, minimapCanvas.height / h)
  const cellH = cellW
  const v = screenToVoxel(p.mx, p.my, cellW, cellH)
  v.x = Math.max(0, Math.min(w - 1, v.x))
  v.y = Math.max(0, Math.min(h - 1, v.y))
  if (!options.focus) return
  stageFocusVoxel(v.x, v.y, currentFloorZ)
}

export function minimapHover(e: MouseEvent): void {
  if (!minimapCanvas || !currentData) return
  const p = canvasPos(e)
  if (!p) return
  const w = planUi.foldedMode && foldedResp ? (foldedResp.nx || 59) : (currentData.width || 1)
  const h = planUi.foldedMode && foldedResp ? (foldedResp.ny || 124) : (currentData.height || 1)
  const cellW = Math.min(minimapCanvas.width / w, minimapCanvas.height / h)
  const cellH = cellW
  const v = screenToVoxel(p.mx, p.my, cellW, cellH)
  if (planUi.foldedMode && foldedResp) {
    if (v.x >= 0 && v.x < w && v.y >= 0 && v.y < h) {
      const row = (foldedResp.obstacles || [])[v.y] || ''
      const wall = row.charAt(v.x) === '1'
      const band = (foldedResp.floors || []).find((b) => v.y >= b.y0 && v.y < b.y1)
      const fl = band ? band.floor : 1
      const inStair = (foldedResp.stairWells || []).some(
        (s) => v.x >= s.x && v.x < s.x + s.w && v.y >= s.y && v.y < s.y + s.h
      )
      const type = wall ? '墙体' : inStair ? '楼梯井' : '可通行'
      hover = { x: v.x, y: v.y }
      miniTip.show = true
      miniTip.left = e.clientX - p.rect.left + 12
      miniTip.top = e.clientY - p.rect.top + 12
      miniTip.html = `折展(${v.x},${v.y}) · F${fl} · ${type}`
      drawMinimapNow()
      return
    }
    hover = null
    miniTip.show = false
    drawMinimapNow()
    return
  }
  if (v.x >= 0 && v.x < w && v.y >= 0 && v.y < h) {
    const zSlice = currentFloorZ
    const obs = currentData.obstacle?.[zSlice]?.[v.x]?.[v.y]
    const temp = currentData.fire?.[zSlice]?.[v.x]?.[v.y] || 293.15
    const smoke = currentData.smoke?.[zSlice]?.[v.x]?.[v.y] || 0
    const inside = currentData.inside?.[zSlice]?.[v.x]?.[v.y]
    let type = '空地'
    if (obs === 1) type = '墙体'
    else if (inside === 1) type = '室内'
    hover = { x: v.x, y: v.y, z: zSlice, type } as unknown as { x: number; y: number }
    miniTip.show = true
    miniTip.left = e.clientX - p.rect.left + 12
    miniTip.top = e.clientY - p.rect.top + 12
    miniTip.html = `体素(${v.x},${v.y},z${zSlice})<br>${type}<br>温度:${temp.toFixed(0)}K 烟雾:${smoke.toFixed(2)}`
  } else {
    hover = null
    miniTip.show = false
  }
  drawMinimapNow()
}

export function minimapLeave(): void {
  hover = null
  miniTip.show = false
  drawMinimapNow()
}

// ================================================================
// 放大弹窗（旧页 4515–4944）
// ================================================================
function zoomScreenToVoxel(sx: number, sy: number): { x: number; y: number } {
  if (!zoomCanvas || !currentData) return { x: -1, y: -1 }
  const w = currentData.width || 1
  const h = currentData.height || 1
  const cell = Math.min(zoomCanvas.width / w, zoomCanvas.height / h)
  const vx = Math.floor((sx - zoomView.offsetX) / (cell * zoomView.scale))
  const vy = Math.floor((sy - zoomView.offsetY) / (cell * zoomView.scale))
  return { x: vx, y: vy }
}

function updateZoomFloorLabel(): void {
  if (isTeachingPlan()) {
    zoomFloorZ = 0
    planUi.zoomFloorLabel = 'F' + Math.max(1, Math.min(4, Number(modelFloor.value) || 1))
    return
  }
  let idx = floors.indexOf(zoomFloorZ)
  if (idx < 0 && floors.length > 0) {
    let bestIdx = 0
    let bd = Math.abs(zoomFloorZ - floors[0])
    for (let i = 1; i < floors.length; i++) {
      const d = Math.abs(zoomFloorZ - floors[i])
      if (d < bd) {
        bd = d
        bestIdx = i
      }
    }
    zoomFloorZ = floors[bestIdx]
    idx = bestIdx
  }
  planUi.zoomFloorLabel = 'F' + (idx >= 0 ? idx + 1 : zoomFloorZ + 1)
}

export function fitZoomToContent(): void {
  if (!zoomCtx || !zoomCanvas || !currentData) return
  const W = zoomCanvas.width
  const H = zoomCanvas.height
  const w = currentData.width || 1
  const h = currentData.height || 1
  const cell = Math.min(W / w, H / h)
  zoomView.scale = 1.0
  zoomView.offsetX = (W - w * cell) / 2
  zoomView.offsetY = (H - h * cell) / 2
}

export function drawZoomNow(): void {
  if (!zoomCtx || !zoomCanvas || !currentData) return
  const rt = runtime()
  if (!rt) return
  drawZoomCanvas(zoomCtx, zoomCanvas, rt, zoomFloorZ, zoomView, zoomHover)
}

function zoomRequestRedraw(): void {
  if (zoomRedrawPending) return
  zoomRedrawPending = true
  requestAnimationFrame(() => {
    zoomRedrawPending = false
    drawZoomNow()
  })
}

export function openZoomModal(): void {
  if (!currentData) {
    addLog('暂无数据，无法放大', 'error')
    return
  }
  if (planUi.foldedMode) {
    addLog('请先返回楼层平面（退出全楼同场），再使用放大查看', 'warn')
    return
  }
  planUi.zoomOpen = true
  if (floors.length > 0) {
    let best = floors[0]
    let bd = Math.abs(currentFloorZ - best)
    for (const fz of floors) {
      const d = Math.abs(currentFloorZ - fz)
      if (d < bd) {
        bd = d
        best = fz
      }
    }
    zoomFloorZ = best
  } else {
    zoomFloorZ = currentFloorZ
  }
  updateZoomFloorLabel()
  setTimeout(() => {
    if (!zoomCanvas || !zoomBody || !currentData) return
    const bodyW = Math.max(300, zoomBody.clientWidth - 48)
    const bodyH = Math.max(200, zoomBody.clientHeight - 48)
    const w = currentData.width || 1
    const h = currentData.height || 1
    const cell = Math.max(2, Math.min(bodyW / w, bodyH / h))
    zoomCanvas.width = Math.max(300, Math.floor(w * cell))
    zoomCanvas.height = Math.max(200, Math.floor(h * cell))
    zoomCanvas.style.width = ''
    zoomCanvas.style.height = ''
    zoomView.scale = 1.0
    zoomView.offsetX = 0
    zoomView.offsetY = 0
    drawZoomNow()
  }, 100)
}

export function closeZoomModal(): void {
  planUi.zoomOpen = false
  zoomTip.show = false
  zoomHover = null
  const ae = document.activeElement as HTMLElement | null
  ae?.blur?.()
}

/** 主图切楼层时同步放大弹窗（旧页 window.__syncZoomFloor） */
function syncZoomFloor(z: number): void {
  zoomFloorZ = z
  updateZoomFloorLabel()
  if (planUi.zoomOpen) drawZoomNow()
}

export function zoomStepFloor(delta: number): void {
  if (isTeachingPlan()) {
    const cur = Number(modelFloor.value) || 1
    const next = ((cur - 1 + delta + 4) % 4) + 1
    switchTeachingFloor(next)
    updateZoomFloorLabel()
    if (currentData) updateFloorInfo(currentData)
    return
  }
  if (floors.length === 0) return
  let idx = floors.indexOf(zoomFloorZ)
  if (idx < 0) {
    let bestIdx = 0
    let bd = Math.abs(zoomFloorZ - floors[0])
    for (let i = 1; i < floors.length; i++) {
      const d = Math.abs(zoomFloorZ - floors[i])
      if (d < bd) {
        bd = d
        bestIdx = i
      }
    }
    idx = bestIdx
  }
  zoomFloorZ = delta > 0 ? floors[(idx + 1) % floors.length] : floors[(idx - 1 + floors.length) % floors.length]
  updateZoomFloorLabel()
  drawZoomNow()
}

export function zoomFit(): void {
  fitZoomToContent()
  drawZoomNow()
}

function zoomCanvasPos(e: MouseEvent): { mx: number; my: number; rect: DOMRect } | null {
  if (!zoomCanvas) return null
  const rect = zoomCanvas.getBoundingClientRect()
  const mx = (e.clientX - rect.left) * (zoomCanvas.width / rect.width)
  const my = (e.clientY - rect.top) * (zoomCanvas.height / rect.height)
  return { mx, my, rect }
}

export function zoomWheel(e: WheelEvent): void {
  if (!zoomCanvas) return
  e.preventDefault()
  const p = zoomCanvasPos(e)
  if (!p) return
  const oldScale = zoomView.scale
  const factor = e.deltaY < 0 ? 1.15 : 0.87
  let ns = oldScale * factor
  ns = Math.max(0.3, Math.min(5.0, ns))
  zoomView.offsetX = p.mx - (p.mx - zoomView.offsetX) * (ns / oldScale)
  zoomView.offsetY = p.my - (p.my - zoomView.offsetY) * (ns / oldScale)
  zoomView.scale = ns
  zoomRequestRedraw()
}

// 放大弹窗拖动状态（旧页 4504–4506：双击前判断是否拖动过）
const zoomDrag = { panning: false, lastX: 0, lastY: 0, downX: 0, downY: 0, dragged: false }

export function zoomMouseDown(e: MouseEvent): void {
  if (!zoomCanvas) return
  if (e.button === 0 || e.button === 2) {
    e.preventDefault()
    zoomDrag.panning = true
    zoomDrag.dragged = false
    zoomDrag.downX = e.clientX
    zoomDrag.downY = e.clientY
    zoomDrag.lastX = e.clientX
    zoomDrag.lastY = e.clientY
    zoomCanvas.classList.add('dragging')
  }
}

export function zoomDocMouseMove(e: MouseEvent): void {
  if (!zoomDrag.panning || !zoomCanvas) return
  const totalDx = e.clientX - zoomDrag.downX
  const totalDy = e.clientY - zoomDrag.downY
  if (!zoomDrag.dragged && Math.sqrt(totalDx * totalDx + totalDy * totalDy) > 5) zoomDrag.dragged = true
  const rect = zoomCanvas.getBoundingClientRect()
  const dx_ = (e.clientX - zoomDrag.lastX) * (zoomCanvas.width / rect.width)
  const dy_ = (e.clientY - zoomDrag.lastY) * (zoomCanvas.height / rect.height)
  zoomView.offsetX += dx_
  zoomView.offsetY += dy_
  zoomDrag.lastX = e.clientX
  zoomDrag.lastY = e.clientY
  zoomRequestRedraw()
}

export function zoomDocMouseUp(): void {
  if (zoomDrag.panning && zoomCanvas) {
    zoomDrag.panning = false
    zoomCanvas.classList.remove('dragging')
  }
}

/** 双击定位 3D 视图：同步选中楼层 → 主视图聚焦 */
export function zoomDblClick(e: MouseEvent): void {
  if (!currentData || !zoomCanvas) return
  if (zoomDrag.dragged) return
  const p = zoomCanvasPos(e)
  if (!p) return
  const w = currentData.width || 1
  const h = currentData.height || 1
  const v = zoomScreenToVoxel(p.mx, p.my)
  if (v.x >= 0 && v.x < w && v.y >= 0 && v.y < h) {
    currentFloorZ = zoomFloorZ
    syncPlanUi()
    void nextTick(() => drawThumbStrip())
    updateFloorInfo(currentData)
    stageFocusVoxel(v.x, v.y, currentFloorZ)
    drawMinimapNow()
  }
}

export function zoomHoverMove(e: MouseEvent): void {
  if (!currentData || !zoomCanvas) return
  const p = zoomCanvasPos(e)
  if (!p) return
  const w = currentData.width || 1
  const h = currentData.height || 1
  const v = zoomScreenToVoxel(p.mx, p.my)
  if (v.x >= 0 && v.x < w && v.y >= 0 && v.y < h) {
    const obs = currentData.obstacle?.[zoomFloorZ]?.[v.x]?.[v.y]
    const temp = currentData.fire?.[zoomFloorZ]?.[v.x]?.[v.y] || 293.15
    const smoke = currentData.smoke?.[zoomFloorZ]?.[v.x]?.[v.y] || 0
    const inside = currentData.inside?.[zoomFloorZ]?.[v.x]?.[v.y]
    let type = '空地'
    if (obs === 1) type = '墙体'
    else if (inside === 1) type = '室内'
    zoomHover = { x: v.x, y: v.y }
    const fi = floors.indexOf(zoomFloorZ) >= 0 ? floors.indexOf(zoomFloorZ) + 1 : zoomFloorZ + 1
    zoomTip.show = true
    zoomTip.left = e.clientX - p.rect.left + 14
    zoomTip.top = e.clientY - p.rect.top + 14
    zoomTip.html = `(${v.x},${v.y}) F${fi} · ${type}<br>温度: ${temp.toFixed(0)}°C · 烟雾: ${smoke.toFixed(1)}`
  } else {
    zoomHover = null
    zoomTip.show = false
  }
  drawZoomNow()
}

export function zoomHoverLeave(): void {
  zoomHover = null
  zoomTip.show = false
  drawZoomNow()
}

// V3-13：模型模式 / 教学楼加载状态变化 → 平面图切换普通单层 ↔ 模型驱动 4 层可见
watch([modelPick, teachingScenarioReady], () => {
  const teaching = isTeachingPlan()
  if (!teaching) {
    if (planUi.foldedMode) exitFoldedMode()
    teachingCache[0] = teachingCache[1] = teachingCache[2] = teachingCache[3] = null
    planUi.foldedError = ''
  }
  syncPlanUi()
  if (!planUi.foldedMode && currentData) {
    updateFloorInfo(currentData)
    drawMinimapNow()
    void nextTick(() => drawThumbStrip())
  }
})

// V3-13：顶栏/平面图切换教学楼楼层 → 平面图标签与信息条同步（数据随 /state 到达刷新）
watch(modelFloor, () => {
  if (!isTeachingPlan() || planUi.foldedMode) return
  syncPlanUi()
  if (currentData) updateFloorInfo(currentData)
  updateZoomFloorLabel()
  if (planUi.zoomOpen) drawZoomNow()
  drawMinimapNow()
  void nextTick(() => drawThumbStrip())
})

/** 调试/自动化快照（挂 window.__planDebug） */
export function planDebug(): Record<string, unknown> {
  return {
    floors: floors.slice(),
    floorRange: floorRanges.map((r) => ({ ...r })),
    currentFloorZ,
    scale: view.scale,
    hasData: !!currentData,
    zoomOpen: planUi.zoomOpen,
    thumbCount: planUi.thumbCount,
    floorLabel: planUi.floorLabel,
    fiFloor: planUi.fiFloor,
    fiArea: planUi.fiArea,
    fiPersons: planUi.fiPersons,
    fiExits: planUi.fiExits,
    fiStatus: planUi.fiStatus,
    modelDriven: planUi.modelDriven,
    foldedAvailable: planUi.foldedAvailable,
    foldedMode: planUi.foldedMode,
    foldedLoading: planUi.foldedLoading,
    foldedError: planUi.foldedError,
    foldedPlaying: planUi.foldedPlaying,
    foldedFrameIdx: planUi.foldedFrameIdx,
    foldedFrameCount: planUi.foldedFrameCount,
    foldedTime: planUi.foldedTime,
    foldedActive: planUi.foldedActive,
    foldedEvac: planUi.foldedEvac,
    foldedAgents: planUi.foldedAgents,
    foldedFinalTime: planUi.foldedFinalTime,
    foldedGridLabel: planUi.foldedGridLabel
  }
}