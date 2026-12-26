/**
 * V3-12：把教学楼四层模型驱动平面合成为一张「全楼同场」折展网格。
 *
 * 做法（不改内核，Grid2D 仍是单张 2D 网格）：
 *   - 每层 51×31 平面依次纵向铺开（F1 在 0..30 行，F2 在 31..61 行 …），左右各留 4 列边距；
 *   - 左侧边距列 1/2、右侧边距列 55/56 作为两条贯通四层的「楼梯井」竖直通道；
 *   - 每层楼梯间外侧（局部第 23..25 行）开 3 格宽口子把楼梯间接到楼梯井，F1 也补开楼梯间→教室的门洞；
 *   - 出口沿用 F1 的 4 个外门；火源取 F1 原房间火源；出生点为四层各自 28 人（共 112 人）。
 *
 * 这样 112 人同场仿真：上层人员经楼梯井逐层下行、共用首层出口，楼梯井与出口拥堵是内核真实涌现的；
 * 局限是「竖直楼层被展开到 2D」，楼梯井是 2 格宽竖直通道，不是真 3D 网格。
 *
 * 用法：node web/scripts/glb-floor-all.mjs <scenarios/bim 目录>
 */
import fs from 'fs'
import path from 'path'

const dir = process.argv[2] || 'scenarios/bim'
const LOCAL_NX = 51
const LOCAL_NY = 31
const ML = 4 // 左侧边距列数（local x=0 → global x=4）
const NX = LOCAL_NX + 8 // 59：左侧 4 列 + 主体 51 列 + 右侧 4 列
const NY = LOCAL_NY * 4 // 124
const CELL = 0.5

const FLOORS = [
  { n: 1, base: 'teaching-building' },
  { n: 2, base: 'teaching-building-l2' },
  { n: 3, base: 'teaching-building-l3' },
  { n: 4, base: 'teaching-building-l4' }
]

const geos = FLOORS.map((f) => {
  const p = path.join(dir, f.base + '.geometry.json')
  return { ...f, geo: JSON.parse(fs.readFileSync(p, 'utf8')), scen: JSON.parse(fs.readFileSync(path.join(dir, f.base + '.json'), 'utf8')) }
})

const wall = new Uint8Array(NX * NY).fill(1)
const at = (x, y) => y * NX + x
const pass = (x, y) => {
  if (x >= 0 && x < NX && y >= 0 && y < NY) wall[at(x, y)] = 0
}

// 左右两条贯通四层的楼梯井（2 格宽）
for (let y = 0; y < NY; y++) {
  pass(1, y)
  pass(2, y)
  pass(55, y)
  pass(56, y)
}

const spawns = []
for (const f of geos) {
  const baseY = (f.n - 1) * LOCAL_NY
  const rows = f.geo.obstacles
  if (!rows || rows.length !== LOCAL_NY) throw new Error(f.base + ': bad obstacles rows')
  for (let iy = 0; iy < LOCAL_NY; iy++) {
    const row = rows[iy]
    if (row.length !== LOCAL_NX) throw new Error(f.base + ': bad row length at ' + iy)
    for (let ix = 0; ix < LOCAL_NX; ix++) {
      if (row.charAt(ix) === '0') pass(ix + ML, baseY + iy)
    }
  }
  // 楼梯间与楼梯井连接：局部第 23..25 行，左 2..11 / 右 47..56（含 ix7 / ix43 门洞）
  for (let iy = 23; iy <= 25; iy++) {
    for (let x = 2; x <= 11; x++) pass(x, baseY + iy)
    for (let x = 47; x <= 56; x++) pass(x, baseY + iy)
  }
  for (const c of f.geo.spawnCells || []) {
    spawns.push([c[0] + ML, c[1] + baseY])
  }
}

// 出口：沿用 F1 的四个外门（平移 x+4）
const f1 = geos[0]
const exitWidths = {}
for (const e of f1.scen.exits || []) exitWidths[e.exitId] = e.width
const exits = (f1.geo.exits || []).map((e) => ({
  exitId: e.exitId,
  label: e.label,
  cells: e.cells.map((c) => [c[0] + ML, c[1]])
}))

const fire = [f1.geo.fireCell[0] + ML, f1.geo.fireCell[1]]

const obstacleRows = []
for (let y = 0; y < NY; y++) {
  let s = ''
  for (let x = 0; x < NX; x++) s += wall[at(x, y)] ? '1' : '0'
  obstacleRows.push(s)
}

const geometry = {
  schema: 'blender-plan-v1',
  sourceModel: f1.geo.sourceModel,
  modelUrl: f1.geo.modelUrl,
  storey: 'L1-L4',
  cellSizeM: CELL,
  originM: [-12.75, -7.75],
  nx: NX,
  ny: NY,
  folded: true,
  foldedLayout: {
    floors: FLOORS.map((f) => ({ floor: f.n, y0: (f.n - 1) * LOCAL_NY, y1: f.n * LOCAL_NY })),
    stairWells: [
      { x: 1, y: 0, w: 2, h: NY, label: '左侧楼梯井' },
      { x: 55, y: 0, w: 2, h: NY, label: '右侧楼梯井' }
    ]
  },
  obstacles: obstacleRows,
  exits: exits.map((e) => ({ exitId: e.exitId, label: e.label, cells: e.cells })),
  fireCell: fire,
  spawnCells: spawns
}
const geoOut = path.join(dir, 'teaching-building-all.geometry.json')
fs.writeFileSync(geoOut, JSON.stringify(geometry, null, 2) + '\n', 'utf8')

const scenario = {
  scenarioId: 'teaching-building-all',
  schemaVersion: '1.0.0',
  building: {
    bimFormat: 'json-geometry-v1',
    origin: [0.0, 0.0, 0.0],
    gridMax: [500, 500],
    bimPath: path.basename(geoOut),
    storey: 'L1-L4'
  },
  grid: { nx: NX, ny: NY, cellSizeM: CELL },
  // 折展网格的楼梯井是开放竖直通道：若开烟/开火，烟与火会沿楼梯井灌满整栋楼，
  // 上层人员会被火场截断而长期 stuck（实测 85/112 stuck），掩盖「楼梯/出口流量耦合」目标。
  // 这里显式关闭火源与烟气（fireSources=[]、smoke=none），只验证全楼同场疏散联动；
  // 单层火/烟仍保留在 teaching-building*.json 中，整栋含烟火需等真 3D/楼梯间防烟建模。
  fireSources: [],
  fire: { fireBlockThreshold: 0.5, spreadRate: 1.0 },
  smoke: { model: 'none' },
  // 折展场景 112 人集中到 4 个首层外门，出口附近必然出现同格 2 人；默认 exitChooser 的
  // 路径平均拥堵项会让「近但挤」的短路径评分高于「远但空」的长路径，导致少数人到门口后来回折返
  // （实测 14/112 人卡在门口振荡）。这里显式关闭出口评分中的拥堵项与从众项，只按流场距离选口，
  // 排队与出口吞吐仍由 cellCapacity / ExitFlowModel 真实约束（拥堵体现在时间上，不改变选口）。
  behavior: { herdingWeight: 0.0 },
  pathing: { crowdWeight: 0.0 },
  agents: {
    count: spawns.length,
    seed: 20261225,
    moduleId: 'default',
    spawnMode: 'explicit',
    spawnCells: spawns
  },
  exits: exits.map((e) => ({ exitId: e.exitId, width: exitWidths[e.exitId] || 1.6, enabled: true, cells: e.cells })),
  simulation: {
    maxSteps: 9000,
    maxTime: 1200.0,
    timeStep: 0.1,
    maxExits: 20,
    flowfieldMemoryBudgetMB: 100,
    agentMemoryBudgetMB: 50
  },
  outputs: { metrics: [], trajectoryInterval: 1.0, exitFlowWindowSeconds: 10.0, logInfoSampleRate: 1.0 }
}
const scenOut = path.join(dir, 'teaching-building-all.json')
fs.writeFileSync(scenOut, JSON.stringify(scenario, null, 2) + '\n', 'utf8')

// 连通性自检：从 4 个出口 BFS，确认 112 个出生点全部可达
const reach = new Uint8Array(NX * NY)
const q = []
for (const e of exits) {
  for (const [x, y] of e.cells) {
    const idx = at(x, y)
    if (!wall[idx] && !reach[idx]) {
      reach[idx] = 1
      q.push(idx)
    }
  }
}
for (let qi = 0; qi < q.length; qi++) {
  const cur = q[qi]
  const x = cur % NX
  const y = Math.floor(cur / NX)
  for (const [dx, dy] of [[1, 0], [-1, 0], [0, 1], [0, -1]]) {
    const nx = x + dx
    const ny = y + dy
    if (nx < 0 || ny < 0 || nx >= NX || ny >= NY) continue
    const ni = at(nx, ny)
    if (wall[ni] || reach[ni]) continue
    reach[ni] = 1
    q.push(ni)
  }
}
let spawnReachable = 0
for (const [x, y] of spawns) if (reach[at(x, y)]) spawnReachable++
let walls = 0
for (let i = 0; i < wall.length; i++) if (wall[i]) walls++
const unreachableSpawns = spawns.filter(([x, y]) => !reach[at(x, y)])
console.error(
  `folded grid ${NX}x${NY}@${CELL}m, walls=${walls}, exits=${exits.length}, fire=${fire}, agents=${spawns.length}, reachableSpawns=${spawnReachable}/${spawns.length}`
)
if (unreachableSpawns.length) {
  console.error('UNREACHABLE spawns:', JSON.stringify(unreachableSpawns.slice(0, 10)))
  process.exit(1)
}
console.error('wrote', scenOut, 'and', geoOut)