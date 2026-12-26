/**
 * V3-3b 平面图 2D 绘制（小地图 / 楼层缩略条 / 放大弹窗共用）。
 *
 * 从旧页（web/legacy/fireescape.v1.html）逐段移植：
 *   drawFloorLayer（3925–4134）/ drawMinimap（4136–4319）/ drawCameraMarker（4322–4356）/ drawZoomMap（4585–4753）
 * 约定：/state 原始大数组只以普通对象传入，不进 Vue 响应式；本模块是纯函数，不读写 DOM/全局。
 */
import { T_AMB } from '@/render3d/types'

/** /state（或旧引擎状态）中平面图需要的字段子集 */
export interface PlanData {
  width?: number
  height?: number
  depth?: number
  stride?: number
  step?: number
  voxelSize?: number
  obstacle?: number[][][]
  smoke?: number[][][]
  fire?: number[][][]
  inside?: number[][][]
  exits?: { id?: string; x: number; y: number; z: number }[]
  persons?: number[][]
  fireSources?: { x: number; y: number; z: number }[]
  personKnowledge?: number[]
  floorSlabs?: number[]
  [k: string]: unknown
}

export interface PlanView {
  scale: number
  offsetX: number
  offsetY: number
}

export interface PlanOptions {
  grid: boolean
  overlay: boolean
  scale: boolean
  focus: boolean
}

export interface FloorRange {
  slabZ: number
  displayZ: number
  bottom: number
  top: number
}

export interface CamInfo {
  /** Three.js 世界坐标 x（米） */
  x: number
  /** Three.js 世界坐标 z（米） */
  z: number
  /** camera.rotation.y */
  yaw: number
  walkMode: boolean
  /** 单个体素边长（米） */
  dx: number
}

export interface FloorLayerOpts {
  walls?: boolean
  smoke?: boolean
  fire?: boolean
  exits?: boolean
  sources?: boolean
  persons?: boolean
  dim?: number
  range?: { bottom: number; top: number } | null
  tint?: string | null
  /** V3-13：折展全楼模式下按「出生楼层」给人员着色（personFloors 与 persons 等长） */
  personFloors?: number[]
  personColors?: string[]
}

export function rangeOfDisplayZ(ranges: FloorRange[], z: number): FloorRange | null {
  for (const r of ranges) if (r.displayZ === z) return r
  return null
}

export function fallbackRangeForZ(z: number, depth: number, voxelSize: number): FloorRange {
  const step = Math.max(1, Math.round(3.0 / voxelSize))
  const idx = Math.max(0, Math.min(Math.floor(z / step), Math.ceil(depth / step) - 1))
  return { slabZ: -1, displayZ: z, bottom: idx * step, top: Math.min(depth, (idx + 1) * step) }
}

/** 绘制单层（墙体/烟/高温/出口/火源/人员）；cell 与主图一致：min(W/fullW, H/fullH) */
export function drawFloorLayer(
  ctx: CanvasRenderingContext2D,
  canvas: { width: number; height: number },
  zSlice: number,
  opts: FloorLayerOpts,
  currentData: PlanData
): void {
  if (!currentData) return
  const W = canvas.width
  const H = canvas.height
  const st = currentData.stride || 1
  const fullW = currentData.width || 1
  const fullH = currentData.height || 1
  const w = currentData.obstacle && currentData.obstacle[0] ? currentData.obstacle[0].length : Math.ceil(fullW / st)
  const h =
    currentData.obstacle && currentData.obstacle[0] && currentData.obstacle[0][0]
      ? currentData.obstacle[0][0].length
      : Math.ceil(fullH / st)
  const cell = Math.min(W / fullW, H / fullH)
  const cellW = cell
  const cellH = cell
  const dim = opts.dim || 1.0
  const range = opts.range || null
  const tint = opts.tint || null

  function zInThisFloor(z: number): boolean {
    if (range) return z >= range.bottom && z < range.top
    return Math.abs(z - zSlice) <= 1
  }

  // 墙体（带浅色描边）——始终只用 displayZ 单层绘制
  if (opts.walls && currentData.obstacle && currentData.obstacle[zSlice]) {
    for (let x = 0; x < w; x++) {
      for (let y = 0; y < h; y++) {
        if (currentData.obstacle[zSlice][x]?.[y] === 1) {
          ctx.fillStyle = tint ? tint : `rgba(58,58,74,${dim})`
          ctx.fillRect(x * cellW * st, y * cellH * st, cellW * st + 0.5, cellH * st + 0.5)
        }
      }
    }
    if (cellW > 3) {
      ctx.strokeStyle = tint ? tint : `rgba(120,130,160,${0.5 * dim})`
      ctx.lineWidth = 0.5
      const wallAt = (x: number, y: number): boolean => {
        if (x < 0 || y < 0 || x >= w || y >= h) return false
        return currentData.obstacle?.[zSlice]?.[x]?.[y] === 1
      }
      for (let x = 0; x < w; x++) {
        for (let y = 0; y < h; y++) {
          if (wallAt(x, y)) {
            if (!wallAt(x, y - 1)) {
              ctx.beginPath()
              ctx.moveTo(x * cellW * st, y * cellH * st)
              ctx.lineTo((x + 1) * cellW * st, y * cellH * st)
              ctx.stroke()
            }
            if (!wallAt(x, y + 1)) {
              ctx.beginPath()
              ctx.moveTo(x * cellW * st, (y + 1) * cellH * st)
              ctx.lineTo((x + 1) * cellW * st, (y + 1) * cellH * st)
              ctx.stroke()
            }
            if (!wallAt(x - 1, y)) {
              ctx.beginPath()
              ctx.moveTo(x * cellW * st, y * cellH * st)
              ctx.lineTo(x * cellW * st, (y + 1) * cellH * st)
              ctx.stroke()
            }
            if (!wallAt(x + 1, y)) {
              ctx.beginPath()
              ctx.moveTo((x + 1) * cellW * st, y * cellH * st)
              ctx.lineTo((x + 1) * cellW * st, (y + 1) * cellH * st)
              ctx.stroke()
            }
          }
        }
      }
    }
  }

  // 烟雾（范围聚合：取 max）
  if (opts.smoke && currentData.smoke) {
    if (range) {
      for (let x = 0; x < w; x++) {
        for (let y = 0; y < h; y++) {
          let sMax = 0
          for (let z = range.bottom; z < range.top; z++) {
            const s = currentData.smoke[z]?.[x]?.[y] || 0
            if (s > sMax) sMax = s
          }
          if (sMax > 0.1) {
            const alpha = Math.min(sMax * 0.85, 0.7) * dim
            ctx.fillStyle = `rgba(110,135,165,${alpha})`
            ctx.fillRect(x * cellW * st, y * cellH * st, cellW * st + 0.5, cellH * st + 0.5)
          }
        }
      }
    } else if (currentData.smoke[zSlice]) {
      for (let x = 0; x < w; x++) {
        for (let y = 0; y < h; y++) {
          const s = currentData.smoke[zSlice][x]?.[y] || 0
          if (s > 0.1) {
            const alpha = Math.min(s * 0.85, 0.7) * dim
            ctx.fillStyle = `rgba(110,135,165,${alpha})`
            ctx.fillRect(x * cellW * st, y * cellH * st, cellW * st + 0.5, cellH * st + 0.5)
          }
        }
      }
    }
  }

  // 高温区（范围聚合：取 max 温度）
  if (opts.fire && currentData.fire) {
    const paintTemp = (x: number, y: number, t: number): void => {
      if (t > T_AMB + 1.0) {
        const intensity = Math.min((t - T_AMB) / (1173 - T_AMB), 1.0)
        const g = Math.floor(60 + 195 * (1 - intensity))
        ctx.fillStyle = `rgba(255,${g},0,${0.85 * dim})`
        ctx.fillRect(x * cellW * st, y * cellH * st, cellW * st + 0.5, cellH * st + 0.5)
      }
    }
    for (let x = 0; x < w; x++) {
      for (let y = 0; y < h; y++) {
        let tMax = T_AMB
        if (range) {
          for (let z = range.bottom; z < range.top; z++) {
            const t = currentData.fire[z]?.[x]?.[y] || T_AMB
            if (t > tMax) tMax = t
          }
        } else if (currentData.fire[zSlice]) {
          tMax = currentData.fire[zSlice][x]?.[y] || T_AMB
        } else {
          continue
        }
        paintTemp(x, y, tMax)
      }
    }
  }

  // 出口（绿色标记，E）
  if (opts.exits && currentData.exits) {
    for (const e of currentData.exits) {
      if (zInThisFloor(e.z)) {
        const px = e.x * cellW + cellW / 2
        const py = e.y * cellH + cellH / 2
        const r = Math.max(3, cellW * 0.45)
        ctx.fillStyle = `rgba(76,175,80,${dim})`
        ctx.beginPath()
        ctx.arc(px, py, r, 0, Math.PI * 2)
        ctx.fill()
        ctx.strokeStyle = '#fff'
        ctx.lineWidth = 1
        ctx.stroke()
        if (cellW > 6) {
          ctx.fillStyle = '#fff'
          ctx.font = `bold ${Math.max(7, cellW * 0.5)}px sans-serif`
          ctx.textAlign = 'center'
          ctx.textBaseline = 'middle'
          ctx.fillText('E', px, py)
        }
      }
    }
  }

  // 火源点（红色火焰图标）
  if (opts.sources && currentData.fireSources) {
    for (const f of currentData.fireSources) {
      if (zInThisFloor(f.z)) {
        const px = f.x * cellW + cellW / 2
        const py = f.y * cellH + cellH / 2
        const r = Math.max(3, cellW * 0.5)
        ctx.fillStyle = `rgba(255,87,34,${dim})`
        ctx.beginPath()
        ctx.moveTo(px, py - r)
        ctx.quadraticCurveTo(px + r, py - r / 2, px + r / 3, py + r / 2)
        ctx.quadraticCurveTo(px, py + r, px - r / 3, py + r / 2)
        ctx.quadraticCurveTo(px - r, py - r / 2, px, py - r)
        ctx.fill()
        ctx.strokeStyle = '#ff0'
        ctx.lineWidth = 0.8
        ctx.stroke()
      }
    }
  }

  // 人员（认知等级着色：-1 未知白 / 0 已知可用出口蓝 / 1 已知被指挥出口绿）
  if (opts.persons && currentData.persons) {
    const pk = Array.isArray(currentData.personKnowledge) ? currentData.personKnowledge : null
    for (let pi = 0; pi < currentData.persons.length; pi++) {
      const p = currentData.persons[pi]
      if (!p) continue
      const pz = p[2]
      if (zInThisFloor(pz)) {
        const kl = pk && typeof pk[pi] === 'number' ? pk[pi] : -1
        const fl = opts.personFloors ? opts.personFloors[pi] : 0
        const floorColor = opts.personColors && fl > 0 ? opts.personColors[fl] : ''
        ctx.fillStyle = floorColor
          ? floorColor
          : kl === 1
            ? `rgba(60,220,120,${dim})`
            : kl === 0
              ? `rgba(80,160,255,${dim})`
              : `rgba(255,255,255,${dim})`
        const px = p[0] * cellW + cellW / 2
        const py = p[1] * cellH + cellH / 2
        ctx.beginPath()
        ctx.arc(px, py, Math.max(2, cellW * 0.3), 0, Math.PI * 2)
        ctx.fill()
      }
    }
  }
}

/** 相机位置/朝向标记（屏幕空间；必须与 drawMinimap/drawZoomMap 同用正方形 cell） */
export function drawCameraMarker(
  ctx: CanvasRenderingContext2D,
  gridW: number,
  gridH: number,
  canvasW: number,
  canvasH: number,
  view: PlanView,
  cam: CamInfo | null
): void {
  if (!cam || !cam.dx) return
  const cell = Math.min(canvasW / gridW, canvasH / gridH)
  const camX = (cam.x / cam.dx) * cell
  const camY = (cam.z / cam.dx) * cell
  const sx = camX * view.scale + view.offsetX
  const sy = camY * view.scale + view.offsetY
  ctx.save()
  ctx.translate(sx, sy)
  ctx.rotate(-cam.yaw)
  ctx.fillStyle = 'rgba(255,255,0,0.15)'
  ctx.beginPath()
  ctx.moveTo(0, 0)
  ctx.arc(0, 0, 30, -Math.PI / 6, Math.PI / 6)
  ctx.closePath()
  ctx.fill()
  ctx.fillStyle = cam.walkMode ? '#ffff00' : '#4488ff'
  ctx.beginPath()
  ctx.moveTo(9, 0)
  ctx.lineTo(-5, -5)
  ctx.lineTo(-5, 5)
  ctx.closePath()
  ctx.fill()
  ctx.strokeStyle = '#000'
  ctx.lineWidth = 1
  ctx.stroke()
  ctx.restore()
}

export interface FoldedOverlay {
  floors: { floor: number; y0: number; y1: number }[]
  stairWells: { x: number; y: number; w: number; h: number; label?: string }[]
  personFloors?: number[]
  /** 下标 = 出生楼层（1..4），颜色按楼层区分 */
  personColors?: string[]
}

export interface MinimapRuntime {
  data: PlanData
  view: PlanView
  options: PlanOptions
  floors: number[]
  ranges: FloorRange[]
  floorZ: number
  hover: { x: number; y: number } | null
  voxelSize: number
  cam: CamInfo | null
  /** V3-13：折展全楼同场平面（四层纵向展开）的楼层条带/楼梯井/人员出生楼层着色 */
  folded?: FoldedOverlay | null
}

/** 建筑四角坐标参考标记（与 3D 对照） */
function drawCornerMarkers(
  ctx: CanvasRenderingContext2D,
  w: number,
  h: number,
  cell: number,
  view: PlanView,
  big: boolean
): void {
  const markers = [
    { x: 0, y: 0, label: 'O(0,0)', color: '#ff0' },
    { x: w - 1, y: 0, label: `(${w - 1},0)`, color: '#0ff' },
    { x: 0, y: h - 1, label: `(0,${h - 1})`, color: '#f0f' },
    { x: w - 1, y: h - 1, label: `(${w - 1},${h - 1})`, color: '#0f0' }
  ]
  ctx.save()
  for (const m of markers) {
    const px = (m.x * cell + cell / 2) * view.scale + view.offsetX
    const py = (m.y * cell + cell / 2) * view.scale + view.offsetY
    ctx.fillStyle = m.color
    ctx.beginPath()
    ctx.arc(px, py, big ? 5 : 3, 0, Math.PI * 2)
    ctx.fill()
    ctx.fillStyle = 'rgba(255,255,255,0.85)'
    ctx.strokeStyle = 'rgba(0,0,0,0.8)'
    ctx.lineWidth = 2
    ctx.font = big ? 'bold 13px sans-serif' : 'bold 10px sans-serif'
    ctx.textAlign = 'center'
    ctx.textBaseline = 'bottom'
    const tx = m.x > w / 2 ? px - (big ? 8 : 4) : px + (big ? 8 : 4)
    const ty = m.y > h / 2 ? py - 4 : py + (big ? 16 : 14)
    ctx.strokeText(m.label, tx, ty)
    ctx.fillText(m.label, tx, ty)
  }
  ctx.restore()
}

/** 指北针 + 比例尺 + 边框（小地图与放大弹窗尺寸略不同） */
function drawCompassAndScale(
  ctx: CanvasRenderingContext2D,
  W: number,
  H: number,
  cellW: number,
  view: PlanView,
  voxelSize: number,
  big: boolean
): void {
  if (big) {
    ctx.save()
    ctx.translate(W - 40, 32)
    ctx.fillStyle = 'rgba(0,0,0,0.6)'
    ctx.beginPath()
    ctx.arc(0, 0, 22, 0, Math.PI * 2)
    ctx.fill()
    ctx.strokeStyle = '#4488ff'
    ctx.lineWidth = 1.5
    ctx.stroke()
    ctx.fillStyle = '#ff4444'
    ctx.beginPath()
    ctx.moveTo(0, -16)
    ctx.lineTo(-7, 6)
    ctx.lineTo(0, 0)
    ctx.lineTo(7, 6)
    ctx.closePath()
    ctx.fill()
    ctx.fillStyle = '#bcd'
    ctx.beginPath()
    ctx.moveTo(0, 16)
    ctx.lineTo(-7, -6)
    ctx.lineTo(0, 0)
    ctx.lineTo(7, -6)
    ctx.closePath()
    ctx.fill()
    ctx.fillStyle = '#fff'
    ctx.font = 'bold 13px sans-serif'
    ctx.textAlign = 'center'
    ctx.textBaseline = 'middle'
    ctx.fillText('N', 0, -24)
    ctx.restore()
  } else {
    ctx.save()
    ctx.translate(W - 28, 22)
    ctx.fillStyle = 'rgba(0,0,0,0.6)'
    ctx.beginPath()
    ctx.arc(0, 0, 16, 0, Math.PI * 2)
    ctx.fill()
    ctx.strokeStyle = '#4488ff'
    ctx.lineWidth = 1
    ctx.stroke()
    ctx.fillStyle = '#ff4444'
    ctx.beginPath()
    ctx.moveTo(0, -12)
    ctx.lineTo(-5, 4)
    ctx.lineTo(0, 0)
    ctx.lineTo(5, 4)
    ctx.closePath()
    ctx.fill()
    ctx.fillStyle = '#bcd'
    ctx.beginPath()
    ctx.moveTo(0, 12)
    ctx.lineTo(-5, -4)
    ctx.lineTo(0, 0)
    ctx.lineTo(5, -4)
    ctx.closePath()
    ctx.fill()
    ctx.fillStyle = '#fff'
    ctx.font = 'bold 9px sans-serif'
    ctx.textAlign = 'center'
    ctx.textBaseline = 'middle'
    ctx.fillText('N', 0, -18)
    ctx.restore()
  }

  const pxPerMeter = (cellW * view.scale) / voxelSize
  const targetMeters = 10
  let barLen = pxPerMeter * targetMeters
  let label = targetMeters + 'm'
  if (barLen > W * 0.4) {
    barLen = pxPerMeter * 5
    label = '5m'
  }
  if (barLen > W * 0.4) {
    barLen = pxPerMeter * 2
    label = '2m'
  }
  if (barLen < (big ? 30 : 20)) {
    barLen = pxPerMeter * 20
    label = '20m'
  }
  const bx = big ? 20 : 12
  const by = H - (big ? 24 : 18)
  ctx.fillStyle = 'rgba(0,0,0,0.6)'
  ctx.fillRect(bx - (big ? 6 : 4), by - (big ? 10 : 8), barLen + (big ? 40 : 30), big ? 22 : 18)
  ctx.strokeStyle = '#fff'
  ctx.lineWidth = big ? 2 : 1.5
  ctx.beginPath()
  ctx.moveTo(bx, by)
  ctx.lineTo(bx + barLen, by)
  ctx.stroke()
  ctx.beginPath()
  ctx.moveTo(bx, by - (big ? 4 : 3))
  ctx.lineTo(bx, by + (big ? 4 : 3))
  ctx.stroke()
  ctx.beginPath()
  ctx.moveTo(bx + barLen, by - (big ? 4 : 3))
  ctx.lineTo(bx + barLen, by + (big ? 4 : 3))
  ctx.stroke()
  ctx.fillStyle = '#fff'
  ctx.font = big ? '13px sans-serif' : '10px sans-serif'
  ctx.textAlign = 'left'
  ctx.textBaseline = 'bottom'
  ctx.fillText(label, bx + barLen + (big ? 6 : 4), by + (big ? 4 : 3))

  ctx.strokeStyle = '#4488ff'
  ctx.lineWidth = big ? 3 : 2
  ctx.strokeRect(0, 0, W, H)
}

/** 叠加模式 + 当前楼层 + 网格 + inside 建筑外轮廓；供小地图与放大弹窗共用（offsetStep 不同） */
function drawLayers(
  ctx: CanvasRenderingContext2D,
  canvas: { width: number; height: number },
  rt: MinimapRuntime,
  zSlice: number,
  curRange: FloorRange,
  view: PlanView,
  overlayOffsetStep: number
): void {
  const data = rt.data
  const W = canvas.width
  const H = canvas.height
  const w = data.width || 1
  const h = data.height || 1
  const depth = data.depth || 1
  const cell = Math.min(W / w, H / h)
  const cellW = cell
  const cellH = cell

  ctx.save()
  ctx.translate(view.offsetX, view.offsetY)
  ctx.scale(view.scale, view.scale)

  // V3-13：折展全楼模式下先铺两条贯通四层的楼梯井高亮（在墙体/人员之下）
  if (rt.folded) {
    for (const sw of rt.folded.stairWells || []) {
      ctx.fillStyle = 'rgba(0, 190, 255, 0.14)'
      ctx.fillRect(sw.x * cellW, sw.y * cellH, sw.w * cellW, sw.h * cellH)
      ctx.strokeStyle = 'rgba(0, 210, 255, 0.45)'
      ctx.lineWidth = 1 / view.scale
      ctx.strokeRect(sw.x * cellW, sw.y * cellH, sw.w * cellW, sw.h * cellH)
    }
  }

  if (rt.options.overlay && rt.floors.length > 1) {
    const floorCount = rt.floors.length
    const offsetStep = Math.max(overlayOffsetStep, Math.min(cellW, cellH) * (overlayOffsetStep > 4 ? 0.8 : 0.5))
    for (let fi = 0; fi < floorCount; fi++) {
      const fz = rt.floors[fi]
      if (fz === zSlice) continue
      const r = rangeOfDisplayZ(rt.ranges, fz) || fallbackRangeForZ(fz, depth, rt.voxelSize)
      ctx.save()
      const offsetX = fi * offsetStep
      const offsetY = fi * offsetStep * 0.5
      ctx.translate(offsetX, offsetY)
      const hue = 200 + fi * 25
      const lightness = 35 + fi * 8
      ctx.globalAlpha = 0.75
      drawFloorLayer(
        ctx,
        canvas,
        fz,
        {
          walls: true,
          smoke: false,
          fire: false,
          exits: false,
          sources: false,
          persons: false,
          dim: 0.9,
          range: r,
          tint: `hsl(${hue}, 70%, ${lightness}%)`
        },
        data
      )
      ctx.restore()
    }
    ctx.globalAlpha = 1.0
  }

  drawFloorLayer(
    ctx,
    canvas,
    zSlice,
    {
      walls: true,
      smoke: true,
      fire: true,
      exits: true,
      sources: true,
      persons: true,
      dim: 1.0,
      range: curRange,
      personFloors: rt.folded ? rt.folded.personFloors : undefined,
      personColors: rt.folded ? rt.folded.personColors : undefined
    },
    data
  )

  // V3-13：折展全楼模式——楼层分隔线与 F1~F4 标签（位置按折叠行带划分）
  if (rt.folded) {
    const bands = rt.folded.floors || []
    for (let bi = 0; bi < bands.length; bi++) {
      const b = bands[bi]
      if (bi > 0) {
        ctx.strokeStyle = 'rgba(160, 190, 240, 0.55)'
        ctx.lineWidth = 1.2 / view.scale
        ctx.setLineDash([4 / view.scale, 3 / view.scale])
        ctx.beginPath()
        ctx.moveTo(0, b.y0 * cellH)
        ctx.lineTo(w * cellW, b.y0 * cellH)
        ctx.stroke()
        ctx.setLineDash([])
      }
      const fs = 12 / view.scale
      const tx = 3 * cellW
      const ty = (b.y0 + 3.2) * cellH
      ctx.fillStyle = 'rgba(5, 10, 20, 0.72)'
      ctx.fillRect(tx - 2 / view.scale, ty - fs * 0.85, 30 / view.scale, fs * 1.15)
      ctx.fillStyle = '#dbe8ff'
      ctx.font = `bold ${fs}px sans-serif`
      ctx.textAlign = 'left'
      ctx.textBaseline = 'top'
      ctx.fillText('F' + b.floor, tx, ty - fs * 0.8)
    }
  }

  // 网格线
  if (rt.options.grid && cellW * view.scale > 4) {
    ctx.strokeStyle = 'rgba(80,100,140,0.15)'
    ctx.lineWidth = 0.5 / view.scale
    const step = Math.max(1, Math.round(8 / (cellW * view.scale)))
    for (let x = 0; x <= w; x += step) {
      ctx.beginPath()
      ctx.moveTo(x * cellW, 0)
      ctx.lineTo(x * cellW, h * cellH)
      ctx.stroke()
    }
    for (let y = 0; y <= h; y += step) {
      ctx.beginPath()
      ctx.moveTo(0, y * cellH)
      ctx.lineTo(w * cellW, y * cellH)
      ctx.stroke()
    }
  }

  // 建筑外轮廓高亮（聚合 inside，跳过 slabZ 本身）
  if (data.inside) {
    const insideAt = (x: number, y: number): boolean => {
      if (x < 0 || y < 0 || x >= w || y >= h) return false
      const b = curRange.bottom
      const t = curRange.top
      for (let z = b + 1; z < t; z++) if (data.inside?.[z]?.[x]?.[y] === 1) return true
      return data.inside?.[zSlice]?.[x]?.[y] === 1
    }
    ctx.strokeStyle = 'rgba(100,150,255,0.5)'
    ctx.lineWidth = 1.5 / view.scale
    for (let x = 0; x < w; x++) {
      for (let y = 0; y < h; y++) {
        if (insideAt(x, y)) {
          if (!insideAt(x, y - 1)) {
            ctx.beginPath()
            ctx.moveTo(x * cellW, y * cellH)
            ctx.lineTo((x + 1) * cellW, y * cellH)
            ctx.stroke()
          }
          if (!insideAt(x, y + 1)) {
            ctx.beginPath()
            ctx.moveTo(x * cellW, (y + 1) * cellH)
            ctx.lineTo((x + 1) * cellW, (y + 1) * cellH)
            ctx.stroke()
          }
          if (!insideAt(x - 1, y)) {
            ctx.beginPath()
            ctx.moveTo(x * cellW, y * cellH)
            ctx.lineTo(x * cellW, (y + 1) * cellH)
            ctx.stroke()
          }
          if (!insideAt(x + 1, y)) {
            ctx.beginPath()
            ctx.moveTo((x + 1) * cellW, y * cellH)
            ctx.lineTo((x + 1) * cellW, (y + 1) * cellH)
            ctx.stroke()
          }
        }
      }
    }
  }

  ctx.restore()
}

/** 小地图主绘制（对应旧页 drawMinimap） */
export function drawMinimap(ctx: CanvasRenderingContext2D, canvas: { width: number; height: number }, rt: MinimapRuntime): void {
  const data = rt.data
  if (!ctx || !data) return
  const W = canvas.width
  const H = canvas.height
  const w = data.width || 1
  const h = data.height || 1
  const depth = data.depth || 1
  const cell = Math.min(W / w, H / h)
  const view = rt.view

  ctx.fillStyle = '#05060a'
  ctx.fillRect(0, 0, W, H)

  const zSlice = rt.floorZ >= 0 && rt.floorZ < depth ? rt.floorZ : Math.floor(depth / 2)
  const curRange = rangeOfDisplayZ(rt.ranges, zSlice) || fallbackRangeForZ(zSlice, depth, rt.voxelSize)

  drawLayers(ctx, canvas, rt, zSlice, curRange, view, 3)

  // 相机位置/朝向（屏幕空间）——折展全楼平面与 3D 相机无关，不画
  if (!rt.folded) {
    drawCameraMarker(ctx, w, h, W, H, view, rt.cam)
    drawCornerMarkers(ctx, w, h, cell, view, false)
  }

  // 悬停高亮
  if (rt.hover) {
    const sx = rt.hover.x * cell * view.scale + view.offsetX
    const sy = rt.hover.y * cell * view.scale + view.offsetY
    ctx.strokeStyle = '#ffeb3b'
    ctx.lineWidth = 1.5
    ctx.strokeRect(sx, sy, cell * view.scale, cell * view.scale)
  }

  drawCompassAndScale(ctx, W, H, cell, view, rt.voxelSize, false)
}

/** 放大弹窗绘制（对应旧页 drawZoomMap；zoomView 独立坐标系） */
export function drawZoomMap(
  ctx: CanvasRenderingContext2D,
  canvas: { width: number; height: number },
  rt: MinimapRuntime,
  zoomFloorZ: number,
  zoomView: PlanView,
  zoomHover: { x: number; y: number } | null
): void {
  const data = rt.data
  if (!ctx || !data) return
  const W = canvas.width
  const H = canvas.height
  const w = data.width || 1
  const h = data.height || 1
  const depth = data.depth || 1
  const cell = Math.min(W / w, H / h)

  ctx.fillStyle = '#05060a'
  ctx.fillRect(0, 0, W, H)

  const zSlice = zoomFloorZ >= 0 && zoomFloorZ < depth ? zoomFloorZ : Math.floor(depth / 2)
  const curRange = rangeOfDisplayZ(rt.ranges, zSlice) || fallbackRangeForZ(zSlice, depth, rt.voxelSize)

  drawLayers(ctx, canvas, rt, zSlice, curRange, zoomView, 4)

  if (!rt.folded) {
    drawCameraMarker(ctx, w, h, W, H, zoomView, rt.cam)
    drawCornerMarkers(ctx, w, h, cell, zoomView, true)
  }

  if (zoomHover) {
    const sx = zoomHover.x * cell * zoomView.scale + zoomView.offsetX
    const sy = zoomHover.y * cell * zoomView.scale + zoomView.offsetY
    ctx.strokeStyle = '#ffeb3b'
    ctx.lineWidth = 2
    ctx.strokeRect(sx, sy, cell * zoomView.scale, cell * zoomView.scale)
  }

  drawCompassAndScale(ctx, W, H, cell, zoomView, rt.voxelSize, true)
}