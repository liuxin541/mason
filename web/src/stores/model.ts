/**
 * 顶栏模型模式（V3-2）：简单矩形房间 / BIM 大楼模型 / Blender 外观模型 / Blender 教学楼（精细）。
 * 旧页把模式存在 <select id="modelSelect"> 的 value 里，渲染层每帧反查 DOM；
 * Vue 版改为单一响应式源 modelMode，同时驱动下拉框、标签、命令下发与 3D 渲染层。
 *
 * V3-7b：Blender 两个模型本质是「building 模式下换环境渲染器」，现在提升为顶栏模型选项，
 * 用户不再需要钻进「⚙️ 引擎 → 渲染器」里找；选「BIM 大楼模型」= 渲染器 bim-glb。
 */
import { ref } from 'vue'
import { sendCommand } from '@/stores/sim'
import { addLog } from '@/stores/ui'
import { stageGetEnvRenderer, stageSetEnvRenderer, stageSetModelMode } from '@/stores/bridge'
import type { ModelMode } from '@/render3d/stage'

/** 顶栏下拉选项：simple=白底矩形；building=BIM glTF；blender=三层小楼外观；teaching=四层教学楼精细 */
export type ModelPick = 'simple' | 'building' | 'blender' | 'teaching'

/** 旧页启动默认进入 BIM 大楼模型（「用户核心需求：观察烟和火焰模型」前的默认档） */
export const modelMode = ref<ModelMode>('building')
export const modelPick = ref<ModelPick>('building')
export const modelLabel = ref('BIM大楼模型')

export function labelOf(mode: ModelMode): string {
  return mode === 'building' ? 'BIM大楼模型' : '简单矩形房间'
}

export function labelOfPick(pick: ModelPick): string {
  if (pick === 'simple') return '简单矩形房间'
  if (pick === 'blender') return 'Blender外观模型'
  if (pick === 'teaching') return 'Blender教学楼（精细）'
  return 'BIM大楼模型'
}

/** 渲染器 ↔ 顶栏模型选项映射（procedural/grid2d 不在顶栏模型语义内，按 BIM 展示） */
function pickOfRenderer(renderer: string): ModelPick {
  if (renderer === 'teaching-glb') return 'teaching'
  if (renderer === 'blender-glb') return 'blender'
  return 'building'
}

/** 从当前渲染器同步顶栏选项/标签（引擎弹窗里换渲染器后调用） */
export function syncModelPickFromRenderer(): void {
  if (modelMode.value === 'simple') {
    modelPick.value = 'simple'
    modelLabel.value = labelOf('simple')
    return
  }
  const pick = pickOfRenderer(stageGetEnvRenderer())
  modelPick.value = pick
  modelLabel.value = labelOfPick(pick)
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
  if (mode === 'building') {
    // 若浏览器记住的是 Blender 渲染器，标签应如实显示 Blender 模型
    syncModelPickFromRenderer()
  } else {
    modelPick.value = 'simple'
  }
}

/** 顶栏下拉切换（V3-7b）：Blender 模型 = building 仿真 + 对应渲染器 */
export function switchModelPick(pick: ModelPick, opts: { announce?: boolean; command?: boolean } = {}): void {
  if (pick === 'simple') {
    modelPick.value = 'simple'
    switchModel('simple', opts)
    return
  }
  const renderer = pick === 'teaching' ? 'teaching-glb' : pick === 'blender' ? 'blender-glb' : 'bim-glb'
  const wasSimple = modelMode.value === 'simple'
  modelMode.value = 'building'
  modelPick.value = pick
  modelLabel.value = labelOfPick(pick)
  if (wasSimple) {
    // 从简单房间回到楼体模式：先让渲染层清掉白底/体素并异步拉 /environment，再设定目标渲染器
    stageSetModelMode('building')
    stageSetEnvRenderer(renderer)
    if (opts.command !== false) sendCommand('map_building')
  } else {
    // 已在楼体模式：只换渲染器视图（刷新当前 ENV，不清零仿真、不重载场景）
    stageSetEnvRenderer(renderer)
  }
  if (opts.announce !== false) {
    if (pick === 'teaching') {
      addLog('🎓 切换到 Blender 教学楼（精细）模型（按 C 剖切隐藏外壳）', 'info')
    } else if (pick === 'blender') {
      addLog('🧱 切换到 Blender 外观模型（三层小楼）', 'info')
    } else {
      addLog('🏢 切换到BIM大楼模型', 'info')
    }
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