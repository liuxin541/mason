/**
 * 干预台状态与动作（V3-3 从旧页 6215–6728 迁移）：
 *   模块读数（/components.current.moduleInfo）/ 指挥广播（/guidance）/ 出口封堵（/blockExit）/
 *   就地避险停令（/hold）/ 参数预设（/reconfigure hot + /hold + 剂量变更点）/ 深链 ?preset=&at=。
 *
 * DOM 解耦：旧页读写 #gdExitSel / #hdSteps 等输入框，这里改为 `iv` 响应式表单字段，组件 v-model 绑定。
 */
import { reactive } from 'vue'
import { getJson, postJson } from '@/api/http'
import { addLog } from '@/stores/ui'
import { pollStateOnce, sim } from '@/stores/sim'
import { doseMarkFork, getDoseLastStep } from '@/stores/dose'

export interface ModuleInfo {
  known?: number
  avgLearnStep?: number
  discoverCells?: number
  shareRadius?: number
  trustMargin?: number
  holdSteps?: number
  stopDuty?: number
  orderHoldPeriod?: number
  orderHoldStagger?: boolean
  orderHoldWaits?: number
  holdWaits?: number
  stopDutyWaits?: number
  crowdSteps?: number
}

export interface ExitInfo {
  exitId?: string
  label?: string
  [k: string]: unknown
}

export interface Preset {
  id: string
  label: string
  opts: Record<string, string>
  hold?: { steps: number; scope?: string; period?: number; stagger?: boolean }
}

/**
 * 参数预设：一键复现实验里验过的档位（旧页 DOSE_PRESETS 原样）。
 * 每档只写「热参数」的差量；hold 给了就下发停令，没给就解除停令。
 * 键名必须是 mason.* 命名空间，/reconfigure 只收这个前缀。
 */
export const DOSE_PRESETS: Preset[] = [
  {
    id: 'base',
    label: '基线：三通道全关（不动行为零件）',
    opts: { 'mason.behavior.stopDuty': '0', 'mason.behavior.crowdSlowdown': '0', 'mason.behavior.holdSteps': '0' }
  },
  {
    id: 'duty10',
    label: '停止 10%：便宜段（BIM +93%）',
    opts: { 'mason.behavior.stopDuty': '0.10', 'mason.behavior.crowdSlowdown': '0' }
  },
  {
    id: 'duty20',
    label: '停止 20%：免费台阶起点（+188%）',
    opts: { 'mason.behavior.stopDuty': '0.20', 'mason.behavior.crowdSlowdown': '0' }
  },
  {
    id: 'duty30',
    label: '停止 30%：台阶顶，同时停 6 人',
    opts: { 'mason.behavior.stopDuty': '0.30', 'mason.behavior.crowdSlowdown': '0' }
  },
  {
    id: 'duty40',
    label: '停止 40%：明显变贵（+333%）',
    opts: { 'mason.behavior.stopDuty': '0.40', 'mason.behavior.crowdSlowdown': '0' }
  },
  {
    id: 'crowd60',
    label: '拥挤减速 0.60（≈ 停止 5.4%）',
    opts: { 'mason.behavior.crowdSlowdown': '0.60', 'mason.behavior.stopDuty': '0' }
  },
  {
    id: 'hold820',
    label: '指令通道：占空比停 8/20 错峰',
    opts: { 'mason.behavior.stopDuty': '0', 'mason.behavior.crowdSlowdown': '0' },
    hold: { steps: 8, scope: 'all', period: 20, stagger: true }
  },
  {
    id: 'layersAll',
    label: '行为零件全开（从众 + 侧向避让 + 救援引导）',
    opts: { 'mason.behavior.layers': 'herding,lateral,rescue' }
  },
  {
    id: 'herd',
    label: '只留从众（关掉侧向避让 / 救援引导）',
    opts: { 'mason.behavior.layers': 'herding' }
  }
]

export const HD_SCOPES: { value: string; label: string; title: string }[] = [
  { value: 'all', label: '全员', title: '全员' },
  { value: 'odd', label: '奇数号', title: '奇数号' },
  { value: 'even', label: '偶数号', title: '偶数号' },
  { value: 'smoky', label: '烟区内', title: '烟区内' },
  { value: 'clean', label: '烟区外', title: '烟区外' },
  { value: 'queue', label: '排队中', title: '排队中' },
  { value: 'flow', label: '流动中', title: '流动中' }
]

export const iv = reactive({
  /** 协同模块读数（旧页 #moduleInfo.textContent） */
  moduleInfoText: '',
  /** 最近一次 /components.current.agents（预设下发必备） */
  curAgents: '',
  /** 指挥广播：出口下拉（exitId + 可读名） */
  exits: [] as { id: string; label: string }[],
  guidanceReady: false,
  exitLabels: {} as Record<string, string>,
  gdExitSel: '',
  guidanceText: '无指引',
  guidanceColor: '#9cf',
  /** 就地避险表单 */
  holdStatus: '未下发',
  holdStatusColor: '#9cf',
  hdSteps: '5',
  hdScope: 'all',
  hdPeriod: '0',
  hdStagger: false,
  /** 参数预设 */
  psSel: 'base',
  psStatusText: '未应用',
  psStatusColor: '#9cf'
})

export function gdName(id: string): string {
  return iv.exitLabels[id] || id
}

/** 停令与停×慢读数（/components 的 current.moduleInfo）：三个数对应三条通道，累计量只在有值时展示 */
export function holdReadings(info: ModuleInfo | null | undefined): string {
  if (!info) return ''
  const bits: string[] = []
  if (typeof info.holdSteps === 'number' && info.holdSteps > 0) bits.push('就地停 ' + info.holdSteps + ' 步')
  if (typeof info.stopDuty === 'number' && info.stopDuty > 0) {
    bits.push('参数停 ' + Math.round(info.stopDuty * 100) + '%')
  }
  if (typeof info.orderHoldPeriod === 'number' && info.orderHoldPeriod > 0) {
    bits.push('占空比 每 ' + info.orderHoldPeriod + ' 步' + (info.orderHoldStagger ? '（错峰）' : ''))
  }
  if (typeof info.orderHoldWaits === 'number') bits.push('指令停累计 ' + info.orderHoldWaits + ' 人·步')
  if (typeof info.holdWaits === 'number') bits.push('就地停累计 ' + info.holdWaits + ' 人·步')
  if (typeof info.stopDutyWaits === 'number') bits.push('参数停累计 ' + info.stopDutyWaits + ' 人·步')
  if (typeof info.crowdSteps === 'number' && info.crowdSteps > 0) bits.push('本步拥挤 ' + info.crowdSteps + ' 人')
  return bits.join(' · ')
}

/** 协同模块运行期信息：三个可调参数 + 知识传播实时统计（/components 的 current.moduleInfo） */
export async function refreshModuleInfo(): Promise<void> {
  try {
    const d = await getJson<{ current?: { agents?: string; moduleInfo?: ModuleInfo } }>('/components', 8000)
    const cur = (d && d.current) || {}
    if (cur.agents) iv.curAgents = cur.agents
    const info = cur.moduleInfo
    if (!info) {
      iv.moduleInfoText = ''
      return
    }
    const parts: string[] = []
    if (typeof info.known === 'number') parts.push(`已知出口 ${info.known} 人`)
    if (typeof info.avgLearnStep === 'number' && info.avgLearnStep >= 0) {
      parts.push(`平均习得步 ${info.avgLearnStep}`)
    }
    // 三个发现参数只有协同模块才上报（default 模块没有）→ 缺失时不拼，避免面板出现「发现≤undefined」
    if (typeof info.discoverCells === 'number') {
      parts.push(`发现≤${info.discoverCells} · 半径 ${info.shareRadius} · 阈值 ${info.trustMargin}`)
    }
    const hd = holdReadings(info)
    if (hd) parts.push(hd)
    iv.moduleInfoText = `协同模块（${cur.agents || ''}）：${parts.join(' ｜ ')}`
  } catch {
    /* 旧引擎/无 /components：静默（读数保持上次值） */
  }
}

/** 每次 /state 到达：首次拿到 st.exits 时重建出口下拉，并刷新广播状态回显（旧页 refreshGuidance） */
export function refreshGuidance(st: RawStateLike | null | undefined): void {
  if (st && !iv.guidanceReady && Array.isArray(st.exits)) {
    const ids: string[] = []
    const labels: Record<string, string> = {}
    st.exits.forEach((e) => {
      if (e && e.exitId && !ids.includes(e.exitId)) {
        ids.push(e.exitId)
        labels[e.exitId] = e.label || ''
      }
    })
    if (ids.length) {
      iv.exitLabels = labels
      iv.exits = ids.map((id) => ({ id, label: gdName(id) }))
      if (!ids.includes(iv.gdExitSel)) iv.gdExitSel = ids[0]
      iv.guidanceReady = true
    }
  }
  const g = (st && st.guidance) || null
  const k = (st && st.knowledge) || null
  const kl = k ? ` · 已知出口 ${k.knownActive}/${k.totalActive}，其中听指挥 ${k.guidedKnown}` : ''
  if (!g || !g.exitId) {
    iv.guidanceText = '无指引' + kl
    iv.guidanceColor = '#9cf'
  } else {
    iv.guidanceText =
      `指引：${gdName(g.exitId)}（第 ${g.step} 步）` + (g.consumedByModule ? '' : ' · 当前模块不消费') + kl
    iv.guidanceColor = g.consumedByModule ? '#8f8' : '#fa6'
  }
}

interface RawStateLike {
  exits?: ExitInfo[]
  guidance?: { exitId?: string; step?: number; consumedByModule?: boolean } | null
  knowledge?: { knownActive?: number; totalActive?: number; guidedKnown?: number } | null
  [k: string]: unknown
}

interface ActionResp {
  ok?: boolean
  error?: string
  exitId?: string
  consumedByModule?: boolean
  activeExits?: string[]
  orderHoldSteps?: number
  orderHoldScope?: string
  orderHoldPeriod?: number
  orderHoldStagger?: boolean
  applied?: string[]
  step?: number
  code?: string
}

/** 指挥广播：POST /guidance?exitId=<id|clear> */
export async function guidanceCommand(exitId: string): Promise<void> {
  try {
    const d = await postJson<ActionResp>('/guidance?exitId=' + encodeURIComponent(exitId || 'clear'))
    if (!d.ok) {
      addLog('指挥广播失败: ' + (d.error || ''), 'error')
      return
    }
    addLog(d.exitId ? `指挥广播：请前往 ${gdName(d.exitId)}` : '已撤销指挥广播', d.consumedByModule ? 'info' : 'warn')
    void pollStateOnce()
  } catch (e) {
    addLog('指挥广播请求失败: ' + e, 'error')
  }
}

/** 广播下拉当前选中的出口（未选时只告警，不发请求） */
export function guidanceSetSelected(): void {
  if (!iv.gdExitSel) {
    addLog('请先选择要引导的出口', 'warn')
    return
  }
  void guidanceCommand(iv.gdExitSel)
}

/** 封堵当前下拉选中的出口：POST /blockExit?exitId=<id>；出口集合变了，下次刷新重建下拉 */
export async function blockExit(): Promise<void> {
  if (!iv.gdExitSel) {
    addLog('请先选择要封堵的出口', 'warn')
    return
  }
  const id = iv.gdExitSel
  try {
    const d = await postJson<ActionResp>('/blockExit?exitId=' + encodeURIComponent(id))
    if (!d.ok) {
      addLog('封堵失败：' + (d.error || ''), 'error')
      return
    }
    const remain = (d.activeExits || []).map(gdName).join('/')
    addLog(`已封堵 ${gdName(id)}，剩余出口 ${remain}`, 'warn')
    iv.guidanceReady = false
    void pollStateOnce()
  } catch (e) {
    addLog('封堵请求失败: ' + e, 'error')
  }
}

/** 就地避险（停令）：POST /hold?steps&scope&period&stagger；clear=true 时 steps=0（解除） */
export async function holdCommand(clear: boolean): Promise<void> {
  const steps = clear ? 0 : parseInt(iv.hdSteps || '0', 10)
  if (!clear && (!isFinite(steps) || steps <= 0)) {
    addLog('停令步数必须大于 0（解除请点「解除停令」）', 'warn')
    return
  }
  const period = clear ? 0 : parseInt(iv.hdPeriod || '0', 10)
  if (!isFinite(period) || period < 0) {
    addLog('周期必须是非负整数', 'warn')
    return
  }
  if (period > 0 && steps > period) {
    addLog('停的步数不能大于周期（那样等于常停）', 'warn')
    return
  }
  const scope = iv.hdScope || 'all'
  let q = '/hold?steps=' + steps + '&scope=' + encodeURIComponent(scope)
  if (period > 0) {
    q += '&period=' + period
    if (iv.hdStagger) q += '&stagger=1'
  }
  try {
    const d = await postJson<ActionResp>(q)
    if (!d.ok) {
      addLog('停令失败：' + (d.error || ''), 'error')
      return
    }
    const on = (d.orderHoldSteps || 0) > 0
    const txt = on
      ? `停 ${d.orderHoldSteps} 步 · ${d.orderHoldScope}` +
        ((d.orderHoldPeriod || 0) > 0 ? ` · 每 ${d.orderHoldPeriod} 步` + (d.orderHoldStagger ? '（错峰）' : '') : '')
      : '未下发'
    addLog((on ? '已下发停令：' : '已解除停令：') + txt, 'warn')
    iv.holdStatus = txt
    void refreshModuleInfo()
    void pollStateOnce()
  } catch (e) {
    addLog('停令请求失败: ' + e, 'error')
  }
}

async function fetchCurAgents(): Promise<string> {
  try {
    const d = await getJson<{ current?: { agents?: string } }>('/components', 8000)
    return (d && d.current && d.current.agents) || ''
  } catch {
    return ''
  }
}

/** 参数预设：POST /reconfigure（hot）→ POST /hold → 剂量曲线打变更点 → 状态回显 */
export async function applyPreset(): Promise<void> {
  const p = DOSE_PRESETS.filter((x) => x.id === iv.psSel)[0]
  if (!p) return
  if (!iv.curAgents) {
    // 还没取过 /components（刚开页面就点预设）：先拿模块 id 再回来执行，避免"点了没反应"
    const agents = await fetchCurAgents()
    if (agents) {
      iv.curAgents = agents
      await applyPreset()
    } else {
      addLog('当前服务没报出智能体模块，预设不可用（老引擎请切到 SimEngine）', 'warn')
    }
    return
  }
  try {
    const d = await postJson<ActionResp>('/reconfigure', {
      agents: iv.curAgents,
      hot: true,
      opts: p.opts || {}
    })
    if (!d.ok) {
      addLog('预设应用失败：' + (d.error || ''), 'error')
      return
    }
    const h = p.hold || { steps: 0 }
    let q = '/hold?steps=' + h.steps + '&scope=' + encodeURIComponent(h.scope || 'all')
    if ((h.period || 0) > 0) {
      q += '&period=' + h.period
      if (h.stagger) q += '&stagger=1'
    }
    const hd = await postJson<ActionResp>(q)
    if (!hd.ok) {
      addLog('预设的参数已生效，但停令失败：' + (hd.error || ''), 'warn')
    }
    doseMarkFork(p.label)
    iv.psStatusText = '已应用：' + p.label + '（第 ' + getDoseLastStep() + ' 步）'
    iv.psStatusColor = '#8f8'
    addLog('参数预设：' + p.label + ' @第 ' + getDoseLastStep() + ' 步（曲线已打变更点）', 'warn')
    void refreshModuleInfo()
    void pollStateOnce()
  } catch (e) {
    addLog('预设请求失败: ' + e, 'error')
  }
}

/**
 * 深链复现：?preset=duty20&at=120 —— 打开链接自动拨到同一档；at=N 表示等到第 N 步再下手。
 * 复现条件全在 URL 里。返回停止函数（卸载时清理）。
 */
export function psDeepLink(): () => void {
  let id: string | null = null
  let at = 0
  try {
    const q = new URLSearchParams(location.search)
    id = q.get('preset')
    at = parseInt(q.get('at') || '0', 10) || 0
  } catch {
    return () => {}
  }
  if (!id) return () => {}
  let armed = true
  const tick = setInterval(() => {
    if (!armed) return
    const st = sim.step > 0 ? sim.step : 0
    if (at > 0 && st < at) return
    armed = false
    clearInterval(tick)
    iv.psSel = id as string
    addLog('深链预设：' + id + (at > 0 ? ' @第 ' + at + ' 步' : ''), 'info')
    void applyPreset()
  }, 300)
  return () => {
    armed = false
    clearInterval(tick)
  }
}