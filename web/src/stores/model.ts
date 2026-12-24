/**
 * 顶栏模型模式（V3-2）：简单矩形房间 / BIM 大楼模型。
 * 旧页把模式存在 <select id="modelSelect"> 的 value 里，渲染层每帧反查 DOM；
 * Vue 版改为单一响应式源 modelMode，同时驱动下拉框、标签、命令下发与 3D 渲染层。
 */
import { ref } from 'vue'
import { sendCommand } from '@/stores/sim'
import { addLog } from '@/stores/ui'
import { stageSetModelMode } from '@/stores/bridge'
import type { ModelMode } from '@/render3d/stage'

/** 旧页启动默认进入 BIM 大楼模型（「用户核心需求：观察烟和火焰模型」前的默认档） */
export const modelMode = ref<ModelMode>('building')
export const modelLabel = ref('BIM大楼模型')

export function labelOf(mode: ModelMode): string {
  return mode === 'building' ? 'BIM大楼模型' : '简单矩形房间'
}

/**
 * 切换模型模式（与旧页 #modelSelect change 的先后顺序一致）：
 *   1) 渲染层清理楼体/体素并切换背景与混合模式（building 时内部会 loadBuildingModel）
 *   2) 向当前引擎下发 map_simple / map_building
 *   3) 更新标签与日志
 */
export function switchModel(mode: ModelMode, opts: { announce?: boolean; command?: boolean } = {}): void {
  modelMode.value = mode
  modelLabel.value = labelOf(mode)
  stageSetModelMode(mode)
  if (opts.command !== false) sendCommand(mode === 'building' ? 'map_building' : 'map_simple')
  if (opts.announce !== false) {
    addLog(mode === 'building' ? '🏢 切换到BIM大楼模型' : '🏠 切换到简单矩形房间 (20x14x8)', 'info')
  }
}

/** 启动默认模式：默认 building；?model=simple 可指定简单房间，?model=building 显式进入 BIM（旧页默认即 building） */
export function applyInitialModelMode(): void {
  let want: ModelMode = 'building'
  let fromUrl = false
  try {
    const q = new URLSearchParams(location.search).get('model')
    if (q === 'simple') {
      want = 'simple'
      fromUrl = true
    } else if (q === 'building') {
      want = 'building'
      fromUrl = true
    }
  } catch {
    /* 忽略 */
  }
  switchModel(want, { announce: false })
  if (fromUrl) addLog(want === 'building' ? '🏢 URL参数: 已自动切换到BIM大楼模型' : '🏠 URL参数: 已自动切换到简单矩形房间', 'info')
}