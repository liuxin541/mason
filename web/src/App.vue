<script setup lang="ts">
/**
 * V3-1 应用外壳（V3-2 接入正式 three 渲染层）：
 * 布局与旧页一致（container → top-bar → middle-area(canvas-container + right-panel) → control-bar），
 * 并挂 EngineModal。
 *
 * 数据流：
 *   /state（1s）→ sim.pollStateOnce → onState 回调 → stage.setState（3D 墙体/人员/火焰粒子/火光/取景）
 *   /smokeVolume（600ms，stride 按体素数自适应）→ stage.applySmokeVolume（体积烟雾纹理）
 *   引擎切换 → engine.switchHook → stage.onEngineSwitch（清缓存并重拉 /environment）
 *   LLM 三面板各 2s 由 llm store 自管；页面隐藏自动暂停，回可见/切引擎后统一立即重跑。
 */
import { onBeforeUnmount, onMounted, ref } from 'vue'
import TopBar from '@/components/TopBar.vue'
import ControlBar from '@/components/ControlBar.vue'
import RightPanel from '@/components/RightPanel.vue'
import EngineModal from '@/components/EngineModal.vue'
import MapModal from '@/components/MapModal.vue'
import { mountStage, type RenderStage } from '@/render3d/stage'
import type { SmokeVolumeData } from '@/render3d/types'
import { getJson } from '@/api/http'
import { getLastState, onState, pollStateOnce } from '@/stores/sim'
import { pollAnalystOnce, pollCommanderOnce, pollGeneratorOnce } from '@/stores/llm'
import { registerTask, startScheduler, stopScheduler } from '@/stores/scheduler'
import { engRestore, setEngineSwitchHook } from '@/stores/engine'
import { setActiveStage, stageApplySmokeVolume } from '@/stores/bridge'
import { applyInitialModelMode } from '@/stores/model'
import { doseSample } from '@/stores/dose'
import { psDeepLink, refreshGuidance, refreshModuleInfo } from '@/stores/intervention'
import { planOnState } from '@/stores/plan'
import type { DoseStateLike } from '@/core/MasonDose'

const canvasRef = ref<HTMLCanvasElement | null>(null)
let stage: RenderStage | null = null
let offState: (() => void) | null = null
let stopDeepLink: (() => void) | null = null

// 体积烟雾轮询：stride 按网格体素数自适应（小房间 ≤2万体素用 1 全分辨率，大楼用 2/4）
async function pollSmokeVolumeOnce(): Promise<void> {
  const st = getLastState() as { width?: number; height?: number; depth?: number } | null
  if (!st) return
  const cells = (st.width || 0) * (st.height || 0) * (st.depth || 0)
  if (!cells) return
  const stride = cells <= 20000 ? 1 : cells <= 100000 ? 2 : 4
  try {
    const data = await getJson<SmokeVolumeData>('/smokeVolume?stride=' + stride, 2500)
    stageApplySmokeVolume(data)
  } catch {
    /* 静默失败：无数据/不支持 smokeVolume 的引擎不影响其他轮询 */
  }
}

onMounted(() => {
  if (canvasRef.value) {
    stage = mountStage(canvasRef.value)
    setActiveStage(stage)
  }
  offState = onState((d) => {
    // 渲染层异常不得打断 /state 轮询与统计刷新
    try {
      stage?.setState(d)
    } catch (e) {
      console.error('[stage] setState', e)
    }
    // V3-3：剂量采样（同一步去重）与指挥广播出口/状态回显
    doseSample(d as unknown as DoseStateLike)
    refreshGuidance(d as unknown as Parameters<typeof refreshGuidance>[0])
    // V3-3b：平面图（楼层检测 / 小地图 / 缩略条 / 楼层信息条 / 放大弹窗）
    try {
      planOnState(d as unknown as Parameters<typeof planOnState>[0])
    } catch (e) {
      console.error('[plan] onState', e)
    }
  })
  setEngineSwitchHook(() => {
    stage?.onEngineSwitch()
  })

  registerTask({ name: 'state', intervalMs: 1000, fn: pollStateOnce })
  registerTask({ name: 'smokeVolume', intervalMs: 600, fn: pollSmokeVolumeOnce })
  registerTask({ name: 'analyst', intervalMs: 2000, fn: pollAnalystOnce })
  registerTask({ name: 'commander', intervalMs: 2000, fn: pollCommanderOnce })
  registerTask({ name: 'generator', intervalMs: 2000, fn: pollGeneratorOnce })
  registerTask({ name: 'moduleInfo', intervalMs: 5000, fn: refreshModuleInfo })
  // ★ 恢复上次选中的引擎（必须在首次 pollState 之前）
  engRestore()
  startScheduler()
  // ★ 旧页启动默认进入 BIM 大楼模型：渲染层切深色背景 + loadBuildingModel，并向引擎下发 map_building
  applyInitialModelMode()
  // ★ 协同模块读数（干预台/预设依赖 current.agents）；深链 ?preset=&at= 自动拨档
  void refreshModuleInfo()
  stopDeepLink = psDeepLink()
})

onBeforeUnmount(() => {
  stopScheduler()
  stopDeepLink?.()
  stopDeepLink = null
  offState?.()
  offState = null
  setEngineSwitchHook(null)
  setActiveStage(null)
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
    <MapModal />
  </div>
</template>