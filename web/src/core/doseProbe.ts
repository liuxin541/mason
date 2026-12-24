/**
 * V3-0 剂量块截取 spike（供 V3-3 正式迁移 MasonDose 前验证打包链路）：
 *
 * 背景：`DoseMathTest` 会从 classpath 页面里按 `/* MASON_DOSE_BEGIN` … `/* MASON_DOSE_END *\/`
 * 截出整段纯计算块，拼断言脚本丢给 node 求值。要求打包（esbuild 压缩）后这段注释标记仍在产物里。
 * 约定：标记写成 `/*! ... @license *\/`（esbuild `legalComments: 'inline'` 会保留），
 * 这段块内**不得引用 DOM / window / 页面状态**，只能纯函数。
 */

/*! MASON_DOSE_BEGIN @license */
export const MasonDose = {
  add(a: number, b: number): number {
    return a + b
  }
}
/*! MASON_DOSE_END */