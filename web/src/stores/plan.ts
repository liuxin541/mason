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
import { nextTick, reactive } from 'vue'
import { addLog } from '@/stores/ui'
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

let currentData: PlanData | null = null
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
  thumbShow: false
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

function syncPlanUi(): void {
  const idx = floors.indexOf(currentFloorZ)
  planUi.floorLabel = floors.length === 0 ? 'F1' : 'F' + ((idx < 0 ? 0 : idx) + 1)
  planUi.thumbCount = floors.length
  planUi.thumbShow = floors.length > 1
  planUi.thumbActive = idx < 0 ? 0 : idx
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
function fitMinimapToContent(): void {
  if (!minimapCanvas || !currentData || !currentData.width) return
  const W = minimapCanvas.width
  const H = minimapCanvas.height
  const w = currentData.width
  const h = currentData.height || 1
  if (!w || !h) return
  const margin = 24
  const cell = Math.min(W / w, H / h)
  const sx = (W - margin * 2) / (w * cell)
  const sy = (H - margin * 2) / (h * cell)
  view.scale = Math.max(0.1, Math.min(sx, sy))
  view.offsetX = (W - w * cell * view.scale) / 2
  view.offsetY = (H - h * cell * view.scale) / 2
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
  const cur = currentData
  const idx = floors.indexOf(currentFloorZ)
  const floorNum = idx >= 0 ? idx + 1 : 1
  planUi.fiFloor = `F${floorNum} 层`
  const area = (cur.width || 0) * (cur.height || 0) * voxelSize * voxelSize
  planUi.fiArea = area.toFixed(0)
  const nextFloorZ = idx >= 0 && idx + 1 < floors.length ? floors[idx + 1] : currentFloorZ + 17
  const persons = d.persons || cur.persons || []
  const personsOnFloor = persons.filter((p) => {
    const z = p[2]
    return z >= currentFloorZ && z < nextFloorZ
  }).length
  planUi.fiPersons = String(personsOnFloor)
  const exits = cur.exits || []
  planUi.fiExits = String(exits.filter((e) => e.z === currentFloorZ).length)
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
  ensurePlanViewReady(d)
  drawMinimapNow()
  void nextTick(() => drawThumbStrip())
  updateFloorInfo(d)
  if (planUi.zoomOpen) zoomRequestRedraw()
}

/** 切到平面图页签时调用（旧页 rpShow('plan') → ensurePlanViewReady + drawMinimap） */
export function planOnShow(): void {
  if (!currentData) return
  refreshVoxelSize(currentData)
  ensurePlanViewReady(currentData)
  drawMinimapNow()
  void nextTick(() => drawThumbStrip())
  updateFloorInfo(currentData)
}

// ================================================================
// 楼层切换 / 工具栏
// ================================================================
export function floorStep(delta: number): void {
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
  resizePlanViewCanvas(false)
  fitMinimapToContent()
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
  const w = currentData.width || 1
  const h = currentData.height || 1
  const cellW = Math.min(minimapCanvas.width / w, minimapCanvas.height / h)
  const cellH = cellW
  const v = screenToVoxel(p.mx, p.my, cellW, cellH)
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
    fiStatus: planUi.fiStatus
  }
}