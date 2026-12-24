/**
 * 统一轮询调度（V3-1）：把旧页多条递归 setTimeout（/state 1s、LLM 三面板 2s）收口到一处。
 *
 * - 每个任务同一时刻最多一个请求在途（上一轮返回后才排下一轮，不堆积）；
 * - 页面隐藏时暂停全部任务，回到可见立刻各跑一次再恢复节奏；
 * - 引擎切换 / 手动触发用 kickTask(name) 立即跑一次并重置该任务的节拍。
 */

export interface TaskDef {
  name: string
  intervalMs: number
  fn: () => Promise<void> | void
}

interface Entry {
  def: TaskDef
  timer: number | null
  inFlight: boolean
}

const tasks = new Map<string, Entry>()
let started = false
let paused = false
let visBound = false

function schedule(key: string): void {
  const e = tasks.get(key)
  if (!e || !started || paused || e.timer !== null) return
  e.timer = window.setTimeout(() => {
    e.timer = null
    void run(key)
  }, e.def.intervalMs)
}

async function run(key: string): Promise<void> {
  const e = tasks.get(key)
  if (!e || !started || paused) return
  if (!e.inFlight) {
    e.inFlight = true
    try {
      await e.def.fn()
    } catch (err) {
      console.warn('[scheduler]', key, err)
    } finally {
      e.inFlight = false
    }
  }
  schedule(key)
}

export function registerTask(def: TaskDef): void {
  const old = tasks.get(def.name)
  if (old) {
    old.def = def
  } else {
    tasks.set(def.name, { def, timer: null, inFlight: false })
  }
  if (started && !paused) {
    const e = tasks.get(def.name)!
    if (e.timer === null && !e.inFlight) void run(def.name)
  }
}

/** 立即执行一次任务并重置其节拍（任务尚未启动时为空操作） */
export function kickTask(name: string): void {
  const e = tasks.get(name)
  if (!e || !started || paused) return
  if (e.timer !== null) {
    clearTimeout(e.timer)
    e.timer = null
  }
  void run(name)
}

export function kickAll(): void {
  for (const key of tasks.keys()) kickTask(key)
}

function onVisibility(): void {
  if (document.visibilityState === 'hidden') {
    paused = true
    for (const e of tasks.values()) {
      if (e.timer !== null) {
        clearTimeout(e.timer)
        e.timer = null
      }
    }
  } else if (paused) {
    paused = false
    kickAll()
  }
}

export function startScheduler(): void {
  if (started) return
  started = true
  if (!visBound) {
    document.addEventListener('visibilitychange', onVisibility)
    visBound = true
  }
  paused = document.visibilityState === 'hidden'
  if (!paused) kickAll()
}

export function stopScheduler(): void {
  started = false
  for (const e of tasks.values()) {
    if (e.timer !== null) {
      clearTimeout(e.timer)
      e.timer = null
    }
  }
  if (visBound) {
    document.removeEventListener('visibilitychange', onVisibility)
    visBound = false
  }
}