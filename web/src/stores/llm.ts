/**
 * AI 三面板状态与请求（V3-1）：分析（/llm/advice/*）、指挥（/llm/commander）、场景生成（/llm/generate）。
 *
 * 语义严格照旧页（web/legacy/fireescape.v1.html 8.5~8.7）：
 * - 判定「引擎是否提供 AI 能力」看 /llm/advice/latest 能否解析成带 enabled/status 的 JSON（老引擎对未知路径回退首页 HTML）；
 * - 不支持时三块面板统一给「切到新引擎」提示并禁用按钮；
 * - 从「不支持」切回支持 AI 的引擎后立刻补拉指挥/生成两块；
 * - 轮询节拍与并发由 stores/scheduler.ts 统一管理，本模块只暴露「单次请求 + 落状态」。
 */
import { reactive } from 'vue'
import { fetchText, getJson, postJson } from '@/api/http'
import { addLog } from '@/stores/ui'
import { pollStateOnce } from '@/stores/sim'

// ---------------------------------------------------------------- 常量（与旧页逐字一致）
export const LLM_ACTION_LABEL: Record<string, string> = {
  guidance: '指挥广播',
  hold: '就地避险',
  blockExit: '封堵出口',
  clearGuidance: '撤销广播',
  clearHold: '解除避险'
}

export const LLM_STATUS_TEXT: Record<string, string> = {
  disabled: '未启用',
  idle: '待命',
  running: '分析中…',
  ok: '已完成',
  error: '分析失败',
  budget_exhausted: '预算耗尽',
  no_run: '未加载'
}

export const LLM_SEV_COLOR: Record<string, string> = { info: '#3cdc78', warning: '#fa6', critical: '#f66' }

export const CMD_MODE_TEXT: Record<string, string> = { off: '未启用', heuristic: '规则基线', llm: 'LLM 指挥' }

export function llmUnsupportedMessage(): string {
  return (
    '当前引擎不提供 AI 能力（没有 /llm 接口）。AI 分析 / 指挥 / 场景生成由新引擎 SimEngine 提供：' +
    '点顶部「⚙️ 引擎」切到新引擎（默认 8089，start-dual.bat 可同时启动双引擎）。'
  )
}

export function llmEsc(s: unknown): string {
  return String(s == null ? '' : s).replace(/[&<>"']/g, (c) => {
    return ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' } as Record<string, string>)[c]
  })
}

export function llmFormatParams(p: unknown): string {
  if (!p || typeof p !== 'object') return ''
  const o = p as Record<string, unknown>
  return Object.keys(o)
    .map((k) => {
      const v = o[k]
      return k + '=' + (v == null ? '' : String(v))
    })
    .join(' ')
}

// ---------------------------------------------------------------- 响应类型
export interface AdviceSuggestion {
  action: string
  params?: Record<string, unknown>
  why?: string
  expectedEffect?: string
  confidence?: number
}

export interface Advice {
  severity?: string
  situation?: string
  risks?: string[]
  suggestions?: AdviceSuggestion[]
}

export interface DigestExit {
  id?: string | number
  assignedActive?: number
  evacuated?: number
  recentFlowPerSec?: number
}

export interface DigestEvent {
  type?: string
  detail?: string
}

export interface Digest {
  step?: number
  module?: string
  terminated?: boolean
  population?: {
    total?: number
    active?: number
    evacuated?: number
    incapacitated?: number
    stuck?: number
    totalReroutes?: number
  }
  smokeExposure?: { mean?: number; p90?: number; max?: number }
  exits?: DigestExit[]
  congestion?: { maxCellOccupancy?: number; crowdedCells?: number }
  events?: DigestEvent[]
}

export interface AnalystData {
  enabled?: boolean
  status?: string
  step?: number
  latencyMs?: number
  callsUsed?: number
  model?: string
  updatedAtMs?: number
  error?: string
  engine?: string
  advice?: Advice | null
  digest?: Digest | null
}

export interface CmdAction {
  action: string
  params?: Record<string, unknown>
  ok?: boolean
  error?: string
  why?: string
}

export interface CmdDecision {
  step?: number
  source?: string
  ok?: boolean
  actions?: CmdAction[]
}

export interface CmdData {
  ok?: boolean
  error?: string
  mode?: string
  modes?: string
  llmAvailable?: boolean
  decisions?: number
  actionsApplied?: number
  actionsFailed?: number
  callsUsed?: number
  maxCalls?: number
  inFlight?: boolean
  hint?: string
  lastError?: string
  lastDecision?: CmdDecision | null
}

export interface GenItem {
  scenarioId?: string
  file?: string
  name?: string
}

export interface GenHistory {
  round?: number
  ok?: boolean
  latencyMs?: number
  error?: string
}

export interface GenStateData {
  enabled?: boolean
  engineUnsupported?: boolean
  hint?: string
  generated?: GenItem[]
  last?: { history?: GenHistory[] } | null
}

export interface GenResult {
  ok?: boolean
  scenarioId?: string
  attempts?: number
  latencyMs?: number
  error?: string
  history?: GenHistory[]
}

export interface ReviewBottleneck {
  area?: string
  evidence?: string
  impact?: string
}

export interface ReviewRecommendation {
  priority?: string
  target?: string
  action?: string
  reason?: string
  expectedEffect?: string
  confidence?: number
}

export interface ReviewFloorNote {
  floor?: string
  note?: string
}

export interface BuildingReview {
  severity?: string
  summary?: string
  bottlenecks?: ReviewBottleneck[]
  recommendations?: ReviewRecommendation[]
  floorNotes?: ReviewFloorNote[]
}

export interface BuildingReviewData {
  ok?: boolean
  enabled?: boolean
  status?: string
  base?: string
  engineUnsupported?: boolean
  hint?: string
  error?: string
  model?: string
  latencyMs?: number
  attempts?: number
  at?: number
  review?: BuildingReview | null
  digest?: unknown
  last?: BuildingReviewData | null
}

export interface BuildingReviewState {
  enabled?: boolean
  engineUnsupported?: boolean
  base?: string
  hint?: string
  last?: BuildingReviewData | null
}

// ---------------------------------------------------------------- 仿真复盘报告（V3-15）：GET/POST /llm/debrief
export interface DebriefProblem {
  issue?: string
  evidence?: string
  impact?: string
}

export interface DebriefRecommendation {
  priority?: string
  target?: string
  action?: string
  reason?: string
  expectedEffect?: string
  confidence?: number
}

export interface DebriefReview {
  verdict?: string
  summary?: string
  strengths?: string[]
  problems?: DebriefProblem[]
  recommendations?: DebriefRecommendation[]
  nextExperiments?: string[]
}

export interface DebriefRunStatus {
  loaded?: boolean
  finalized?: boolean
  terminated?: boolean
  step?: number
  time?: number
  terminationReason?: string
}

export interface DebriefData {
  ok?: boolean
  enabled?: boolean
  status?: string
  scenarioId?: string
  engineUnsupported?: boolean
  hint?: string
  error?: string
  model?: string
  latencyMs?: number
  attempts?: number
  at?: number
  review?: DebriefReview | null
  digest?: unknown
  runStatus?: DebriefRunStatus
  last?: DebriefData | null
}

export interface DebriefState {
  enabled?: boolean
  engineUnsupported?: boolean
  scenarioId?: string
  hint?: string
  runStatus?: DebriefRunStatus
  last?: DebriefData | null
}

// ---------------------------------------------------------------- 状态
export const llm = reactive({
  /** 当前引擎不提供 /llm（三面板统一降级） */
  unsupported: false,
  lastStatus: '' as string,
  lastStep: -1,
  analyst: {
    data: null as AnalystData | null
  },
  cmd: {
    data: null as CmdData | null
  },
  gen: {
    state: null as GenStateData | null,
    /** null = 尚未从服务端拿到过 generated 列表（旧页初始文案为「—」） */
    generated: null as GenItem[] | null,
    history: [] as GenHistory[],
    busy: false,
    statusText: '尚未生成',
    statusColor: '#9cf'
  },
  review: {
    state: null as BuildingReviewState | null,
    data: null as BuildingReviewData | null,
    busy: false,
    statusText: '尚未诊断',
    statusColor: '#9cf'
  },
  debrief: {
    state: null as DebriefState | null,
    data: null as DebriefData | null,
    busy: false,
    statusText: '尚未复盘',
    statusColor: '#9cf'
  }
})

function markUnsupported(): void {
  if (llm.unsupported) return
  llm.unsupported = true
}

/** 切引擎时调用：重置降级标记（与旧页 engApply 里 llmUnsupported=false 一致） */
export function resetLlmOnEngineSwitch(): void {
  llm.unsupported = false
  llm.review.state = null
  llm.review.data = null
  llm.review.busy = false
  llm.review.statusText = '尚未诊断'
  llm.review.statusColor = '#9cf'
  llm.debrief.state = null
  llm.debrief.data = null
  llm.debrief.busy = false
  llm.debrief.statusText = '尚未复盘'
  llm.debrief.statusColor = '#9cf'
}

// ---------------------------------------------------------------- 分析师：GET /llm/advice/latest
function renderAnalyst(d: AnalystData): void {
  const status = d.status || 'no_run'
  const enabled = !!d.enabled
  // 新的一次分析完成（步号变了且 status=ok）时顺手提示，便于知道结果已刷新
  if (enabled && status === 'ok' && d.advice && (llm.lastStep !== d.step || llm.lastStatus !== 'ok')) {
    addLog(`AI 态势分析已更新（第 ${d.step} 步，严重度 ${d.advice.severity || 'info'}）`, 'info')
  }
  llm.lastStatus = status
  if (status === 'ok') llm.lastStep = d.step == null ? -1 : d.step
  llm.analyst.data = d
}

export async function pollAnalystOnce(): Promise<void> {
  let text: string
  try {
    // 用 text + JSON.parse 而不是 r.json()：老引擎/自定义引擎对未知路径会回退成首页 HTML（200），
    // 必须把「非 JSON」识别成「当前引擎不支持 AI」，不能静默吞掉。
    const r = await fetchText('/llm/advice/latest', { cache: 'no-store', timeoutMs: 6000 })
    text = r.text
  } catch {
    /* 引擎暂时不可达：保留现状，下一轮再试 */
    return
  }
  let d: unknown = null
  try {
    d = JSON.parse(text)
  } catch {
    d = null
  }
  if (!d || typeof d !== 'object' || !('enabled' in d || 'status' in d)) {
    markUnsupported()
    return
  }
  if (llm.unsupported) {
    // 从「不支持」的引擎切回支持 AI 的引擎：恢复按钮并立即刷新另外两块面板
    llm.unsupported = false
    void pollCommanderOnce()
    void pollGeneratorOnce()
    void pollDebriefOnce()
  }
  renderAnalyst(d as AnalystData)
}

/** POST /llm/analyze（立即分析；服务端异步跑，结果靠轮询拿） */
export async function analyzeNow(): Promise<void> {
  if (llm.unsupported) {
    addLog('当前引擎不支持 AI 能力：请先切到新引擎 SimEngine（8089）', 'warn')
    return
  }
  try {
    const d = await postJson<{ ok?: boolean; error?: string; status?: string }>('/llm/analyze', undefined, 10000)
    if (!d.ok) {
      addLog(`AI 分析不可用：${d.error || d.status || '未知原因'}`, 'warn')
      void pollAnalystOnce()
      return
    }
    addLog('已提交 AI 态势分析，等待模型返回…', 'info')
    void pollAnalystOnce()
  } catch (e) {
    addLog(`AI 分析请求失败：${e}`, 'error')
  }
}

/** POST /llm/advice/apply：采纳一条建议（服务端再校验一遍后走既有干预通道） */
export async function applySuggestion(i: number): Promise<void> {
  const a = llm.analyst.data?.advice
  const s = a && a.suggestions ? a.suggestions[i] : undefined
  if (!s) return
  try {
    const d = await postJson<{ ok?: boolean; error?: string; step?: number }>(
      '/llm/advice/apply',
      { action: s.action, params: s.params || {} },
      10000
    )
    if (!d.ok) {
      addLog(`AI 建议采纳失败：${d.error || ''}`, 'error')
      return
    }
    addLog(
      `已采纳 AI 建议：${LLM_ACTION_LABEL[s.action] || s.action} ${llmFormatParams(s.params)}（第 ${d.step} 步）`,
      'info'
    )
    // 指挥广播只有 coordinated 模块消费；default 模块下广播不改变个体路径，必须明确提示，避免误以为已生效
    if (s.action === 'guidance') {
      getJson<{ guidance?: { exitId?: unknown; consumedByModule?: boolean } }>('/state', 3000)
        .then((st) => {
          const g = st && st.guidance
          if (g && g.exitId && g.consumedByModule === false) {
            addLog('注意：当前智能体模块不消费指挥广播（仅 coordinated 模块生效），本次广播不会改变个体路径', 'warn')
          }
        })
        .catch(() => undefined)
    }
    void pollStateOnce()
  } catch (e) {
    addLog(`AI 建议采纳请求失败：${e}`, 'error')
  }
}

// ---------------------------------------------------------------- 指挥员：GET/POST /llm/commander
export async function pollCommanderOnce(): Promise<void> {
  if (llm.unsupported) return
  try {
    const r = await fetchText('/llm/commander', { timeoutMs: 6000 })
    let d: unknown = null
    try {
      d = JSON.parse(r.text)
    } catch {
      d = null
    }
    if (d && typeof d === 'object' && 'mode' in d) llm.cmd.data = d as CmdData
  } catch {
    /* 引擎暂时不可达时静默 */
  }
}

export async function setCommanderMode(mode: string): Promise<void> {
  if (llm.unsupported) {
    addLog('当前引擎不支持 AI 指挥：请先切到新引擎 SimEngine（8089）', 'warn')
    return
  }
  try {
    const r = await fetchText('/llm/commander?mode=' + encodeURIComponent(mode), { method: 'POST', timeoutMs: 8000 })
    const d = JSON.parse(r.text) as CmdData
    if (d.ok === false) {
      addLog(`切换指挥模式失败：${d.error || ''}`, 'warn')
    } else if (d.ok === true) {
      addLog(`指挥模式已切换为：${CMD_MODE_TEXT[mode] || mode}`, 'info')
    }
    llm.cmd.data = d
  } catch (e) {
    addLog(`指挥模式切换请求失败：${e}`, 'error')
  }
}

// ---------------------------------------------------------------- 场景生成器：GET/POST /llm/generate
function applyGenState(d: GenStateData): void {
  llm.gen.state = d
  if (d.generated) llm.gen.generated = d.generated
  if (d.last && !llm.gen.busy) llm.gen.history = d.last.history || []
  if (d.engineUnsupported) {
    llm.gen.statusText = '当前引擎不支持场景生成'
    llm.gen.statusColor = '#fa6'
  }
}

export async function pollGeneratorOnce(): Promise<void> {
  if (llm.unsupported) return
  try {
    const r = await fetchText('/llm/generate', { timeoutMs: 6000 })
    let d: unknown = null
    try {
      d = JSON.parse(r.text)
    } catch {
      d = null
    }
    if (!d || typeof d !== 'object' || !('enabled' in d || 'engineUnsupported' in d)) return
    applyGenState(d as GenStateData)
  } catch {
    /* 引擎暂时不可达时静默 */
  }
}

export async function runGenerate(requirementRaw: string): Promise<void> {
  if (llm.gen.busy) return
  if (llm.unsupported) {
    addLog('当前引擎不支持 AI 场景生成：请先切到新引擎 SimEngine（8089）', 'warn')
    return
  }
  const requirement = requirementRaw.trim()
  if (!requirement) {
    llm.gen.statusColor = '#fa6'
    llm.gen.statusText = '请先填写场景需求'
    return
  }
  llm.gen.busy = true
  llm.gen.statusColor = '#9cf'
  llm.gen.statusText = '正在生成（最多 3 轮，单轮可能 15~45s，请稍候）…'
  try {
    // 单次生成最多 3 轮 × 单轮 15~45s：给足 180s
    const d = await postJson<GenResult>('/llm/generate', { requirement }, 180000)
    llm.gen.busy = false
    if (d.ok) {
      llm.gen.statusColor = '#3cdc78'
      llm.gen.statusText = `生成成功：${d.scenarioId || ''}（${d.attempts} 轮 · ${((d.latencyMs || 0) / 1000).toFixed(1)}s）`
      addLog(
        `AI 场景生成成功：${d.scenarioId || ''}（${d.attempts} 轮，${((d.latencyMs || 0) / 1000).toFixed(1)}s）`,
        'info'
      )
    } else {
      llm.gen.statusColor = '#f88'
      llm.gen.statusText = `生成失败：${d.error || '未知原因'}`
      addLog(`AI 场景生成失败：${d.error || '未知原因'}`, 'warn')
    }
    llm.gen.history = d.history || []
    void pollGeneratorOnce()
  } catch (e) {
    llm.gen.busy = false
    llm.gen.statusColor = '#f88'
    llm.gen.statusText = `生成请求失败：${e}`
    addLog(`AI 场景生成请求失败：${e}`, 'error')
    void pollGeneratorOnce()
  }
}

// ---------------------------------------------------------------- 全楼同场 AI 诊断：GET/POST /llm/buildingReview
function reviewDoneStatus(d: BuildingReviewData): void {
  const bits: string[] = []
  if ((d.latencyMs ?? 0) > 0) bits.push(((d.latencyMs as number) / 1000).toFixed(1) + 's')
  if (d.model) bits.push(d.model)
  if (d.attempts) bits.push(d.attempts + ' 轮')
  llm.review.statusColor = '#3cdc78'
  llm.review.statusText = '诊断完成' + (bits.length ? '（' + bits.join(' · ') + '）' : '')
}

export async function pollBuildingReviewOnce(): Promise<void> {
  if (llm.unsupported) return
  try {
    const r = await fetchText('/llm/buildingReview', { timeoutMs: 6000 })
    let d: unknown = null
    try {
      d = JSON.parse(r.text)
    } catch {
      d = null
    }
    if (!d || typeof d !== 'object' || !('enabled' in d || 'engineUnsupported' in d)) {
      // /llm/buildingReview 非 JSON（无 /llm 的一体化引擎回退首页 HTML）→ 与分析师一致的统一降级
      markUnsupported()
      llm.review.state = {
        enabled: false,
        engineUnsupported: true,
        base: 'teaching-building',
        hint: llmUnsupportedMessage(),
        last: null
      }
      llm.review.data = null
      llm.review.statusText = '当前引擎不支持全楼诊断'
      llm.review.statusColor = '#fa6'
      return
    }
    const st = d as BuildingReviewState
    llm.review.state = {
      enabled: !!st.enabled,
      engineUnsupported: !!st.engineUnsupported,
      base: st.base || 'teaching-building',
      hint: st.hint || '',
      last: st.last || null
    }
    if (st.engineUnsupported) {
      if (!llm.review.busy) {
        llm.review.statusText = '当前引擎不支持全楼诊断'
        llm.review.statusColor = '#fa6'
      }
      return
    }
    if (st.last && !llm.review.data && !llm.review.busy) {
      llm.review.data = st.last
      reviewDoneStatus(st.last)
    } else if (!llm.review.busy && !llm.review.data) {
      if (st.enabled) {
        llm.review.statusText = '尚未诊断'
        llm.review.statusColor = '#9cf'
      } else {
        llm.review.statusText = '未配置 LLM'
        llm.review.statusColor = '#fa6'
      }
    }
  } catch {
    /* 引擎暂时不可达时静默 */
  }
}

export async function runBuildingReview(): Promise<void> {
  if (llm.review.busy) return
  if (llm.unsupported) {
    addLog('当前引擎不支持全楼同场 AI 诊断：请先切到新引擎 SimEngine（8089）', 'warn')
    return
  }
  const st = llm.review.state
  if (st && st.engineUnsupported) {
    addLog('当前引擎不支持全楼同场 AI 诊断：请切到新引擎 SimEngine（8089）', 'warn')
    return
  }
  if (st && !st.enabled) {
    addLog('未配置 LLM：请在 config/llm.properties 写入硅基流动 apiKey 后重启服务', 'warn')
    return
  }
  llm.review.busy = true
  llm.review.statusColor = '#9cf'
  llm.review.statusText = '正在汇总四层并调用模型（汇总约 3s，模型通常 10~40s）…'
  try {
    // 汇总（四层独立 + 折展同场约 3s）+ 最多 2 轮 LLM × 45s：给足 180s
    const d = await postJson<BuildingReviewData>(
      '/llm/buildingReview',
      { base: (st && st.base) || 'teaching-building' },
      180000
    )
    llm.review.busy = false
    if (d.engineUnsupported) {
      llm.review.state = {
        ...(llm.review.state || {}),
        enabled: false,
        engineUnsupported: true,
        hint: d.hint || d.error || ''
      }
      llm.review.statusText = '当前引擎不支持全楼诊断'
      llm.review.statusColor = '#fa6'
      addLog(d.error || d.hint || '当前引擎不支持全楼诊断', 'warn')
      return
    }
    if (d.ok && d.review) {
      d.at = d.at || Date.now()
      llm.review.data = d
      reviewDoneStatus(d)
      addLog('全楼同场 AI 诊断完成：' + llm.review.statusText, 'info')
    } else {
      llm.review.statusColor = '#f88'
      llm.review.statusText = '诊断失败：' + (d.error || '未知原因')
      addLog('全楼同场 AI 诊断失败：' + (d.error || '未知原因'), 'warn')
    }
  } catch (e) {
    llm.review.busy = false
    llm.review.statusColor = '#f88'
    llm.review.statusText = `诊断请求失败：${e}`
    addLog(`全楼同场 AI 诊断请求失败：${e}`, 'error')
  }
}

// ---------------------------------------------------------------- 仿真复盘报告（V3-15）：GET/POST /llm/debrief
const DEBRIEF_VERDICT_LABEL: Record<string, string> = {
  success: '成功',
  partial: '部分成功',
  failed: '失败',
  inconclusive: '数据不足/阶段性'
}
const DEBRIEF_VERDICT_COLOR: Record<string, string> = {
  success: '#3cdc78',
  partial: '#fa6',
  failed: '#f88',
  inconclusive: '#9cf'
}

export function debriefVerdictLabel(v?: string): string {
  return DEBRIEF_VERDICT_LABEL[v || ''] || '数据不足/阶段性'
}

export function debriefVerdictColor(v?: string): string {
  return DEBRIEF_VERDICT_COLOR[v || ''] || '#9cf'
}

function debriefDoneStatus(d: DebriefData): void {
  const bits: string[] = []
  const verdict = d.review && d.review.verdict ? d.review.verdict : ''
  bits.push(debriefVerdictLabel(verdict))
  if ((d.latencyMs ?? 0) > 0) bits.push(((d.latencyMs as number) / 1000).toFixed(1) + 's')
  if (d.model) bits.push(d.model)
  if (d.attempts) bits.push(d.attempts + ' 轮')
  llm.debrief.statusColor = debriefVerdictColor(verdict)
  llm.debrief.statusText = '复盘完成（' + bits.join(' · ') + '）'
}

export async function pollDebriefOnce(): Promise<void> {
  if (llm.unsupported) return
  try {
    const r = await fetchText('/llm/debrief', { timeoutMs: 6000 })
    let d: unknown = null
    try {
      d = JSON.parse(r.text)
    } catch {
      d = null
    }
    if (!d || typeof d !== 'object' || !('enabled' in d || 'engineUnsupported' in d)) {
      // /llm/debrief 非 JSON（无 /llm 的一体化引擎回退首页 HTML）→ 与分析师一致的统一降级
      markUnsupported()
      llm.debrief.state = {
        enabled: false,
        engineUnsupported: true,
        scenarioId: '',
        hint: llmUnsupportedMessage(),
        runStatus: { loaded: false },
        last: null
      }
      llm.debrief.data = null
      llm.debrief.statusText = '当前引擎不支持复盘报告'
      llm.debrief.statusColor = '#fa6'
      return
    }
    const st = d as DebriefState
    llm.debrief.state = {
      enabled: !!st.enabled,
      engineUnsupported: !!st.engineUnsupported,
      scenarioId: st.scenarioId || '',
      hint: st.hint || '',
      runStatus: st.runStatus || { loaded: false },
      last: st.last || null
    }
    if (st.engineUnsupported) {
      if (!llm.debrief.busy) {
        llm.debrief.statusText = '当前引擎不支持复盘报告'
        llm.debrief.statusColor = '#fa6'
      }
      return
    }
    if (!llm.debrief.busy && llm.debrief.data && llm.debrief.state &&
        (llm.debrief.state.scenarioId || '') !== (llm.debrief.data.scenarioId || '')) {
      // 切换/重载场景后不展示上一次场景的旧复盘
      llm.debrief.data = null
      llm.debrief.statusText = '尚未复盘'
      llm.debrief.statusColor = '#9cf'
    }
    if (st.last && !llm.debrief.data && !llm.debrief.busy) {
      llm.debrief.data = st.last
      debriefDoneStatus(st.last)
    } else if (!llm.debrief.busy && !llm.debrief.data) {
      if (st.enabled) {
        llm.debrief.statusText = '尚未复盘'
        llm.debrief.statusColor = '#9cf'
      } else {
        llm.debrief.statusText = '未配置 LLM'
        llm.debrief.statusColor = '#fa6'
      }
    }
  } catch {
    /* 引擎暂时不可达时静默 */
  }
}

export async function runDebrief(): Promise<void> {
  if (llm.debrief.busy) return
  if (llm.unsupported) {
    addLog('当前引擎不支持仿真复盘报告：请先切到新引擎 SimEngine（8089）', 'warn')
    return
  }
  const st = llm.debrief.state
  if (st && st.engineUnsupported) {
    addLog('当前引擎不支持仿真复盘报告：请切到新引擎 SimEngine（8089）', 'warn')
    return
  }
  if (st && !st.enabled) {
    addLog('未配置 LLM：请在 config/llm.properties 写入硅基流动 apiKey 后重启服务', 'warn')
    return
  }
  llm.debrief.busy = true
  llm.debrief.statusColor = '#9cf'
  llm.debrief.statusText = '正在汇总本次运行事实并调用模型（通常 10~45s）…'
  try {
    // 服务端最多 2 轮 LLM × 45s：给足 180s
    const d = await postJson<DebriefData>('/llm/debrief', {}, 180000)
    llm.debrief.busy = false
    if (d.engineUnsupported) {
      llm.debrief.state = {
        ...(llm.debrief.state || {}),
        enabled: false,
        engineUnsupported: true,
        hint: d.hint || d.error || ''
      }
      llm.debrief.statusText = '当前引擎不支持复盘报告'
      llm.debrief.statusColor = '#fa6'
      addLog(d.error || d.hint || '当前引擎不支持复盘报告', 'warn')
      return
    }
    if (d.ok && d.review) {
      d.at = d.at || Date.now()
      llm.debrief.data = d
      debriefDoneStatus(d)
      addLog('仿真复盘报告完成：' + llm.debrief.statusText, 'info')
    } else {
      llm.debrief.statusColor = '#f88'
      llm.debrief.statusText = '复盘失败：' + (d.error || '未知原因')
      addLog('仿真复盘报告失败：' + (d.error || '未知原因'), 'warn')
    }
  } catch (e) {
    llm.debrief.busy = false
    llm.debrief.statusColor = '#f88'
    llm.debrief.statusText = `复盘请求失败：${e}`
    addLog(`仿真复盘报告请求失败：${e}`, 'error')
  }
}

/** GET /loadScenario?name=...：加载已生成场景 */
export async function loadGeneratedScenario(name: string): Promise<void> {
  if (!name) return
  try {
    const d = await getJson<{ ok?: boolean; error?: string; scenario?: string }>(
      '/loadScenario?name=' + encodeURIComponent(name),
      15000
    )
    if (!d || !d.ok) {
      addLog(`加载生成场景失败：${(d && d.error) || '未知原因'}`, 'warn')
      return
    }
    addLog(`已加载生成场景：${d.scenario || name}`, 'info')
    void pollStateOnce()
  } catch (e) {
    addLog(`加载生成场景请求失败：${e}`, 'error')
  }
}