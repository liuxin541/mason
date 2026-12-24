<script setup lang="ts">
/**
 * V3-0 脚手架壳：只验证「Vite + Vue3 + TS + three 本地打包 → 单文件 → 两个引擎都能服务 → 能轮询 /state」。
 * 现有页面的 DOM 契约（id/class/文案）在 V3-1 起逐块迁入，本壳阶段不承载业务面板。
 */
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { mountStage, type StageHandle } from '@/render3d/scene'
import { sim, startSimPolling, stopSimPolling } from '@/stores/sim'
import { MasonDose } from '@/core/doseProbe'

const canvasRef = ref<HTMLCanvasElement | null>(null)
// 让 doseProbe 进产物（V3-0 spike：验证 /*! MASON_DOSE_BEGIN */ 注释标记在压缩产物中保留，供 DoseMathTest 截取）
const probe = MasonDose.add(1, 2)
let stage: StageHandle | null = null

onMounted(() => {
  if (canvasRef.value) stage = mountStage(canvasRef.value)
  startSimPolling()
})

onBeforeUnmount(() => {
  stopSimPolling()
  stage?.dispose()
  stage = null
})
</script>

<template>
  <div class="v3-app" :data-probe="probe">
    <header class="v3-topbar">
      <b style="font-size: 14px">🔥 火灾疏散仿真</b>
      <span class="v3-metric">Vue 3 脚手架（V3-0）</span>
      <span class="v3-spacer" />
      <span class="v3-metric">步 <b>{{ sim.step }}</b></span>
      <span class="v3-metric">在场 <b>{{ sim.active }}</b> / 总 <b>{{ sim.total }}</b></span>
      <span class="v3-conn" :class="sim.connected ? 'ok' : 'err'">
        {{ sim.connected ? '已连接引擎' : sim.lastError ? '未连接：' + sim.lastError : '连接中…' }}
      </span>
    </header>
    <main class="v3-main">
      <div class="v3-stage">
        <canvas id="simCanvas" ref="canvasRef" />
      </div>
      <aside class="v3-side">
        <h3>Vue 3 迁移脚手架 · V3-0</h3>
        <p>
          本页由 <code>web/</code> 工程（Vite + Vue 3 + TypeScript）打包为单文件；three.js 改从 npm 本地打包，
          不再依赖 unpkg CDN，断网可加载。
        </p>
        <p>
          当前仅渲染占位场景并轮询 <code>/state</code> 验证链路。控制栏、引擎设置、右侧 AI 面板
          （分析师 / 指挥员 / 场景生成）、3D 渲染、平面图与地图编辑器将在 V3-1 ~ V3-3 逐块迁入。
        </p>
      </aside>
    </main>
    <footer class="v3-footer">
      <span>V3-0 脚手架：构建 · 渲染 · 轮询链路验证</span>
    </footer>
  </div>
</template>