/**
 * 引擎注册表 + 在线探测 + 自定义引擎 + 热切换（V3-1，移植自旧页 5301–6138 的引擎部分）。
 *
 * - base === '' 表示同源（即提供本页面的服务，默认老引擎 MASON:8088）；
 * - 所有业务请求经 api/http.ts 的 apiUrl() 自动拼 API_BASE，切引擎只改一处；
 * - engProbe 必须绕过 API_BASE 用 rawFetch 探绝对地址，否则永远探到「当前」引擎；
 * - 构件装配区（/components、热改）依赖场景/模块面板，V3-1 先保留占位与按钮位置，完整迁移归 V3-3。
 */
import { reactive } from 'vue'
import { rawFetch, setApiBase } from '@/api/http'
import { addLog } from '@/stores/ui'
import { resetLlmOnEngineSwitch } from '@/stores/llm'
import { kickAll } from '@/stores/scheduler'
import { sendCommand } from '@/stores/sim'
import { comp, loadComponents } from '@/stores/components'

export interface EngineDef {
  id: string
  name: string
  base: string
  note: string
  tags?: string[]
}

export interface ProbeStatus {
  state: 'testing' | 'ok' | 'fail'
  text: string
}

const ENG_LS_CUSTOM = 'mason.engines.custom.v1'
const ENG_LS_ACTIVE = 'mason.engines.active.v1'
const ENG_NEW_PORT = 8089

// 新引擎地址按「当前页面的主机名 + 8089」自适应：同机换端口也能连，不再写死 localhost
// （写死会让卡片一点就"连不上"，很容易被误判成"新引擎没有功能"）。
// 页面若本身就是新引擎吐出来的（端口不是老的 8088），就直接回到同源，避免"自己连自己却连到 8089"。
export function engDefaultNewBase(): string {
  const cur = location.port || ''
  if (cur && cur !== '80' && cur !== '8088') return location.origin
  return location.protocol + '//' + location.hostname + ':' + ENG_NEW_PORT
}

export function builtinEngines(): EngineDef[] {
  return [
    {
      id: 'legacy',
      name: 'MASON（旧）',
      base: '',
      note: 'FireEscapeHttpServer + MASON 20（无智能体参数 / 无干预接口）',
      tags: ['3D 多楼层', '可编辑边界/火源']
    },
    {
      id: 'new',
      name: 'SimEngine（新）',
      base: engDefaultNewBase(),
      note: 'SimHttpServer + 自研 SimEngine（同机 :' + ENG_NEW_PORT + '；单层平面，无 3D 楼体）',
      tags: ['参数热改', '三件干预 + 停令']
    }
  ]
}

export const engine = reactive({
  builtin: builtinEngines(),
  custom: [] as EngineDef[],
  activeId: 'legacy',
  pickId: 'legacy',
  status: {} as Record<string, ProbeStatus>,
  modalOpen: false,
  addOpen: false,
  addMsg: '',
  addMsgColor: '#6b7280'
})

/** V3-2/V3-3 注册：切引擎时清理 3D 渲染缓存并重建楼体 */
let switchHook: ((engine: EngineDef) => void) | null = null
export function setEngineSwitchHook(fn: ((engine: EngineDef) => void) | null): void {
  switchHook = fn
}

export function engAll(): EngineDef[] {
  return engine.builtin.concat(engine.custom)
}

export function engById(id: string): EngineDef | null {
  return engAll().filter((e) => e.id === id)[0] || null
}

export function engAbsBase(e: { base: string }): string {
  return e.base ? String(e.base).replace(/\/+$/, '') : location.origin
}

function engLoad(): void {
  try {
    const c = JSON.parse(localStorage.getItem(ENG_LS_CUSTOM) || '[]')
    if (Array.isArray(c)) {
      engine.custom = c.filter((x: EngineDef) => x && x.id && typeof x.base === 'string')
    }
    const a = localStorage.getItem(ENG_LS_ACTIVE)
    if (a && engById(a)) engine.activeId = a
  } catch {
    engine.custom = []
  }
}

function engSave(): void {
  try {
    localStorage.setItem(ENG_LS_CUSTOM, JSON.stringify(engine.custom))
    localStorage.setItem(ENG_LS_ACTIVE, engine.activeId)
  } catch {
    /* 隐私模式/配额异常时静默 */
  }
}

export interface ProbeOutcome {
  ok: boolean
  text: string
  persons: number
  depth: number
}

/** 在线探测：走 rawFetch 绕过 API_BASE */
export async function engProbe(e: { base: string }, timeoutMs = 3000): Promise<ProbeOutcome> {
  const abs = engAbsBase(e)
  const r = await rawFetch(abs + '/state', timeoutMs || 3000)
  if (!r.ok) {
    if (r.timedOut) return { ok: false, text: '超时（3s 无响应）', persons: 0, depth: 1 }
    if (r.status === undefined) {
      return { ok: false, text: '连不上（服务未启动 / 地址错 / 未允许跨域）', persons: 0, depth: 1 }
    }
    return { ok: false, text: 'HTTP ' + r.status, persons: 0, depth: 1 }
  }
  try {
    const d = JSON.parse(r.text) as {
      persons?: unknown[]
      total?: number
      depth?: number
      width?: number
      height?: number
      step?: number
    }
    const persons = Array.isArray(d.persons) ? d.persons.length : d.total || 0
    const depth = d.depth || 1
    return {
      ok: true,
      persons,
      depth,
      text:
        (d.width || '?') +
        '×' +
        (d.height || '?') +
        (depth > 1 ? '×' + depth + ' 层' : ' 单层') +
        ' · ' +
        persons +
        ' 人 · step ' +
        (d.step == null ? 0 : d.step)
    }
  } catch {
    return { ok: false, text: '连不上（服务未启动 / 地址错 / 未允许跨域）', persons: 0, depth: 1 }
  }
}

export function openEngineModal(): void {
  engine.pickId = engine.activeId
  engine.addOpen = false
  engine.addMsg = ''
  engine.modalOpen = true
  // 全部先置为「检测中」，再并行探测
  engine.status = {}
  engAll().forEach((e) => {
    engine.status[e.id] = { state: 'testing', text: '' }
  })
  engAll().forEach((e) => {
    void engProbe(e).then((r) => {
      engine.status[e.id] = { state: r.ok ? 'ok' : 'fail', text: r.text }
    })
  })
  // 构件清单跟随当前生效引擎（旧页 engOpen 末尾 engLoadComponents(engById(engActiveId))）
  comp.msg = ''
  comp.msgColor = '#6b7280'
  void loadComponents()
}

export function closeEngineModal(): void {
  engine.modalOpen = false
}

export function pickEngine(id: string): void {
  engine.pickId = id
}

export async function testEngine(id: string): Promise<void> {
  const e = engById(id)
  if (!e) return
  engine.status[id] = { state: 'testing', text: '' }
  const r = await engProbe(e)
  engine.status[id] = { state: r.ok ? 'ok' : 'fail', text: r.text }
}

export function deleteCustomEngine(id: string): void {
  engine.custom = engine.custom.filter((x) => x.id !== id)
  delete engine.status[id]
  if (engine.activeId === id) engine.activeId = 'legacy'
  if (engine.pickId === id) engine.pickId = engine.activeId
  engSave()
  addLog('🗑️ 已删除自定义引擎（若为当前引擎已回退到 MASON）', 'info')
}

/** 添加自定义引擎：先探测，通了才入库，避免存一堆死地址 */
export async function addCustomEngine(nameRaw: string, urlRaw: string): Promise<void> {
  let url = (urlRaw || '').trim()
  if (!url) {
    engine.addMsgColor = '#dc2626'
    engine.addMsg = '请填写引擎地址'
    return
  }
  if (!/^https?:\/\//i.test(url)) url = 'http://' + url
  url = url.replace(/\/+$/, '')
  try {
    new URL(url)
  } catch {
    engine.addMsgColor = '#dc2626'
    engine.addMsg = '地址格式不合法'
    return
  }
  const dup = engAll().filter((e) => engAbsBase(e) === url)[0]
  if (dup) {
    engine.addMsgColor = '#dc2626'
    engine.addMsg = '该地址已存在：' + dup.name
    return
  }
  engine.addMsgColor = '#6b7280'
  engine.addMsg = '正在测试连接…'
  const probe = await engProbe({ base: url })
  if (!probe.ok) {
    engine.addMsgColor = '#dc2626'
    engine.addMsg = '连接失败：' + probe.text
    return
  }
  const name = (nameRaw || '').trim() || '自定义引擎 ' + (engine.custom.length + 1)
  const id = 'custom-' + Date.now().toString(36)
  engine.custom.push({
    id,
    name,
    base: url,
    note: '自定义引擎',
    tags: [probe.depth > 1 ? '3D 多层' : '单层', probe.persons + ' 人']
  })
  engSave()
  engine.status[id] = { state: 'ok', text: probe.text }
  engine.pickId = id
  engine.addOpen = false
  engine.addMsg = ''
  addLog(`➕ 已添加自定义引擎：${name}（${url}）`, 'info')
}

/**
 * 真正切换：改 API_BASE + 清理渲染缓存（V3-2 挂钩子）+ 让目标引擎开始跑 + 重置并立即重探 AI 能力
 */
export function applyEngine(id: string): void {
  const e = engById(id)
  if (!e) return
  setApiBase(e.base)
  engine.activeId = e.id
  engSave()
  if (switchHook) {
    try {
      switchHook(e)
    } catch (err) {
      console.warn('[engine] switchHook', err)
    }
  }
  sendCommand('start')
  addLog(`⚙️ 已切换到引擎：${e.name}（${engAbsBase(e)}）`, 'info')
  // ★ 通用页面：切引擎后重置并重新探测 AI 能力（老引擎/自定义引擎可能没有 /llm/*）
  resetLlmOnEngineSwitch()
  kickAll()
}

/** 弹窗「切换到此引擎」：已是当前引擎则只记日志关窗 */
export function applyPickedEngine(): void {
  const e = engById(engine.pickId)
  if (!e) return
  if (e.id === engine.activeId) {
    closeEngineModal()
    addLog('⚙️ 已是当前引擎：' + e.name, 'info')
    return
  }
  applyEngine(engine.pickId)
  closeEngineModal()
}

/** 页面加载：恢复上次选中的引擎（只认持久化里存在的 id；?engine=new|legacy|<自定义id> 直接指定） */
export function engRestore(): void {
  engLoad()
  try {
    const want = new URLSearchParams(location.search).get('engine')
    if (want && engById(want) && want !== engine.activeId) {
      engine.pickId = want
      applyEngine(want)
      return
    }
  } catch {
    /* 忽略 */
  }
  const e = engById(engine.activeId)
  if (e && e.base) setApiBase(e.base)
  // 静默校验：保存的自定义引擎若已下线，回退到默认引擎，避免整页空转
  if (e && e.base) {
    setTimeout(() => {
      void engProbe(e).then((r) => {
        if (!r.ok) {
          addLog(`⚠️ 上次使用的引擎 ${e.name} 已不可用（${r.text}），已回退到 MASON（旧）`, 'error')
          if (engine.activeId !== 'legacy') applyEngine('legacy')
        }
      })
    }, 1500)
  }
}

export function activeEngine(): EngineDef | null {
  return engById(engine.activeId)
}