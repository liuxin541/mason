<script setup lang="ts">
/**
 * V3-1 应用外壳：
 * 布局与旧页一致（container → top-bar → middle-area(canvas-container + right-panel) → control-bar），
 * 并挂 EngineModal。3D 场景仍是 V3-0 占位渲染（V3-2 替换为正式 three 渲染）。
 *
 * 轮询统一由 scheduler 调度：/state 1s、LLM 三面板各 2s；页面隐藏自动暂停，引擎切换后全部立即重跑。
 */
import { onBeforeUnmount, onMounted, ref } from 'vue'
import TopBar from '@/components/TopBar.vue'
import ControlBar from '@/components/ControlBar.vue'
import RightPanel from '@/components/RightPanel.vue'
import EngineModal from '@/components/EngineModal.vue'
import { mountStage, type StageHandle } from '@/render3d/scene'
import { pollStateOnce } from '@/stores/sim'
import { pollAnalystOnce, pollCommanderOnce, pollGeneratorOnce } from '@/stores/llm'
import { registerTask, startScheduler, stopScheduler } from '@/stores/scheduler'
import { engRestore } from '@/stores/engine'

const canvasRef = ref<HTMLCanvasElement | null>(null)
let stage: StageHandle | null = null

onMounted(() => {
  if (canvasRef.value) stage = mountStage(canvasRef.value)

  registerTask({ name: 'state', intervalMs: 1000, fn: pollStateOnce })
  registerTask({ name: 'analyst', intervalMs: 2000, fn: pollAnalystOnce })
  registerTask({ name: 'commander', intervalMs: 2000, fn: pollCommanderOnce })
  registerTask({ name: 'generator', intervalMs: 2000, fn: pollGeneratorOnce })
  // ★ 恢复上次选中的引擎（必须在首次 pollState 之前）
  engRestore()
  startScheduler()
})

onBeforeUnmount(() => {
  stopScheduler()
  stage?.dispose()
  stage = null
})
</script>

<template>
  <div class="container">
    <TopBar />
    <div class="middle-area">
      <div class="canvas-container">
        <canvas id="simCanvas" ref="canvasRef"></canvas>
        <div
          id="loadingTip"
          style="position: absolute; top: 50%; left: 50%; transform: translate(-50%, -50%); color: #888; pointer-events: none;"
        >
          加载3D引擎中...
        </div>
        <div id="walk-hint">按 <span class="key">V</span> 进入飞行模式</div>
        <div id="crosshair"></div>
      </div>
      <RightPanel />
    </div>
    <ControlBar />
    <EngineModal />
  </div>
</template>