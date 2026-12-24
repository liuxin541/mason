/**
 * V3-4 性能埋点（只读、非响应式）：首屏 / TTI、帧循环、渲染统计、轮询次数。
 *
 * 目标：先量再改 —— 页面不额外发请求、不改业务行为，只把时间线打点到内存，调试时从
 * `window.__perfDebug()` 读快照（headless 冒烟断言同一份快照）。
 *
 * 时间原点 = performance.now() 的 timeOrigin（页面导航开始）。
 * 关键里程碑：
 *   script-start   模块开始执行
 *   vue-mounted   Vue 应用挂载完成（nextTick 后）
 *   stage-ready   three 渲染层构造完成（场景/相机/renderer 就绪）
 *   state-first   首次 /state 响应落地
 *   three-first-frame 首帧 renderer.render 完成
 *   tti           state-first 与 three-first-frame 都完成后（页面可交互：3D 有数据且已出图）
 */

export const marks: Record<string, number> = {}

function r1(n: number): number {
  return Math.round(n * 10) / 10
}

export function mark(name: string): void {
  if (!(name in marks)) marks[name] = r1(performance.now())
}

export function hasMark(name: string): boolean {
  return name in marks
}

/** TTI = 首批数据落地且渲染出首帧；两个条件都满足时记一次 */
export function tryMarkTTI(): void {
  if (hasMark('tti')) return
  if (hasMark('state-first') && hasMark('three-first-frame')) mark('tti')
}

// ---------------------------------------------------------------- 帧循环统计（由 stage 每秒汇报一次）
export interface FrameStats {
  fps: number
  avgMs: number
  p95Ms: number
  maxMs: number
  samples: number
  windows: number
}

export const frameStats: FrameStats = { fps: 0, avgMs: 0, p95Ms: 0, maxMs: 0, samples: 0, windows: 0 }

export function reportFrameWindow(fps: number, frameDurationsMs: number[]): void {
  frameStats.fps = Math.round(fps * 10) / 10
  frameStats.windows++
  if (frameDurationsMs.length === 0) return
  const sorted = frameDurationsMs.slice().sort((a, b) => a - b)
  let sum = 0
  for (const d of sorted) sum += d
  frameStats.avgMs = r1(sum / sorted.length)
  frameStats.p95Ms = r1(sorted[Math.min(sorted.length - 1, Math.floor(sorted.length * 0.95))])
  frameStats.maxMs = r1(sorted[sorted.length - 1])
  frameStats.samples = sorted.length
}

// ---------------------------------------------------------------- 渲染统计（renderer.info）
export interface RenderStats {
  calls: number
  triangles: number
  points: number
  lines: number
  frame: number
  geometries: number
  textures: number
}

export const renderStats: RenderStats = { calls: 0, triangles: 0, points: 0, lines: 0, frame: 0, geometries: 0, textures: 0 }

export function reportRender(r: Partial<RenderStats>): void {
  Object.assign(renderStats, r)
}

// ---------------------------------------------------------------- 轮询计数（由 scheduler 汇报）
export const pollStats: { runs: Record<string, number>; skipped: Record<string, number>; total: number } = {
  runs: {},
  skipped: {},
  total: 0
}

export function countPollRun(name: string): void {
  pollStats.runs[name] = (pollStats.runs[name] || 0) + 1
  pollStats.total++
}

export function countPollSkip(name: string): void {
  pollStats.skipped[name] = (pollStats.skipped[name] || 0) + 1
}

/** 调试快照（挂 window.__perfDebug） */
export function perfDebug(): Record<string, unknown> {
  return {
    marks: { ...marks },
    ttiMs: hasMark('tti') ? marks.tti : -1,
    firstFrameMs: hasMark('three-first-frame') ? marks['three-first-frame'] : -1,
    frame: { ...frameStats },
    render: { ...renderStats },
    polls: { total: pollStats.total, runs: { ...pollStats.runs }, skipped: { ...pollStats.skipped } },
    visibility: typeof document !== 'undefined' ? document.visibilityState : 'unknown'
  }
}

/** 测试用：清零轮询计数（冒烟里对比「非 AI 页签不轮询」用） */
export function resetPollCounts(): void {
  pollStats.runs = {}
  pollStats.skipped = {}
  pollStats.total = 0
}

// 模块加载即记脚本起点（越早 import 越接近导航开始）
mark('script-start')