/**
 * 顶栏模型模式（V3-2）：简单矩形房间 / BIM 大楼模型 / Blender 外观模型 / Blender 教学楼（精细）。
 * 旧页把模式存在 <select id="modelSelect"> 的 value 里，渲染层每帧反查 DOM；
 * Vue 版改为单一响应式源 modelMode，同时驱动下拉框、标签、命令下发与 3D 渲染层。
 *
 * V3-7b：Blender 两个模型本质是「building 模式下换环境渲染器」，现在提升为顶栏模型选项，
 * 用户不再需要钻进「⚙️ 引擎 → 渲染器」里找；选「BIM 大楼模型」= 渲染器 bim-glb。
 */
import { ref } from 'vue'
import { getJson } from '@/api/http'
import { pollStateOnce, sendCommand } from '@/stores/sim'
import { addLog } from '@/stores/ui'
import { stageGetEnvRenderer, stageRefreshEnvironment, stageSetEnvRenderer, stageSetFloorFocus, stageSetModelMode } from '@/stores/bridge'
import type { ModelMode } from '@/render3d/stage'

/** 顶栏下拉选项：simple=白底矩形；building=BIM glTF；blender=三层小楼外观；teaching=四层教学楼精细 */
export type ModelPick = 'simple' | 'building' | 'blender' | 'teaching'

/** 旧页启动默认进入 BIM 大楼模型（「用户核心需求：观察烟和火焰模型」前的默认档） */
export const modelMode = ref<ModelMode>('building')
export const modelPick = ref<ModelPick>('building')
export const modelLabel = ref('BIM大楼模型')
/** V3-9：教学楼当前仿真楼层（1~4，每层由同一 GLB 生成独立平面；F1 用外门，F2~F4 用楼梯口） */
export const modelFloor = ref(1)
/** V3-13：模型驱动教学楼场景是否已成功加载（旧引擎/加载失败时为 false，平面图据此降级为普通单层） */
export const teachingScenarioReady = ref(false)
/** V3-13：已实际加载完成的楼层（供平面图缩略图缓存；切换加载中仍保留旧值） */
export const teachingLoadedFloor = ref(0)

/** V3-8：当前由顶栏模型自动加载的仿真场景（用于切回 BIM 时恢复办公室场景） */
let activeModelScenario: string | null = null
let modelScenarioSeq = 0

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

/**
 * V3-8：Blender 教学楼不再只换渲染器——同时让新引擎加载由 GLB 生成的
 * `teaching-building` 场景（墙体/房间/门/4 个出口/人员出生点都来自模型）。
 * 旧引擎没有 /scenarios 与 /loadScenario：只画模型并明确提示。
 */
async function loadModelDrivenScenario(
  name: string,
  renderer: string,
  logLabel: string,
  floor?: number
): Promise<void> {
  const seq = ++modelScenarioSeq
  const focus = renderer === 'teaching-glb' && floor != null && floor > 1 ? floor : null
  let list: { scenarios?: { file?: string }[] } | null = null
  try {
    list = await getJson<{ scenarios?: { file?: string }[] }>('/scenarios', 6000)
  } catch {
    if (seq !== modelScenarioSeq) return
    addLog(
      `ℹ️ 当前引擎不支持模型驱动场景（${logLabel}仅做 3D 渲染）；切到新引擎 SimEngine 后会按 GLB 自动加载 ${name} 场景`,
      'warn'
    )
    if (renderer === 'teaching-glb') {
      teachingScenarioReady.value = false
      teachingLoadedFloor.value = 0
    }
    stageSetEnvRenderer(renderer)
    stageSetFloorFocus(focus)
    return
  }
  if (seq !== modelScenarioSeq) return
  const files = (list.scenarios || []).map((x) => x.file || '')
  if (files.length > 0 && files.indexOf(name + '.json') < 0) {
    addLog(`未找到模型配套场景 ${name}.json（请确认 --scenarios-dir 指向 scenarios/bim），${logLabel}仅渲染`, 'warn')
    if (renderer === 'teaching-glb') {
      teachingScenarioReady.value = false
      teachingLoadedFloor.value = 0
    }
    stageSetEnvRenderer(renderer)
    stageSetFloorFocus(focus)
    return
  }
  addLog(`🧩 ${logLabel}：正在加载配套仿真场景 ${name}（墙体/出口/人员/火源）…`, 'info')
  try {
    const d = await getJson<{ ok?: boolean; error?: string; scenario?: string }>(
      '/loadScenario?name=' + encodeURIComponent(name),
      15000
    )
    if (seq !== modelScenarioSeq) return
    if (!d || !d.ok) {
      addLog(`模型配套场景加载失败：${(d && d.error) || '未知原因'}；${logLabel}仅渲染`, 'warn')
      if (renderer === 'teaching-glb') {
        teachingScenarioReady.value = false
        teachingLoadedFloor.value = 0
      }
      stageSetEnvRenderer(renderer)
      stageSetFloorFocus(focus)
      return
    }
    activeModelScenario = name
    const isTeachingPlan = name === 'teaching-building' || name.startsWith('teaching-building-l')
    if (isTeachingPlan) {
      teachingScenarioReady.value = true
      teachingLoadedFloor.value = floor || 1
    } else {
      teachingScenarioReady.value = false
      teachingLoadedFloor.value = 0
    }
    stageSetEnvRenderer(renderer)
    stageSetFloorFocus(focus)
    stageRefreshEnvironment()
    void pollStateOnce()
    const fl = floor || (name === 'teaching-building' ? 1 : 0)
    if (name === 'teaching-building' || name.startsWith('teaching-building-l')) {
      addLog(
        fl > 1
          ? `🧩 已加载模型驱动场景 ${d.scenario || name}（F${fl}）：51×31 网格、2 个楼梯口出口、28 人、房间火源均来自 GLB`
          : `🧩 已加载模型驱动场景 ${d.scenario || name}（F1）：51×31 网格、4 个外门出口、28 人、房间火源均来自 GLB`,
        'info'
      )
    } else {
      addLog(`🧩 已加载配套场景 ${d.scenario || name}：已恢复 ${logLabel}`, 'info')
    }
  } catch (e) {
    if (seq !== modelScenarioSeq) return
    addLog(`模型配套场景请求失败：${e}；${logLabel}仅渲染`, 'error')
    if (renderer === 'teaching-glb') {
      teachingScenarioReady.value = false
      teachingLoadedFloor.value = 0
    }
    stageSetEnvRenderer(renderer)
    stageSetFloorFocus(focus)
  }
}

/** V3-9：切换教学楼楼层（F1 外门出口；F2~F4 楼梯口出口 + 3D 楼层聚焦） */
export function switchTeachingFloor(floor: number): void {
  if (modelPick.value !== 'teaching') return
  if (floor < 1 || floor > 4) return
  modelFloor.value = floor
  const name = floor === 1 ? 'teaching-building' : `teaching-building-l${floor}`
  const label = floor === 1 ? 'Blender 教学楼 F1' : `Blender 教学楼 F${floor}`
  addLog(
    floor === 1
      ? '🏢 教学楼切换到 F1：模型墙体/4 个外门出口驱动仿真（整栋外观视图，按 C 可剖切）'
      : `🪜 教学楼切换到 F${floor}：模型墙体/2 个楼梯口出口驱动仿真（3D 只显示 F${floor} 内部结构）`,
    'info'
  )
  void loadModelDrivenScenario(name, 'teaching-glb', label, floor)
}

/** 顶栏下拉切换（V3-7b/V3-8）：Blender 模型 = 对应渲染器；教学楼自动切到模型驱动的仿真场景 */
export function switchModelPick(pick: ModelPick, opts: { announce?: boolean; command?: boolean } = {}): void {
  if (pick === 'simple') {
    modelPick.value = 'simple'
    modelFloor.value = 1
    modelScenarioSeq++
    teachingScenarioReady.value = false
    teachingLoadedFloor.value = 0
    stageSetFloorFocus(null)
    switchModel('simple', opts)
    return
  }
  const renderer = pick === 'teaching' ? 'teaching-glb' : pick === 'blender' ? 'blender-glb' : 'bim-glb'
  const wasSimple = modelMode.value === 'simple'
  modelMode.value = 'building'
  modelPick.value = pick
  modelLabel.value = labelOfPick(pick)
  if (wasSimple) {
    // 从简单房间回到楼体模式：先让渲染层清掉白底/体素并异步拉 /environment
    stageSetModelMode('building')
    if (opts.command !== false) sendCommand('map_building')
  }
  if (pick !== 'teaching') {
    // 离开教学楼：无论切到 BIM 还是 Blender 外观模型，都清掉模型驱动教学楼状态
    teachingScenarioReady.value = false
    teachingLoadedFloor.value = 0
  }
  if (pick === 'teaching') {
    // 先让模型/场景加载成功再切渲染器，避免用旧 40×18.5 场景的 ENV 去缩放教学楼
    modelFloor.value = 1
    void loadModelDrivenScenario('teaching-building', renderer, 'Blender 教学楼（精细）', 1)
  } else if (pick === 'building' && activeModelScenario && activeModelScenario.startsWith('teaching-building')) {
    // 从教学楼（任一层）切回 BIM：恢复默认办公室场景，避免网格/楼体错配
    modelFloor.value = 1
    stageSetFloorFocus(null)
    void loadModelDrivenScenario('bim-office-1f', renderer, 'BIM 大楼模型')
  } else {
    modelScenarioSeq++
    modelFloor.value = 1
    stageSetFloorFocus(null)
    stageSetEnvRenderer(renderer)
  }
  if (opts.announce !== false) {
    if (pick === 'teaching') {
      addLog('🎓 切换到 Blender 教学楼（精细）模型：将加载同一 GLB 生成的仿真平面（按 C 剖切外壳）', 'info')
    } else if (pick === 'blender') {
      addLog('🧱 切换到 Blender 外观模型（三层小楼，仅外观；教学楼已接入模型驱动仿真）', 'info')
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