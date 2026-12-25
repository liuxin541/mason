#!/usr/bin/env node
/**
 * V3-8：从 Blender 导出的教学楼 GLB 提取「可仿真楼层平面」并生成场景配置。
 *
 * 用法：
 *   node web/scripts/glb-plan.mjs <teaching_building.glb> <scenario.json> <geometry.json> [storey=L1]
 *
 * 为什么：Blender 模型不应只当渲染外壳。本脚本读取 GLB 的节点语义命名
 * （Exterior_Walls / Interior_Walls_Lx / Doors_Lx_* / Exit_Door_*），
 * 把一层墙体栅格化成 0.5m 仿真网格（与模型中心/尺寸 1:1 对齐），输出：
 *   - <geometry.json>  blender-plan-v1：nx/ny/cellSizeM/obstacles 行串 + modelUrl
 *   - <scenario.json>  ScenarioConfig：json-geometry-v1，bimPath 指向 geometry.json；
 *                      exits 来自模型 Exit_Door_*，火源在房间内，人员 spawnCells 取自可达房间。
 * 输出完全确定（不依赖随机数），可复跑对比。
 */
import fs from 'fs'
import path from 'path'
import { spawnSync } from 'child_process'
import { fileURLToPath } from 'url'

// 批量模式：node glb-plan.mjs <model.glb> <outDir> --all  → 生成 L1~L4 四层场景与几何 sidecar
if (process.argv[4] === '--all') {
  const glb = process.argv[2]
  const outDir = process.argv[3]
  if (!glb || !outDir) {
    console.error('usage: node glb-plan.mjs <model.glb> <outDir> --all')
    process.exit(2)
  }
  fs.mkdirSync(outDir, { recursive: true })
  let failed = 0
  for (let n = 1; n <= 4; n++) {
    const base = n === 1 ? 'teaching-building' : `teaching-building-l${n}`
    const r = spawnSync(
      process.execPath,
      [
        fileURLToPath(import.meta.url),
        glb,
        path.join(outDir, base + '.json'),
        path.join(outDir, base + '.geometry.json'),
        'L' + n
      ],
      { stdio: 'inherit' }
    )
    if (r.status !== 0) failed++
  }
  process.exit(failed ? 1 : 0)
}

const [, , glbPath, scenarioOut, geometryOut, storeyArg] = process.argv
if (!glbPath || !scenarioOut || !geometryOut) {
  console.error('usage: node glb-plan.mjs <model.glb> <scenario.json> <geometry.json> [storey=L1]')
  process.exit(2)
}
const STOREY = storeyArg || 'L1'
const SCENARIO_ID = path.basename(scenarioOut, '.json')
const MODEL_URL = '/models/' + path.basename(glbPath)
const CELL = 0.5
const NX = 51
const NY = 31
const BX0 = -12.75
const BZ0 = -7.75
// V3-10：家具（Furniture_Ln）单独栅格化为障碍（课桌/椅子/柜体进入网格，不再只是渲染）；
// 墙体与门洞先处理，家具在门洞周围保留净空带，避免把门厅/门口堵死。
const WALL_MESHES = ['Exterior_Walls', `Interior_Walls_${STOREY}`]
const FURNITURE_MESH = `Furniture_${STOREY}`
const DOOR_PREFIX = `Doors_${STOREY}_`
const EXIT_PREFIX = 'Exit_Door_'
const OUT_MESH_PREFIX = 'Stair_' // 楼梯只作视觉/竖向结构，本层平面保持可通行

// ---------- GLB 解析 ----------
const buf = fs.readFileSync(glbPath)
if (buf.readUInt32LE(0) !== 0x46546c67) throw new Error('not a GLB file: ' + glbPath)
let off = 12
let gltf = null
let bin = null
while (off < buf.length) {
  const len = buf.readUInt32LE(off)
  const type = buf.readUInt32LE(off + 4)
  const data = buf.subarray(off + 8, off + 8 + len)
  if (type === 0x4e4f534a) gltf = JSON.parse(data.toString('utf8'))
  else if (type === 0x004e4942) bin = data
  off += 8 + len
}
if (!gltf || !bin) throw new Error('GLB missing JSON/BIN chunk')

const COMP = {
  5120: [Int8Array, 1],
  5121: [Uint8Array, 1],
  5122: [Int16Array, 2],
  5123: [Uint16Array, 2],
  5125: [Uint32Array, 4],
  5126: [Float32Array, 4]
}
function readAccessor(idx) {
  const a = gltf.accessors[idx]
  const bv = gltf.bufferViews[a.bufferView]
  const [Ctor, size] = COMP[a.componentType]
  const comps = a.type === 'SCALAR' ? 1 : a.type === 'VEC2' ? 2 : a.type === 'VEC3' ? 3 : a.type === 'VEC4' ? 4 : 16
  const start = (bv.byteOffset || 0) + (a.byteOffset || 0)
  const stride = bv.byteStride || size * comps
  const out = new Float64Array(a.count * comps)
  for (let i = 0; i < a.count; i++) {
    for (let c = 0; c < comps; c++) {
      out[i * comps + c] = new Ctor(bin.buffer, bin.byteOffset + start + i * stride + c * size, 1)[0]
    }
  }
  return { data: out, comps, count: a.count }
}

/** 读取节点网格 -> 世界坐标系三角形列表 [ax,ay,az,bx,by,bz,cx,cy,cz] */
function nodeTriangles(node) {
  if (node.mesh === undefined) return []
  const t = node.translation || [0, 0, 0]
  const s = node.scale || [1, 1, 1]
  const mesh = gltf.meshes[node.mesh]
  const tris = []
  for (const p of mesh.primitives) {
    const pos = readAccessor(p.attributes.POSITION)
    let idx = null
    if (p.indices !== undefined) idx = readAccessor(p.indices).data
    const n = idx ? idx.length : pos.count
    for (let i = 0; i < n; i += 3) {
      const vi = [idx ? idx[i] : i, idx ? idx[i + 1] : i + 1, idx ? idx[i + 2] : i + 2]
      const v = vi.map((k) => [
        pos.data[k * 3] * s[0] + t[0],
        pos.data[k * 3 + 1] * s[1] + t[1],
        pos.data[k * 3 + 2] * s[2] + t[2]
      ])
      tris.push([v[0][0], v[0][1], v[0][2], v[1][0], v[1][1], v[1][2], v[2][0], v[2][1], v[2][2]])
    }
  }
  return tris
}

function pointInTri2D(px, pz, ax, az, bx, bz, cx, cz) {
  const d1 = (px - bx) * (az - bz) - (ax - bx) * (pz - bz)
  const d2 = (px - cx) * (bz - cz) - (bx - cx) * (pz - cz)
  const d3 = (px - ax) * (cz - az) - (cx - ax) * (pz - az)
  const hasNeg = d1 < 0 || d2 < 0 || d3 < 0
  const hasPos = d1 > 0 || d2 > 0 || d3 > 0
  return !(hasNeg && hasPos)
}

const at = (ix, iy) => iy * NX + ix
const cx = (ix) => BX0 + (ix + 0.5) * CELL
const cz = (iy) => BZ0 + (iy + 0.5) * CELL
const wall = new Uint8Array(NX * NY)

function rasterMesh(tris, onCell) {
  const SUB = 4
  for (const tr of tris) {
    const [ax, , az, bx, , bz, cx0, , cz0] = tr
    if (Math.max(ax, bx, cx0) - Math.min(ax, bx, cx0) < 1e-6 && Math.max(az, bz, cz0) - Math.min(az, bz, cz0) < 1e-6) continue
    const x0 = Math.max(0, Math.floor((Math.min(ax, bx, cx0) - BX0) / CELL) - 1)
    const x1 = Math.min(NX - 1, Math.floor((Math.max(ax, bx, cx0) - BX0) / CELL) + 1)
    const y0 = Math.max(0, Math.floor((Math.min(az, bz, cz0) - BZ0) / CELL) - 1)
    const y1 = Math.min(NY - 1, Math.floor((Math.max(az, bz, cz0) - BZ0) / CELL) + 1)
    for (let iy = y0; iy <= y1; iy++) {
      for (let ix = x0; ix <= x1; ix++) {
        let hit = false
        for (let sy = 0; sy < SUB && !hit; sy++) {
          for (let sx = 0; sx < SUB && !hit; sx++) {
            const px = BX0 + (ix + (sx + 0.5) / SUB) * CELL
            const pz = BZ0 + (iy + (sy + 0.5) / SUB) * CELL
            if (pointInTri2D(px, pz, ax, az, bx, bz, cx0, cz0)) hit = true
          }
        }
        if (hit) onCell(ix, iy)
      }
    }
  }
}

const namedTris = {}
for (const n of gltf.nodes) {
  if (!n.name || n.mesh === undefined) continue
  namedTris[n.name] = nodeTriangles(n)
}

// 1) 墙体栅格化：外墙 + 目标层内墙（都按 XZ 投影；内部竖井/楼梯不参与）
for (const name of WALL_MESHES) {
  if (!namedTris[name]) {
    console.error('warning: mesh not found:', name)
    continue
  }
  rasterMesh(namedTris[name], (ix, iy) => {
    wall[at(ix, iy)] = 1
  })
}
// 门洞：按门扇 AABB 对应的格中心清墙（门扇宽 1.2m，通常覆盖 3 格）
function carveBox(xmin, xmax, zmin, zmax, pred) {
  const cleared = []
  for (let iy = 0; iy < NY; iy++) {
    for (let ix = 0; ix < NX; ix++) {
      const x = cx(ix)
      const z = cz(iy)
      if (x >= xmin - CELL * 0.35 && x <= xmax + CELL * 0.35 && z >= zmin - CELL * 0.35 && z <= zmax + CELL * 0.35) {
        if (!pred || pred(ix, iy)) {
          wall[at(ix, iy)] = 0
          cleared.push([ix, iy])
        }
      }
    }
  }
  return cleared
}
function meshBBox(tris) {
  let x0 = 1e9, x1 = -1e9, z0 = 1e9, z1 = -1e9
  for (const t of tris) {
    for (const k of [0, 3, 6]) {
      x0 = Math.min(x0, t[k])
      x1 = Math.max(x1, t[k])
      z0 = Math.min(z0, t[k + 2])
      z1 = Math.max(z1, t[k + 2])
    }
  }
  return { x0, x1, z0, z1 }
}
// 门洞：先取全楼层 Doors_L*_* 的同一批门位（模型各层门位一致，L1 只导出部分房间门），
// 在目标层统一开同一门洞，保证每个房间都能进出；再对单层显式门扇做精确清墙。
const doorNodes = Object.keys(namedTris).filter((n) => /^Doors_L\d+_/.test(n))
const doorCleared = []
for (const name of doorNodes) {
  const b = meshBBox(namedTris[name])
  doorCleared.push(...carveBox(b.x0, b.x1, b.z0, b.z1))
}
for (const name of Object.keys(namedTris)) {
  if (name.startsWith(DOOR_PREFIX)) {
    const b = meshBBox(namedTris[name])
    doorCleared.push(...carveBox(b.x0, b.x1, b.z0, b.z1))
  }
}
// V3-10：家具障碍（门洞 2 格保护圈内的家具不封门；其余投影进网格）
if (namedTris[FURNITURE_MESH]) {
  const furn = new Uint8Array(NX * NY)
  rasterMesh(namedTris[FURNITURE_MESH], (ix, iy) => {
    furn[at(ix, iy)] = 1
  })
  const protectedCell = new Uint8Array(NX * NY)
  for (const [ix, iy] of doorCleared) {
    for (let dy = -2; dy <= 2; dy++) {
      for (let dx = -2; dx <= 2; dx++) {
        const x = ix + dx
        const y = iy + dy
        if (x >= 0 && y >= 0 && x < NX && y < NY) protectedCell[at(x, y)] = 1
      }
    }
  }
  let furnCount = 0
  for (let i = 0; i < furn.length; i++) {
    if (furn[i] && !protectedCell[i]) {
      wall[i] = 1
      furnCount++
    }
  }
  console.error(`furniture obstacles: ${furnCount} cells (mesh ${FURNITURE_MESH})`)
}

// 2) 出口：L1 由 Exit_Door_* 的空间位置决定边界格 + 向内开通道；
//    L2~L4 无外门，出口改为两侧楼梯间入口（经楼梯向下撤离），并封闭外墙（窗不是出口）。
const exitDefs = []
if (STOREY === 'L1') {
  const EXIT_META = {
    Front: { id: 'exit-front', label: '正面出口', width: 2.0, side: 'maxY' },
    Back: { id: 'exit-back', label: '背面出口', width: 1.6, side: 'minY' },
    Left: { id: 'exit-left', label: '左侧出口', width: 1.6, side: 'minX' },
    Right: { id: 'exit-right', label: '右侧出口', width: 1.6, side: 'maxX' }
  }
  for (const name of Object.keys(namedTris)) {
    if (!name.startsWith(EXIT_PREFIX)) continue
    const suffix = name.slice(EXIT_PREFIX.length)
    const meta = EXIT_META[suffix]
    if (!meta) continue
    const b = meshBBox(namedTris[name])
    const mx = (b.x0 + b.x1) / 2
    const mz = (b.z0 + b.z1) / 2
    const cells = []
    if (meta.side === 'maxY' || meta.side === 'minY') {
      const iy = meta.side === 'maxY' ? NY - 1 : 0
      const center = Math.round((mx - BX0) / CELL - 0.5)
      const halfSpan = Math.max(1, Math.round((b.x1 - b.x0) / CELL / 2))
      for (let ix = center - halfSpan + 1; ix <= center + halfSpan - 1; ix++) {
        if (ix < 0 || ix >= NX) continue
        cells.push([ix, iy])
      }
      // 出口向内贯通一条 3 格宽 × 6 格深通道（穿过外墙/内墙直抵走廊；把门洞语义接进平面）
      for (let d = 0; d < 6; d++) {
        const yy = meta.side === 'maxY' ? NY - 1 - d : d
        if (yy < 0 || yy >= NY) continue
        for (let dx = -1; dx <= 1; dx++) {
          const ix = center + dx
          if (ix >= 0 && ix < NX) wall[at(ix, yy)] = 0
        }
      }
    } else {
      const ix = meta.side === 'maxX' ? NX - 1 : 0
      const center = Math.round((mz - BZ0) / CELL - 0.5)
      const halfSpan = Math.max(1, Math.round((b.z1 - b.z0) / CELL / 2))
      for (let iy = center - halfSpan + 1; iy <= center + halfSpan - 1; iy++) {
        if (iy < 0 || iy >= NY) continue
        cells.push([ix, iy])
      }
      // 侧出口：3 格宽 × 8 格深通道（穿过楼梯间侧墙接主走廊）
      for (let d = 0; d < 8; d++) {
        const xx = meta.side === 'maxX' ? NX - 1 - d : d
        if (xx < 0 || xx >= NX) continue
        for (let dy = -1; dy <= 1; dy++) {
          const iy = center + dy
          if (iy >= 0 && iy < NY) wall[at(xx, iy)] = 0
        }
      }
    }
    exitDefs.push({ exitId: meta.id, label: meta.label, width: meta.width, cells })
  }
} else {
  // 上层：封死边界（Exterior_Walls 投影含一层门洞，上层不能从窗/洞口直接出楼）
  for (let ix = 0; ix < NX; ix++) {
    wall[at(ix, 0)] = 1
    wall[at(ix, NY - 1)] = 1
  }
  for (let iy = 0; iy < NY; iy++) {
    wall[at(0, iy)] = 1
    wall[at(NX - 1, iy)] = 1
  }
  // 楼梯间入口：Stair_Ln_A/B 位于 x∈[-12.2,-9.1] / [9.1,12.2]、z∈[1.98,7.2]，
  // 在楼梯间与南侧教室之间的墙（ix=7 / ix=43）开 3 格宽门洞，出口格放在楼梯间内（z≈4.5）。
  const stairCenterIy = Math.round((4.5 - BZ0) / CELL - 0.5)
  const stairDefs = [
    { id: 'exit-stair-a', label: '左侧楼梯口', width: 1.6, wallX: 7, entryX: 6 },
    { id: 'exit-stair-b', label: '右侧楼梯口', width: 1.6, wallX: 43, entryX: 44 }
  ]
  for (const s of stairDefs) {
    const cells = []
    for (let dy = -1; dy <= 1; dy++) {
      const iy = stairCenterIy + dy
      wall[at(s.wallX, iy)] = 0
      cells.push([s.entryX, iy])
    }
    exitDefs.push({ exitId: s.id, label: s.label, width: s.width, cells })
  }
}
exitDefs.sort((a, b) => a.exitId.localeCompare(b.exitId))

// 3) 可达性：从所有出口格 BFS（只走非墙格）
const exitSet = new Set()
for (const e of exitDefs) for (const c of e.cells) exitSet.add(at(c[0], c[1]))
const reach = new Uint8Array(NX * NY)
const distExit = new Int16Array(NX * NY).fill(-1)
const queue = []
for (const idx of exitSet) {
  reach[idx] = 1
  distExit[idx] = 0
  queue.push(idx)
}
for (let qi = 0; qi < queue.length; qi++) {
  const cur = queue[qi]
  const x = cur % NX
  const y = Math.floor(cur / NX)
  for (const [dx, dy] of [[1, 0], [-1, 0], [0, 1], [0, -1]]) {
    const nx2 = x + dx
    const ny2 = y + dy
    if (nx2 < 0 || ny2 < 0 || nx2 >= NX || ny2 >= NY) continue
    const ni = at(nx2, ny2)
    if (wall[ni] || reach[ni]) continue
    reach[ni] = 1
    distExit[ni] = distExit[cur] + 1
    queue.push(ni)
  }
}

// 4) 火源：选左后房间内、可达、远离出口的点（-6,-4）
function nearestReachable(wx, wz, skip) {
  let best = null
  let bestD = 1e9
  for (let iy = 1; iy < NY - 1; iy++) {
    for (let ix = 1; ix < NX - 1; ix++) {
      const idx = at(ix, iy)
      if (!reach[idx] || exitSet.has(idx)) continue
      if (skip && skip(ix, iy, idx)) continue
      const d = Math.hypot(cx(ix) - wx, cz(iy) - wz)
      if (d < bestD) {
        bestD = d
        best = [ix, iy]
      }
    }
  }
  return best
}
const fireCell = nearestReachable(-6, -4, (ix, iy, idx) => distExit[idx] < 6)
if (!fireCell) throw new Error('no reachable cell for fire source')

// 5) 人员出生点：按 6 个房间 + 走廊取样，确定性、唯一、非火源 5 格内
const targetRooms = [
  [-7, -4.5], [-7, 4.5], [-3, -4.5], [-3, 4.5], [3, -4.5], [3, 4.5],
  [7, -4.5], [7, 4.5], [0, 0]
]
const spawnCells = []
const used = new Set()
outer: for (const [wx, wz] of targetRooms) {
  let added = 0
  for (let r = 0; r < 12 && added < 3; r++) {
    for (const [ox, oz] of [[0, 0], [1, 0], [0, 1], [-1, 0], [0, -1], [1, 1], [-1, -1]]) {
      const c = nearestReachable(wx + (ox * r) / 2, wz + (oz * r) / 2, (ix, iy, idx) => {
        return used.has(idx) || Math.hypot(ix - fireCell[0], iy - fireCell[1]) < 6
      })
      if (c && !used.has(at(c[0], c[1]))) {
        used.add(at(c[0], c[1]))
        spawnCells.push(c)
        added++
        if (added >= 3) break
      }
    }
  }
  if (spawnCells.length >= 27) break outer
}
spawnCells.push(fireCell.length ? nearestReachable(0, -1, (ix, iy, idx) => used.has(idx) || Math.hypot(ix - fireCell[0], iy - fireCell[1]) < 5) : [0, 0])
const cleanSpawn = spawnCells.filter(Boolean)
const agentCount = cleanSpawn.length

// 6) ASCII 预览 + 连通性报告（stderr）
const lines = []
for (let iy = 0; iy < NY; iy++) {
  let line = ''
  for (let ix = 0; ix < NX; ix++) {
    const idx = at(ix, iy)
    if (exitSet.has(idx)) line += 'E'
    else if (wall[idx]) line += '#'
    else if (!reach[idx]) line += '?'
    else if (ix === fireCell[0] && iy === fireCell[1]) line += 'F'
    else if (used.has(idx)) line += 'S'
    else line += '.'
  }
  lines.push(line)
}
console.error(lines.join('\n'))
console.error(`grid ${NX}x${NY}@${CELL}m, exits=${exitDefs.length}, reachable=${reach.reduce((a, b) => a + b, 0)}, fire=${fireCell}, agents=${agentCount}`)

// 7) 输出 geometry.json（blender-plan-v1）
const obstacleRows = []
for (let iy = 0; iy < NY; iy++) {
  let row = ''
  for (let ix = 0; ix < NX; ix++) row += wall[at(ix, iy)] ? '1' : '0'
  obstacleRows.push(row)
}
const geometry = {
  schema: 'blender-plan-v1',
  sourceModel: path.basename(glbPath),
  modelUrl: MODEL_URL,
  storey: STOREY,
  cellSizeM: CELL,
  originM: [BX0, BZ0],
  nx: NX,
  ny: NY,
  obstacles: obstacleRows,
  exits: exitDefs.map((e) => ({ exitId: e.exitId, label: e.label, cells: e.cells })),
  fireCell,
  spawnCells: cleanSpawn
}
fs.writeFileSync(geometryOut, JSON.stringify(geometry, null, 2) + '\n', 'utf8')

// 8) 输出 scenario.json（冻结 schema 1.0.0，不新增字段：bimPath 指向几何 sidecar）
const scenario = {
  scenarioId: SCENARIO_ID,
  schemaVersion: '1.0.0',
  building: {
    bimFormat: 'json-geometry-v1',
    origin: [0.0, 0.0, 0.0],
    gridMax: [500, 500],
    bimPath: path.basename(geometryOut),
    storey: STOREY
  },
  grid: { nx: NX, ny: NY, cellSizeM: CELL },
  fireSources: [{ startTime: 0.0, heatReleaseRate: 1000.0, cell: fireCell }],
  fire: { fireBlockThreshold: 0.5, spreadRate: 1.0 },
  smoke: {
    model: 'simplified-v1',
    diffusionCoeff: 0.2,
    decayRate: 0.001,
    smokeYield: 0.1,
    maxConcentration: 1000000.0
  },
  agents: {
    count: agentCount,
    seed: 20261225,
    moduleId: 'default',
    spawnMode: 'explicit',
    spawnCells: cleanSpawn
  },
  exits: exitDefs.map((e) => ({ exitId: e.exitId, width: e.width, enabled: true, cells: e.cells })),
  simulation: {
    maxSteps: 1500,
    maxTime: 1200.0,
    timeStep: 0.1,
    maxExits: 20,
    flowfieldMemoryBudgetMB: 100,
    agentMemoryBudgetMB: 50
  },
  outputs: { metrics: [], trajectoryInterval: 1.0, exitFlowWindowSeconds: 10.0, logInfoSampleRate: 1.0 }
}
fs.writeFileSync(scenarioOut, JSON.stringify(scenario, null, 2) + '\n', 'utf8')
console.error('wrote', scenarioOut, 'and', geometryOut)