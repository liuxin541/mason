/**
 * 把 web/dist/fireescape.html 写到真正被引擎服务的位置。
 *
 * 默认（`npm run build`）：覆盖
 *   mason/src/main/resources/com/masonfire/server/fireescape.html（classpath 唯一来源，入库）
 * `--stage`（`npm run build:stage`）：只留在 web/dist，不碰正式页面 —— 迁移期灰度验证用
 *   （两引擎均支持 -Dfireescape.webpage=<路径> 指到这份灰度产物，做 A/B 对比）。
 */
import { copyFileSync, existsSync, statSync } from 'node:fs'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const webRoot = resolve(dirname(fileURLToPath(import.meta.url)), '..')
const src = resolve(webRoot, 'dist/fireescape.html')
const dst = resolve(webRoot, '../mason/src/main/resources/com/masonfire/server/fireescape.html')
const stageOnly = process.argv.includes('--stage')

if (!existsSync(src)) {
  console.error('[emit] 未找到构建产物: ' + src)
  process.exit(1)
}
const size = statSync(src).size
if (stageOnly) {
  console.log(`[emit] stage 模式：产物留存 ${src}（${(size / 1024).toFixed(1)} KB），未覆盖正式页面`)
} else {
  copyFileSync(src, dst)
  console.log(`[emit] 已写入 ${dst}（${(size / 1024).toFixed(1)} KB）`)
}