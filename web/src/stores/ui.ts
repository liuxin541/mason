import { reactive } from 'vue'

/** 右栏页签（与旧页 #rpTabs / #rpPage* 一一对应） */
export type RpTab = 'dock' | 'info' | 'plan' | 'ai'

const RP_LS = 'mason.rightpane.v1'

function initialTab(): RpTab {
  try {
    const saved = localStorage.getItem(RP_LS)
    if (saved === 'dock' || saved === 'info' || saved === 'plan' || saved === 'ai') return saved
  } catch {
    /* 隐私模式等忽略 */
  }
  return 'dock'
}

export const ui = reactive({
  rpTab: initialTab() as RpTab
})

export interface LogEntry {
  id: number
  time: string
  msg: string
  type: string
}

export const log = reactive({
  items: [] as LogEntry[]
})

let seq = 0

/** 旧页 addLog：主要落控制台；Vue 版同时保留最近 200 条供调试/断言 */
export function addLog(msg: string, type = 'info'): void {
  const t = new Date().toLocaleTimeString()
  if (type === 'error') console.error(`[${t}] ${msg}`)
  else if (type === 'warn') console.warn(`[${t}] ${msg}`)
  else console.log(`[${t}] ${msg}`)
  log.items.push({ id: ++seq, time: t, msg, type })
  if (log.items.length > 200) log.items.splice(0, log.items.length - 200)
}

export function setRpTab(tab: RpTab, remember = true): void {
  ui.rpTab = tab
  if (remember) {
    try {
      localStorage.setItem(RP_LS, tab)
    } catch {
      /* ignore */
    }
  }
}