import { reactive } from 'vue'
import { getJson } from '@/api/http'

/** 旧引擎 /state 与新引擎共有的最小字段子集（V3-0 只用到这几个；完整契约类型在 V3-1 补）。 */
interface StateLite {
  step?: number
  currentTime?: number
  active?: number
  total?: number
  escaped?: number
  deadFire?: number
  deadSmoke?: number
}

export const sim = reactive({
  connected: false,
  lastError: '' as string,
  step: -1,
  time: 0,
  active: 0,
  total: 0,
  escaped: 0
})

let timer: number | null = null
let stopped = false

async function tick(): Promise<void> {
  if (stopped) return
  if (document.visibilityState === 'visible') {
    try {
      const s = await getJson<StateLite>('/state')
      sim.connected = true
      sim.lastError = ''
      sim.step = s.step ?? -1
      sim.time = s.currentTime ?? 0
      sim.active = s.active ?? 0
      sim.total = s.total ?? 0
      sim.escaped = s.escaped ?? 0
    } catch (e) {
      sim.connected = false
      sim.lastError = e instanceof Error ? e.message : String(e)
    }
  }
  if (!stopped) {
    timer = window.setTimeout(tick, 1000)
  }
}

export function startSimPolling(): void {
  if (timer !== null) return
  stopped = false
  void tick()
}

export function stopSimPolling(): void {
  stopped = true
  if (timer !== null) {
    clearTimeout(timer)
    timer = null
  }
}