import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import { viteSingleFile } from 'vite-plugin-singlefile'
import { resolve, dirname } from 'node:path'
import { fileURLToPath } from 'node:url'

const root = dirname(fileURLToPath(import.meta.url))
// dev 代理目标：默认新引擎 8089；VITE_ENGINE_URL=http://127.0.0.1:8088 可切老引擎验降级路径
const engine = process.env.VITE_ENGINE_URL || 'http://127.0.0.1:8089'
const proxyPaths = [
  '/state', '/command', '/llm', '/loadScenario', '/listMaps', '/components', '/environment',
  '/reconfigure', '/compare', '/compareMatrix', '/cancelMatrix', '/smokeVolume', '/bimGeometry',
  '/scenarios', '/modules', '/guidance', '/blockExit', '/hold', '/setBoundary', '/setFireSources',
  '/saveMap', '/uploadMapImage', '/ifc_output'
]
const proxy = Object.fromEntries(proxyPaths.map(p => [p, { target: engine, changeOrigin: true }]))

export default defineConfig({
  root,
  base: './',
  plugins: [vue(), viteSingleFile({ removeViteModuleLoader: true })],
  resolve: {
    alias: { '@': resolve(root, 'src') }
  },
  build: {
    // 产物先落 web/dist；由 scripts/emit.mjs 复制到 classpath 资源目录（正式）或留存（--stage）
    outDir: resolve(root, 'dist'),
    emptyOutDir: true,
    target: 'es2022',
    cssCodeSplit: false,
    assetsInlineLimit: 100_000_000,
    sourcemap: false,
    minify: 'esbuild',
    chunkSizeWarningLimit: 4096,
    rollupOptions: {
      input: resolve(root, 'fireescape.html'),
      output: { inlineDynamicImports: true }
    }
  },
  esbuild: {
    // DoseMathTest 需要从产物里截取 /*! MASON_DOSE_BEGIN ... */ 块；inline 让 esbuild 保留带 @license 的注释
    legalComments: 'inline'
  },
  server: { port: 5173, proxy }
})