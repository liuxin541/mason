import { reactive } from 'vue'
import { fetchText, getJson } from '@/api/http'
import { addLog } from '@/stores/ui'
import { mark, tryMarkTTI } from '@/stores/perf'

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
  [k: string]: unknown
}

/**
 * 最近一次 /state 原始响应（非响应式：大数组不进 Vue 响应式，D3）。
 * 渲染层（3D 场景 / 体积烟雾 stride 计算）只读这份引用。
 */
let lastRawState: StateLite | null = null
type StateListener = (d: StateLite) => void
const stateListeners: StateListener[] = []

/** 渲染层订阅 /state：每次轮询成功后同步回调（回调内抛错不影响后续订阅者与轮询） */
export function onState(fn: StateListener): () => void {
  stateListeners.push(fn)
  return () => {
    const i = stateListeners.indexOf(fn)
    if (i >= 0) stateListeners.splice(i, 1)
  }
}

export function getLastState(): StateLite | null {
  return lastRawState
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

/**
 * 拉一次 /state（由统一调度器按 1s 节拍调用；失败不抛，只更新连接态）。
 *
 * V3-4 请求去抖（单飞 + 合并）：定时器、sendCommand、/loadMap、AI 采纳等都可能在同一瞬间触发刷新；
 * 同一时刻只允许一个 /state 在途，在途期间的重复调用不并发、不丢弃，而是合并成「结束后再补拉一次」。
 * 这样一轮命令风暴最多多出 1 次请求，状态一定是最新的，也不会有响应乱序覆盖。
 */
let stateInFlight: Promise<void> | null = null
let stateQueued = false

export function pollStateOnce(): Promise<void> {
  if (stateInFlight) {
    stateQueued = true
    return stateInFlight
  }
  stateInFlight = doPollState().finally(() => {
    stateInFlight = null
    if (stateQueued) {
      stateQueued = false
      void pollStateOnce()
    }
  })
  return stateInFlight
}

async function doPollState(): Promise<void> {
  try {
    const s = await getJson<StateLite>('/state', 2500)
    lastRawState = s
    if (!sim.hasState) {
      mark('state-first')
      tryMarkTTI()
    }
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
    for (const fn of stateListeners.slice()) {
      try {
        fn(s)
      } catch (e) {
        console.warn('[state] listener', e)
      }
    }
  } catch (e) {
    sim.connected = false
    sim.lastError = e instanceof Error ? e.message : String(e)
  }
}

/**
 * 旧页 sendCommand：POST /command（表单 body cmd=xxx），随后立即刷新一次 /state。
 * 注意：与旧页 fetch().then(r=>r.json()) 的宽松语义一致，只要求 HTTP 2xx —— 部分引擎 /command 回纯文本（如 OK/空体），
 * 不能按 JSON 强解析，否则会把成功指令误报成「指令失败」。
 */
export function sendCommand(cmd: string): void {
  fetchText('/command', {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: 'cmd=' + encodeURIComponent(cmd),
    timeoutMs: 8000
  })
    .then((r) => {
      if (!r.ok) throw new Error('HTTP ' + r.status)
      addLog(`指令已发送: ${cmd}`, 'info')
      void pollStateOnce()
    })
    .catch((e) => addLog(`指令失败: ${e}`, 'error'))
}