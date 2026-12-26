/**
 * 渲染层桥（V3-2）：组件/store 不直接 import three 场景类，统一经此单例调用当前挂载的 RenderStage。
 * 这样 TopBar（模型下拉）、ControlBar（重置/3D 适配）、engine store（切引擎钩子）、App（/state、/smokeVolume）解耦。
 */
import type { ModelMode, RenderStage, StageCamInfo } from '@/render3d/stage'
import type { SmokeVolumeData } from '@/render3d/types'

let stage: RenderStage | null = null

export function setActiveStage(s: RenderStage | null): void {
  stage = s
}

export function getActiveStage(): RenderStage | null {
  return stage
}

export function stageSetModelMode(mode: ModelMode): void {
  stage?.setModelMode(mode)
}

export function stageFrameScene(): void {
  stage?.frameScene()
}

/** V3-17：逃生人员第一视角小窗（挂载/卸载小画布） */
export function stageAttachAgentCamCanvas(canvas: HTMLCanvasElement | null): void {
  stage?.attachAgentCamCanvas(canvas)
}

/** V3-17：小窗切换跟随人员（±1） */
export function stageCycleAgentCam(delta: number): void {
  stage?.cycleAgentCam(delta)
}

export function stageResetScene(): void {
  stage?.resetScene()
}

export function stageOnEngineSwitch(): void {
  stage?.onEngineSwitch()
}

/** V3-8：场景切换后刷新 /environment 并重建楼体 */
export function stageRefreshEnvironment(): void {
  stage?.refreshEnvironment()
}

/** V3-9：教学楼楼层聚焦（null=整栋；2~4=只显示该层内构） */
export function stageSetFloorFocus(floor: number | null): void {
  stage?.setFloorFocus(floor)
}

export function stageApplySmokeVolume(data: SmokeVolumeData): void {
  stage?.applySmokeVolume(data)
}

/** 环境渲染器（bim-glb / procedural / grid2d）：纯前端视图，存 stage + localStorage */
export function stageSetEnvRenderer(id: string): void {
  stage?.setEnvRenderer(id)
}

export function stageGetEnvRenderer(): string {
  return stage ? stage.getEnvRenderer() : 'bim-glb'
}

/** 相机快照（平面图相机标记用）；渲染层未挂载时返回 null */
export function stageGetCamInfo(): StageCamInfo | null {
  return stage ? stage.getCamInfo() : null
}

/** 平面图点击定位主视图 */
export function stageFocusVoxel(vx: number, vy: number, floorZ: number): void {
  stage?.focusVoxel(vx, vy, floorZ)
}

/** 地图弹窗打开/关闭时禁用/恢复轨道控制 */
export function stageSetControlsEnabled(enabled: boolean): void {
  stage?.setControlsEnabled(enabled)
}