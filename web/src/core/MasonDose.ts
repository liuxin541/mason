/**
 * 剂量 / 影子基线纯计算块（V3-3 从旧页 6393–6458 逐行迁移）。
 *
 * 约定（与既有 DoseMathTest 的契约一致）：
 *  - 下方两个带 @license 的注释是起止标记（MASON-DOSE 起 / 止），之间是整段纯计算；
 *    两个标记都带 @license，esbuild `legalComments: 'inline'` 才会把它们留在压缩产物里；
 *  - 块内不引用任何 DOM / window / 页面全局变量，只用 ECMAScript 标准对象；
 *  - 标记外的采样/绘图/读数一律委托 `MasonDose.*`，口径只留一份。
 *
 * 注意：标记内不能写 `export`（测试会把块原文拼进 node 脚本直接求值），所以块内是
 * `const MasonDose = (globalThis.MasonDose = (() => {...})())`，导出语句放在标记之后。
 * 写 `globalThis.MasonDose` 是因为压缩会改短模块内局部名、但不会改属性名：测试从产物截块后
 * 在 node 里仍能用 `MasonDose` 取到同一份实现（bare 名会解析到全局属性）。
 * 本文件其余注释不要再出现起止标记的字面量（测试要求标记在页面里唯一）。
 */

/*! MASON_DOSE_BEGIN @license */
// 同时挂到 globalThis.MasonDose：产物压缩会把模块内局部名改短，globalThis 属性名不改，
// DoseMathTest 从产物截出本块后仍可直接以 MasonDose 引用（node 里 bare 名解析到全局属性）。
const MasonDose = ((globalThis as unknown as { MasonDose?: MasonDoseApi }).MasonDose = (function () {
  const MAX = 2000

  function smokeAt(d: DoseStateLike | null | undefined, p: number[]): number {
    const layers = d && d.smoke
    if (!layers || !layers.length) return 0
    const xn = (layers[0] && layers[0].length) || 0
    const yn = (xn && layers[0][0] && layers[0][0].length) || 0
    if (!xn || !yn) return 0
    const st = d!.stride || 1
    // smoke 的内存布局是 smoke[z][x][y]（先 x 后 y），person 是 [x, y, z]
    const xi = Math.min(xn - 1, Math.max(0, Math.floor((p[0] || 0) / st)))
    const yi = Math.min(yn - 1, Math.max(0, Math.floor((p[1] || 0) / st)))
    const zi = Math.min(layers.length - 1, Math.max(0, Math.floor(p[2] || 0)))
    const row = layers[zi] && layers[zi][xi]
    if (!row) return 0
    const v = row[yi]
    return typeof v === 'number' ? v : 0
  }

  // 单步增量：对在场者逐个取所在格浓度求和。persons 只含在场者（已逃出者后端不再上报）
  function stepSum(d: DoseStateLike | null | undefined): { sum: number; head: number } {
    const ps: number[][] = (d && d.persons) || []
    let sum = 0
    let head = 0
    for (let i = 0; i < ps.length; i++) {
      const p = ps[i]
      if (!p) continue
      sum += smokeAt(d, p)
      head++
    }
    return { sum: sum, head: head }
  }

  // 变更前的斜率（剂量/步）：从 idx 往前找跨度至少 minSpan 步的点做差分；
  // 都够不着就退到最早一个采样点（此时跨度为真实可用跨度），slope<=0 归零。
  function slopeBefore(samples: DoseSampleLike[] | null | undefined, idx: number, minSpan: number): number {
    const b = samples && samples[idx]
    if (!b) return 0
    let j = idx - 1
    while (j > 0 && b.step - samples![j].step < minSpan) j--
    const a = samples![j]
    if (!a || b.step <= a.step) return 0
    const s = (b.dose - a.dose) / (b.step - a.step)
    return s > 0 ? s : 0
  }

  // 影子基线：从分叉点按变更前斜率外推
  function shadowAt(fork: DoseForkLike | null | undefined, step: number): number | null {
    if (!fork) return null
    return fork.dose + fork.slope * (step - fork.step)
  }

  // 影子偏差百分比；基准为 0 时不出百分比（返回 0 由调用方决定是否显示）
  function shadowPct(dose: number, base: number): number {
    return base > 0 ? ((dose - base) / base) * 100 : 0
  }

  return {
    MAX: MAX,
    smokeAt: smokeAt,
    stepSum: stepSum,
    slopeBefore: slopeBefore,
    shadowAt: shadowAt,
    shadowPct: shadowPct
  }
})())
// 占位副作用语句：让 rollup 保留 END 标记（写在语句内部；挂在被摇掉的 export 上的注释会被一起删）
;(globalThis as unknown as { __masonDoseEnd?: boolean }).__masonDoseEnd = /*! MASON_DOSE_END @license */ true
export { MasonDose }

export interface DoseSampleLike {
  step: number
  dose: number
  rate?: number
  head?: number
}

export interface DoseForkLike {
  step: number
  dose: number
  slope: number
  label?: string
}

export interface DoseStateLike {
  step?: number
  stride?: number
  smoke?: number[][][]
  persons?: number[][]
  [k: string]: unknown
}

export interface MasonDoseApi {
  MAX: number
  smokeAt(d: DoseStateLike | null | undefined, p: number[]): number
  stepSum(d: DoseStateLike | null | undefined): { sum: number; head: number }
  slopeBefore(samples: DoseSampleLike[] | null | undefined, idx: number, minSpan: number): number
  shadowAt(fork: DoseForkLike | null | undefined, step: number): number | null
  shadowPct(dose: number, base: number): number
}