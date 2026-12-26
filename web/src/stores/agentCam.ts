/**
 * V3-17：逃生人员第一视角小窗状态。
 * 仅承载 UI 显隐与展示信息；真正的相机/渲染由 render3d/stage.ts 管理，关闭窗口时不渲染、不占额外 draw call。
 */
import { reactive } from 'vue'

export type AgentCamState = 'closed' | 'following' | 'no-person'

export interface AgentCamViewState {
  open: boolean
  state: AgentCamState
  following: string | null
  index: number
  total: number
  hint: string
  /** 第二路渲染已累计帧数（只增；用于冒烟/调试确认小窗真的在出图） */
  frames: number
}

export const agentCam = reactive<AgentCamViewState>({
  open: false,
  state: 'closed',
  following: null,
  index: -1,
  total: 0,
  hint: '',
  frames: 0
})

export function setAgentCamOpen(open: boolean): void {
  agentCam.open = open
  if (!open) {
    agentCam.state = 'closed'
    agentCam.following = null
    agentCam.index = -1
    agentCam.total = 0
    agentCam.hint = ''
    agentCam.frames = 0
  }
}

export function toggleAgentCam(): void {
  setAgentCamOpen(!agentCam.open)
}

export function updateAgentCam(patch: Partial<AgentCamViewState>): void {
  Object.assign(agentCam, patch)
}