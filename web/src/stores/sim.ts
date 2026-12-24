import { reactive } from 'vue'
import { getJson, postForm } from '@/api/http'
import { addLog } from '@/stores/ui'

export interface BudgetInfo {
  maxSteps?: number
  exhausted?: boolean
  sufficient?: boolean
  estimatedNeed?: number
}

/** 旧引擎 / 新引擎 /state 共有的字段子集（V3-1 统计页与状态展示用） */
export interface StateLite {
  step?: number
  currentTime?: number
  active?: number
  total?: number
  escaped?: number
  deadFire?: number
  deadSmoke?: number
  terminated?: boolean
  module?: string
  budget?: BudgetInfo | null
}

export const sim = reactive({
  connected: false,
  lastError: '' as string,
  hasState: false,
  step: -1,
  time: 0,
  active: 0,
  total: 0,
  escaped: 0,
  deadFire: 0,
  deadSmoke: 0,
  terminated: false,
  module: '' as string,
  budget: null as BudgetInfo | null
})

/** 拉一次 /state（由统一调度器按 1s 节拍调用；失败不抛，只更新连接态） */
export async function pollStateOnce(): Promise<void> {
  try {
    const s = await getJson<StateLite>('/state', 2500)
    sim.connected = true
    sim.lastError = ''
    sim.hasState = true
    sim.step = s.step ?? -1
    sim.time = s.currentTime ?? 0
    sim.active = s.active ?? 0
    sim.total = s.total ?? 0
    sim.escaped = s.escaped ?? 0
    sim.deadFire = s.deadFire ?? 0
    sim.deadSmoke = s.deadSmoke ?? 0
    sim.terminated = !!s.terminated
    sim.module = s.module || ''
    sim.budget = s.budget ?? null
  } catch (e) {
    sim.connected = false
    sim.lastError = e instanceof Error ? e.message : String(e)
  }
}

/** 旧页 sendCommand：POST /command，表单 body cmd=xxx；随后立即刷新一次 /state */
export function sendCommand(cmd: string): void {
  postForm<unknown>('/command', { cmd }, 8000)
    .then(() => {
      addLog(`指令已发送: ${cmd}`, 'info')
      void pollStateOnce()
    })
    .catch((e) => addLog(`指令失败: ${e}`, 'error'))
}