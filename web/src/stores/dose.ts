/**
 * 剂量曲线 + 影子基线（V3-3 从旧页 6369–6635 迁移）。
 *
 * 口径：每步对每个在场人员取其所在格的烟浓度并求和（Σ c），逐步累加 = 人·浓度·步。
 * 影子基线 = 以「最后一次参数变更」为分叉点，用变更前 10 个采样的平均斜率外推，
 * 回答「如果不动参数，剂量本该长成什么样」；分叉后实线与虚线的开口就是这次干预的净效果。
 *
 * 大数组（samples，最多 2000 点）与分叉点放模块级普通变量，不进 Vue 响应式；
 * 组件通过 `dose.tick`（每次采样/打点 +1）触发重绘 —— 等价旧页每次 doseSample 直接调 drawDoseChart()。
 */
import { reactive } from 'vue'
import { MasonDose, type DoseForkLike, type DoseSampleLike, type DoseStateLike } from '@/core/MasonDose'
import { addLog } from '@/stores/ui'

/** 曲线只画最近 240 步，早期点留在数组里 */
export const DOSE_WINDOW = 240

let samples: DoseSampleLike[] | null = null
let lastSampledStep = -1
let acc = 0
let fork: (DoseForkLike & { label: string }) | null = null

export const dose = reactive({
  /** 采样序号：每次新增采样 / 变更点都 +1，驱动曲线重绘 */
  tick: 0,
  n: 0,
  lastStep: -1,
  lastDose: 0,
  lastRate: 0,
  lastHead: 0,
  hasFork: false,
  forkLabel: '',
  forkStep: -1,
  /** 读数行文本（旧页 #doseStat） */
  statText: '等待采样…'
})

export function fmtDose(v: number): string {
  if (!isFinite(v)) return '--'
  if (Math.abs(v) >= 10000) return Math.round(v).toLocaleString('en-US')
  if (Math.abs(v) >= 100) return String(Math.round(v))
  return v.toFixed(1)
}

export function getDoseSamples(): DoseSampleLike[] | null {
  return samples
}

export function getDoseFork(): (DoseForkLike & { label: string }) | null {
  return fork
}

export function getDoseLastStep(): number {
  return dose.lastStep
}

function updateDoseStat(): void {
  if (!samples || !samples.length) {
    dose.statText = '等待采样…'
    return
  }
  const last = samples[samples.length - 1]
  let txt = '剂量 ' + fmtDose(last.dose) + ' ｜ 本步 ' + fmtDose(last.rate || 0) + ' ｜ ' + (last.head || 0) + ' 人'
  if (fork) {
    const base = MasonDose.shadowAt(fork, last.step)
    if (base != null) {
      const diff = last.dose - base
      const pct = MasonDose.shadowPct(last.dose, base)
      txt += ' ｜ 影子 ' + fmtDose(base) + (base > 0 ? '（' + (diff >= 0 ? '+' : '') + pct.toFixed(1) + '%）' : '')
    }
  }
  dose.statText = txt
}

/** 每次 /state 到达调用一次（同一步重复轮询只记一次） */
export function doseSample(d: DoseStateLike | null | undefined): void {
  if (!d || typeof d.step !== 'number') return
  if (!samples) {
    samples = []
    lastSampledStep = -1
    acc = 0
  }
  if (d.step === lastSampledStep) return
  lastSampledStep = d.step
  const s = MasonDose.stepSum(d)
  acc += s.sum
  samples.push({ step: d.step, dose: acc, rate: s.sum, head: s.head })
  while (samples.length > MasonDose.MAX) samples.shift()
  dose.n = samples.length
  dose.lastStep = d.step
  dose.lastDose = acc
  dose.lastRate = s.sum
  dose.lastHead = s.head
  updateDoseStat()
  dose.tick++
}

/** 变更前的平均斜率（剂量/步），口径见 MasonDose.slopeBefore（跨度至少 8 步） */
export function doseSlopeBefore(idx: number): number {
  return MasonDose.slopeBefore(samples, idx, 8)
}

/** 在当前最后一步打变更点（参数预设应用后 / 手动标点） */
export function doseMarkFork(label?: string): void {
  if (!samples) {
    samples = []
    lastSampledStep = -1
    acc = 0
  }
  if (!samples.length) {
    addLog('剂量曲线还没采到点，等仿真跑几步再标变更点', 'warn')
    return
  }
  const last = samples[samples.length - 1]
  fork = {
    step: last.step,
    dose: last.dose,
    slope: doseSlopeBefore(samples.length - 1),
    label: label || '参数变更'
  }
  dose.hasFork = true
  dose.forkLabel = fork.label
  dose.forkStep = fork.step
  updateDoseStat()
  dose.tick++
}

/** 调试/自动化只读出口（等价旧页 window.__doseDebug） */
export function doseDebug(): {
  n: number
  tail: DoseSampleLike[] | null
  first: DoseSampleLike | null
  fork: DoseForkLike | null
} {
  return {
    n: samples ? samples.length : -1,
    tail: samples ? samples.slice(-3) : null,
    first: samples && samples.length ? samples[0] : null,
    fork: fork
  }
}

/** 当前挂载的剂量曲线画布（组件 onMounted 注册；右栏切回「干预台」时按新宽度重画） */
let doseCanvas: HTMLCanvasElement | null = null

export function setDoseCanvas(el: HTMLCanvasElement | null): void {
  doseCanvas = el
}

export function redrawDoseChart(): void {
  drawDoseChart(doseCanvas)
}

/**
 * 绘制剂量曲线（旧页 drawDoseChart 逐行迁移）：
 * 实线 = 累计剂量；虚线 = 影子基线；竖线 + 标签 = 参数变更点；只画最近 DOSE_WINDOW 步。
 * 位图尺寸跟随容器实际宽度 × dpr，切页/改窗口后不被 CSS 拉伸糊掉。
 */
export function drawDoseChart(cv: HTMLCanvasElement | null | undefined): void {
  if (!cv) return
  const ctx = cv.getContext('2d')
  if (!ctx) return
  const dpr = window.devicePixelRatio || 1
  const cssW = Math.max(220, Math.round(cv.clientWidth || 440))
  const cssH = 120
  if (cv.width !== Math.round(cssW * dpr) || cv.height !== Math.round(cssH * dpr)) {
    cv.width = Math.round(cssW * dpr)
    cv.height = Math.round(cssH * dpr)
  }
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0)
  const W = cssW
  const H = cssH
  ctx.clearRect(0, 0, W, H)
  ctx.fillStyle = '#0f0f14'
  ctx.fillRect(0, 0, W, H)
  const padL = 46
  const padR = 8
  const padT = 10
  const padB = 16
  if (!samples || samples.length < 2) {
    ctx.fillStyle = '#666'
    ctx.font = '11px sans-serif'
    ctx.fillText('等待采样…', padL, H / 2)
    return
  }
  const lastStep = samples[samples.length - 1].step
  const firstStep = Math.max(samples[0].step, lastStep - DOSE_WINDOW)
  const win: DoseSampleLike[] = []
  for (let i = 0; i < samples.length; i++) {
    if (samples[i].step >= firstStep) win.push(samples[i])
  }
  const span = Math.max(1, lastStep - firstStep)
  // 纵向范围：实线最大值与影子基线终点，留 8% 余量
  let vmax = 0
  win.forEach((s) => {
    if (s.dose > vmax) vmax = s.dose
  })
  if (fork && fork.step >= firstStep) {
    const bv = MasonDose.shadowAt(fork, lastStep)
    if (bv != null && bv > vmax) vmax = bv
  }
  if (vmax <= 0) vmax = 1
  vmax *= 1.08
  const X = (s: number): number => padL + ((s - firstStep) / span) * (W - padL - padR)
  const Y = (v: number): number => H - padB - (v / vmax) * (H - padT - padB)
  // 横向网格 + 纵轴刻度
  ctx.strokeStyle = '#26262e'
  ctx.fillStyle = '#777'
  ctx.font = '9px sans-serif'
  ctx.lineWidth = 1
  for (let g = 0; g <= 2; g++) {
    const v = (vmax * g) / 2
    const y = Y(v)
    ctx.beginPath()
    ctx.moveTo(padL, y)
    ctx.lineTo(W - padR, y)
    ctx.stroke()
    ctx.fillText(fmtDose(v), 3, y + 3)
  }
  // 影子基线（虚线）
  if (fork && fork.step >= firstStep - span) {
    const x0 = X(Math.max(firstStep, fork.step))
    const y0 = Y(MasonDose.shadowAt(fork, Math.max(firstStep, fork.step)) ?? 0)
    const x1 = X(lastStep)
    const y1 = Y(MasonDose.shadowAt(fork, lastStep) ?? 0)
    ctx.save()
    ctx.setLineDash([4, 3])
    ctx.strokeStyle = '#e0b040'
    ctx.lineWidth = 1.2
    ctx.beginPath()
    ctx.moveTo(x0, y0)
    ctx.lineTo(x1, y1)
    ctx.stroke()
    ctx.restore()
  }
  // 实线：累计剂量
  ctx.strokeStyle = '#4fd1c5'
  ctx.lineWidth = 1.6
  ctx.beginPath()
  win.forEach((s, i) => {
    const x = X(s.step)
    const y = Y(s.dose)
    if (i === 0) ctx.moveTo(x, y)
    else ctx.lineTo(x, y)
  })
  ctx.stroke()
  // 变更点竖线 + 标签
  if (fork && fork.step >= firstStep && fork.step <= lastStep) {
    const x = X(fork.step)
    ctx.strokeStyle = '#f472b6'
    ctx.setLineDash([2, 2])
    ctx.beginPath()
    ctx.moveTo(x, padT)
    ctx.lineTo(x, H - padB)
    ctx.stroke()
    ctx.setLineDash([])
    ctx.fillStyle = '#f472b6'
    ctx.font = '9px sans-serif'
    const label = fork.label + ' @' + fork.step
    const tw = ctx.measureText(label).width
    const lx = Math.min(W - padR - tw - 2, Math.max(padL + 1, x + 3))
    ctx.fillText(label, lx, padT + 8)
  }
  // 横轴：起止步
  ctx.fillStyle = '#666'
  ctx.font = '9px sans-serif'
  ctx.fillText('步 ' + firstStep, padL, H - 4)
  const endLabel = String(lastStep)
  ctx.fillText(endLabel, W - padR - ctx.measureText(endLabel).width, H - 4)
}