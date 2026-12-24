/**
 * 引擎弹窗「构件」区（V3-3 从旧页 5501–5933 迁移）：
 *   /components 清单（智能体 / 火焰 / 烟气 / 环境 / 设施）→ 模块自述的可调参数（勾选 / 数字 / 下拉 / 多选零件）
 *   → 「应用构件设置」（POST /reconfigure，重建仿真）或「⚡ 立即生效」（hot，不清零）。
 *
 * 与旧页差异：
 *  - 旧页在 DOM 上 querySelectorAll('[data-agentopt]') 收集参数，这里改为 comp.form 响应式表单（同一份校验逻辑）；
 *  - 环境渲染器（bim-glb / procedural / grid2d）是纯前端视图，存 stage 的 envRenderer + localStorage；
 *  - 引擎基址取当前 API_BASE（getApiBase() 为空即同源），不再单独传 engine 对象。
 */
import { reactive } from 'vue'
import { getApiBase, postJson, rawFetch } from '@/api/http'
import { addLog } from '@/stores/ui'
import { stageGetEnvRenderer, stageOnEngineSwitch, stageSetEnvRenderer } from '@/stores/bridge'
import { refreshModuleInfo } from '@/stores/intervention'
import { syncModelPickFromRenderer } from '@/stores/model'

export interface CompOptionItem {
  id: string
  label?: string
  version?: string
  requires?: string[]
  description?: string
}

export interface AgentOptionSpec {
  key: string
  module?: string
  label: string
  type: string
  default?: unknown
  min?: number | string | null
  max?: number | string | null
  unit?: string
  help?: string
  hot?: boolean
  values?: string[]
  valueLabels?: string[]
}

export interface FacilityItem {
  type: string
  facilityId: string
}

export interface CompResp {
  ok?: boolean
  error?: string
  code?: string
  step?: number
  applied?: string[]
  selection?: string
  ignoredOptions?: string[]
  current?: {
    agents?: string
    fire?: string
    smoke?: string
    environment?: string
    facilities?: FacilityItem[]
  }
  options?: {
    agents?: CompOptionItem[]
    fire?: CompOptionItem[]
    smoke?: CompOptionItem[]
    environment?: CompOptionItem[]
    environmentRenderers?: CompOptionItem[]
    agentOptions?: AgentOptionSpec[]
    facilities?: unknown
  }
  agentOptionsActive?: Record<string, string | number | boolean>
  agentOptionsHot?: Record<string, string | number | boolean>
}

export type FormVal = string | boolean | string[]

export const comp = reactive({
  loaded: false,
  state: null as CompResp | null,
  msg: '',
  msgColor: '#6b7280',
  /** 下拉当前选中（/components 返回后按 current 初始化） */
  agents: '',
  fire: '',
  smoke: '',
  env: '',
  /** 渲染器（纯前端视图） */
  envRenderer: 'bim-glb',
  /** 模块选项表单：key → 值（boolean / layer[] / 其余 string） */
  form: {} as Record<string, FormVal>
})

function absOf(): string {
  return getApiBase() || location.origin
}

function notSupportedMsg(abs: string): string {
  return (
    '该引擎没有 /components 接口：' +
    abs +
    '（旧引擎 MASON 是一体化 SimState，不支持构件装配；切到新引擎后可用）'
  )
}

/** 面板显示的实际生效值 = 启动配置 + 运行期热改覆盖 */
function activeMerged(): Record<string, string | number | boolean> {
  const s = comp.state
  if (!s) return {}
  return Object.assign({}, s.agentOptionsActive || {}, s.agentOptionsHot || {})
}

/** 按当前选中的智能体模块重建模块选项表单（默认值 + 已生效覆盖） */
export function buildAgentForm(moduleId: string): void {
  const s = comp.state
  if (!s || !s.ok) {
    comp.form = {}
    return
  }
  const active = activeMerged()
  const list = (s.options && s.options.agentOptions) || []
  const form: Record<string, FormVal> = {}
  list.forEach((o) => {
    if (o.module && moduleId && o.module !== moduleId) return
    const raw = active[o.key] != null ? active[o.key] : o.default
    if (o.type === 'boolean') {
      form[o.key] = String(raw).toLowerCase() !== 'false' && String(raw) !== '0'
    } else if (o.type === 'layer') {
      form[o.key] = String(raw == null ? '' : raw)
        .split(',')
        .map((x) => x.trim())
        .filter((x) => !!x)
    } else {
      form[o.key] = raw == null ? '' : String(raw)
    }
  })
  comp.form = form
}

/** 当前引擎的模块选项规格（供模板渲染 & 收集校验） */
export function specsForModule(): AgentOptionSpec[] {
  const list = (comp.state && comp.state.options && comp.state.options.agentOptions) || []
  return list.filter((o) => !o.module || o.module === comp.agents)
}

export async function loadComponents(): Promise<void> {
  comp.state = null
  comp.loaded = false
  comp.form = {}
  const abs = absOf()
  const r = await rawFetch(abs + '/components', 6000)
  if (!r.ok || r.status === undefined) {
    comp.state = { ok: false, error: '连不上引擎：' + abs + '（服务未启动 / 地址错 / 未允许跨域）' }
    comp.loaded = true
    return
  }
  // 老引擎没有 /components，其根路径兜底会返回 HTML（200）：按能否解析成 JSON 判定而不是只看状态码
  let parsed: CompResp | null = null
  try {
    parsed = JSON.parse(r.text) as CompResp
  } catch {
    parsed = null
  }
  if (r.status !== 200 || !parsed) {
    comp.state = { ok: false, error: notSupportedMsg(abs) }
    comp.loaded = true
    return
  }
  if (!parsed.ok) {
    comp.state = { ok: false, error: parsed.error || '该引擎不支持构件清单' }
    comp.loaded = true
    return
  }
  comp.state = parsed
  comp.loaded = true
  const cur = parsed.current || {}
  comp.agents = cur.agents || ''
  comp.fire = cur.fire || ''
  comp.smoke = cur.smoke || ''
  comp.env = cur.environment || ''
  comp.envRenderer = stageGetEnvRenderer()
  buildAgentForm(comp.agents)
}

/** 智能体下拉切换：只重绘「模型选项」区（不重置已选中的模块值） */
export function onAgentsChanged(): void {
  buildAgentForm(comp.agents)
}

/**
 * 收集面板上的模型选项：只发改过默认值的；同时按 spec 做本地校验，
 * 非法值在发请求前就拦下（错误文案带标签与范围），不把无效请求打到后端。
 */
export function collectAgentOptions(): { opts: Record<string, string>; errors: string[] } {
  const out: Record<string, string> = {}
  const errors: string[] = []
  const specs = specsForModule()
  for (const spec of specs) {
    const key = spec.key
    const val = comp.form[key]
    let v: string
    if (spec.type === 'boolean') {
      v = val ? 'true' : 'false'
    } else if (spec.type === 'layer') {
      const picked = Array.isArray(val) ? val.slice() : []
      v = picked.join(',')
      const vals = spec.values || []
      let bad = ''
      for (const pk of picked) {
        if (vals.length && vals.indexOf(pk) < 0) {
          bad = pk
          break
        }
      }
      if (bad) {
        errors.push((spec.label || key) + ' 含未知零件 ' + bad)
        continue
      }
    } else if (spec.type === 'enum') {
      v = String(val == null ? '' : val).trim()
      if (v === '') continue
      const vals = spec.values || []
      if (vals.length && vals.indexOf(v) < 0) {
        errors.push((spec.label || key) + ' 只能取 ' + vals.join('/'))
        continue
      }
    } else {
      v = String(val == null ? '' : val).trim()
      if (v === '') continue
      const d = Number(v)
      const label = spec.label || key
      if (!isFinite(d)) {
        errors.push(label + ' 需为数值')
        continue
      }
      if (spec.type === 'int' && !Number.isInteger(d)) {
        errors.push(label + ' 需为整数')
        continue
      }
      const lo = spec.min != null && spec.min !== '' ? Number(spec.min) : -Infinity
      const hi = spec.max != null && spec.max !== '' ? Number(spec.max) : Infinity
      if (d < lo || d > hi) {
        errors.push(
          label + ' 应在 [' + (isFinite(lo) ? lo : '−∞') + ', ' + (isFinite(hi) ? hi : '+∞') + ']，当前 ' + v
        )
        continue
      }
    }
    if (spec.default == null || String(v) !== String(spec.default)) out[key] = v
  }
  return { opts: out, errors }
}

export function optionRaw(o: AgentOptionSpec): FormVal {
  return comp.form[o.key] != null ? comp.form[o.key] : o.type === 'layer' ? [] : ''
}

export function optionBool(o: AgentOptionSpec): boolean {
  return !!comp.form[o.key]
}

export function optionStr(o: AgentOptionSpec): string {
  const v = comp.form[o.key]
  return typeof v === 'string' ? v : ''
}

export function optionLayers(o: AgentOptionSpec): string[] {
  const v = comp.form[o.key]
  return Array.isArray(v) ? v : []
}

export function setOptionBool(key: string, v: boolean): void {
  comp.form[key] = v
}

export function setOptionStr(key: string, v: string): void {
  comp.form[key] = v
}

export function toggleOptionLayer(key: string, value: string, checked: boolean): void {
  const cur = Array.isArray(comp.form[key]) ? (comp.form[key] as string[]).slice() : []
  const i = cur.indexOf(value)
  if (checked && i < 0) cur.push(value)
  if (!checked && i >= 0) cur.splice(i, 1)
  comp.form[key] = cur
}

export function hotKeys(): string[] {
  return Object.keys((comp.state && comp.state.agentOptionsHot) || {})
}

function setMsg(color: string, text: string): void {
  comp.msgColor = color
  comp.msg = text
}

/** 应用构件设置：POST /reconfigure → 重建仿真 / 重载楼体；只换渲染器时不打扰后端 */
export async function applyComponents(): Promise<void> {
  const s = comp.state
  if (!s || !s.ok) return
  const payload: Record<string, unknown> = {}
  const opts = s.options || {}
  if (opts.agents && opts.agents.length) payload.agents = comp.agents
  if (opts.fire && opts.fire.length) payload.fire = comp.fire
  if (opts.smoke && opts.smoke.length) payload.smoke = comp.smoke
  if (opts.environment && opts.environment.length) payload.env = comp.env
  const collected = collectAgentOptions()
  if (collected.errors.length) {
    setMsg('#dc2626', '参数不合格：' + collected.errors.join('；'))
    return
  }
  const agentOpts = collected.opts
  if (Object.keys(agentOpts).length) payload.opts = agentOpts
  const rendererId = comp.envRenderer
  const prevRenderer = stageGetEnvRenderer()
  if (rendererId && rendererId !== prevRenderer) {
    stageSetEnvRenderer(rendererId)
    // V3-7b：弹窗里换渲染器时同步顶栏模型下拉（教学楼/外观模型/BIM）
    syncModelPickFromRenderer()
  }

  // 只换渲染器：纯前端视图，无需打扰后端，也不需要重建仿真
  if (Object.keys(payload).length === 0) {
    setMsg('#16a34a', '渲染器已切换为 ' + rendererId + '（仿真状态不变）')
    stageOnEngineSwitch()
    addLog('🎨 环境渲染器切换为 ' + rendererId, 'info')
    return
  }
  setMsg('#6b7280', '正在应用构件设置…')
  try {
    const d = await postJson<CompResp>('/reconfigure', payload, 30000)
    if (!d.ok) {
      setMsg('#dc2626', (d.code ? '[' + d.code + '] ' : '') + (d.error || '应用失败'))
      return
    }
    const cur = d.current || {}
    if (d.ignoredOptions && d.ignoredOptions.length) {
      addLog('⚠ 未识别的参数（已忽略）：' + d.ignoredOptions.join(', '), 'warn')
    }
    setMsg(
      '#16a34a',
      cur.environment && !cur.fire
        ? '环境已切换 · ' + cur.environment + '（只读视图，仿真状态保留）'
        : '已重建 · 火 ' +
            cur.fire +
            ' / 烟 ' +
            cur.smoke +
            ' / 智能体 ' +
            cur.agents +
            (cur.environment ? ' / 环境 ' + cur.environment : '')
    )
    stageOnEngineSwitch()
    addLog('🧩 构件已应用：' + JSON.stringify(cur), 'info')
    void refreshModuleInfo()
    await loadComponents()
  } catch (e) {
    setMsg('#dc2626', '请求失败：' + (e && (e as Error).message ? (e as Error).message : e))
  }
}

/**
 * 只把标「热」的参数推给运行中的模块：不重建、不清零，下一步立即生效。
 * 面板上还有非热参数被改动时直接拒绝，避免「以为都生效了、其实一半没进」。
 */
export async function applyHot(): Promise<void> {
  const s = comp.state
  if (!s || !s.ok) return
  const specs: Record<string, AgentOptionSpec> = {}
  ;((s.options && s.options.agentOptions) || []).forEach((o) => {
    specs[o.key] = o
  })
  const collected = collectAgentOptions()
  if (collected.errors.length) {
    setMsg('#dc2626', '参数不合格：' + collected.errors.join('；'))
    return
  }
  const hotOpts: Record<string, string> = {}
  const coldKeys: string[] = []
  Object.keys(collected.opts).forEach((k) => {
    if (specs[k] && specs[k].hot) hotOpts[k] = collected.opts[k]
    else coldKeys.push(k)
  })
  if (coldKeys.length) {
    setMsg('#dc2626', '这些参数不支持热改，请点「应用构件设置」重建：' + coldKeys.join('、'))
    return
  }
  if (!Object.keys(hotOpts).length) {
    setMsg('#6b7280', '没有改动的可热改参数')
    return
  }
  const cur = s.current || {}
  setMsg('#6b7280', '正在热更新…')
  try {
    const d = await postJson<CompResp>('/reconfigure', { agents: cur.agents, hot: true, opts: hotOpts }, 30000)
    if (!d.ok) {
      setMsg('#dc2626', (d.code ? '[' + d.code + '] ' : '') + (d.error || '热更新失败'))
      return
    }
    setMsg('#16a34a', '已热更新 ' + (d.applied || []).length + ' 项（第 ' + d.step + ' 步，状态未清零）')
    addLog('⚡ 参数热更新（未重建）：' + JSON.stringify(d.applied), 'info')
    await loadComponents()
  } catch (e) {
    setMsg('#dc2626', '请求失败：' + (e && (e as Error).message ? (e as Error).message : e))
  }
}