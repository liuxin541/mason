<script setup lang="ts">
/**
 * AI 分析页（#rpPageAi）：态势分析 + 在线指挥员 + 全楼同场诊断 + 仿真复盘报告 + 场景生成器五块。
 *
 * 渲染文案/样式/元素 id 与旧页 8.5~8.7 逐项对齐（e2e 依赖 llmBadge / llmHead / llmHint / llmAdvice /
 * llmSituation / llmRisks / llmSuggestions / cmdBadge / cmd-mode-btn / cmdHead / cmdHint / cmdStatus /
 * genBadge / genReq / genBtn / genStatus / genHint / genHistory / genList /
 * reviewBadge / reviewBtn / reviewStatus / reviewHint / reviewResult / reviewDigestBox / reviewDigestPre /
 * debriefBadge / debriefBtn / debriefStatus / debriefHint / debriefResult / debriefDigestBox / debriefDigestPre 等 DOM 契约）。
 * 旧页用 innerHTML 拼接的片段（风险列表、建议卡片、指挥状态、生成过程）这里同样用计算后的 HTML 渲染，保证输出一致。
 */
import { computed, ref } from 'vue'
import {
  llm,
  llmUnsupportedMessage,
  llmEsc,
  llmFormatParams,
  LLM_ACTION_LABEL,
  LLM_STATUS_TEXT,
  LLM_SEV_COLOR,
  CMD_MODE_TEXT,
  analyzeNow,
  applySuggestion,
  setCommanderMode,
  runGenerate,
  loadGeneratedScenario,
  runBuildingReview,
  runDebrief,
  debriefVerdictLabel,
  debriefVerdictColor
} from '@/stores/llm'

// ================================================================ 分析师
const aData = computed(() => llm.analyst.data)
const aStatus = computed(() => aData.value?.status || 'no_run')
const aEnabled = computed(() => !!aData.value?.enabled)
const aLegacy = computed(() => aData.value?.engine === 'legacy-mason')

const llmBadge = computed(() =>
  llm.unsupported ? '不支持' : LLM_STATUS_TEXT[aStatus.value] || aStatus.value
)
const llmBadgeColor = computed(() => {
  if (llm.unsupported) return '#9cf'
  if (aStatus.value === 'ok') return '#3cdc78'
  if (aStatus.value === 'error' || aStatus.value === 'budget_exhausted') return '#f66'
  return '#9cf'
})
const llmAnalyzeDisabled = computed(
  () => llm.unsupported || !aEnabled.value || aStatus.value === 'running'
)
const llmAnalyzeStyle = computed(() => ({
  fontSize: '12px',
  padding: '3px 10px',
  cursor: llmAnalyzeDisabled.value ? 'default' : 'pointer',
  opacity: llmAnalyzeDisabled.value ? 0.45 : 1
}))

const llmHead = computed(() => {
  if (llm.unsupported) return ''
  const d = aData.value
  if (!d) return '尚未获取'
  const bits: string[] = []
  if (d.step != null && d.step >= 0) bits.push('第 ' + d.step + ' 步')
  if ((d.latencyMs ?? 0) > 0) bits.push(((d.latencyMs as number) / 1000).toFixed(1) + 's')
  if ((d.callsUsed ?? 0) > 0) bits.push('已调用 ' + d.callsUsed + ' 次')
  if (d.model) bits.push(d.model)
  if ((d.updatedAtMs ?? 0) > 0) bits.push(new Date(d.updatedAtMs as number).toLocaleTimeString())
  return bits.join(' · ') || '尚未获取'
})

const llmHint = computed<{ text: string; color: string; display: string }>(() => {
  if (llm.unsupported) return { text: llmUnsupportedMessage(), color: '#fa6', display: '' }
  const d = aData.value
  if (!d) {
    return {
      text: '未配置 LLM：在项目根目录 config/llm.properties 写入 apiKey（或设置环境变量 MASON_LLM_API_KEY）后重启服务即可启用。',
      color: '#888',
      display: ''
    }
  }
  if (!aEnabled.value) {
    return {
      text:
        aStatus.value === 'no_run'
          ? '仿真尚未加载，加载场景后可用。'
          : '未配置 LLM：在项目根目录 config/llm.properties 写入 apiKey（或设置环境变量 MASON_LLM_API_KEY）后重启服务即可启用（当前不发起任何模型调用）。',
      color: '#888',
      display: ''
    }
  }
  if (d.error) {
    return {
      text: '上次分析失败：' + d.error + '（可点「立即分析」重试）',
      color: '#f88',
      display: ''
    }
  }
  if (aLegacy.value) {
    return {
      text:
        '当前引擎为老引擎 MASON：AI 仅提供只读态势分析（建议仅供参考，不支持采纳/在线指挥/场景生成）；' +
        '需要完整 AI 能力请点顶部「⚙️ 引擎」切到新引擎 SimEngine（8089）。',
      color: '#9cf',
      display: ''
    }
  }
  return { text: '', color: '#888', display: 'none' }
})

// 摘要卡：让用户看到「模型看到的事实」，便于判断建议是否离谱
const digestText = computed(() => {
  const g = aData.value?.digest
  if (!g) return ''
  const pop = g.population || {}
  const lines: string[] = []
  lines.push('步 ' + g.step + ' · 模块 ' + (g.module || '-') + ' · 终止=' + !!g.terminated)
  lines.push(
    '人口：总 ' + (pop.total || 0) + ' / 在场 ' + (pop.active || 0) + ' / 已撤离 ' + (pop.evacuated || 0) +
      ' / 失能 ' + (pop.incapacitated || 0) + ' / 停滞 ' + (pop.stuck || 0) + ' / 改道 ' + (pop.totalReroutes || 0)
  )
  if (g.smokeExposure) {
    lines.push(
      '烟气暴露：均值 ' + g.smokeExposure.mean + ' · P90 ' + g.smokeExposure.p90 + ' · 最大 ' + g.smokeExposure.max
    )
  }
  ;(g.exits || []).forEach((e) => {
    lines.push(
      '出口 ' + e.id + '：在场指派 ' + e.assignedActive + ' · 已撤 ' + e.evacuated +
        ' · 近窗流量 ' + e.recentFlowPerSec + '/s'
    )
  })
  if (g.congestion) {
    lines.push('拥堵：单格最大 ' + g.congestion.maxCellOccupancy + ' 人 · 拥挤格 ' + g.congestion.crowdedCells)
  }
  if (g.events && g.events.length) {
    lines.push('事件：' + g.events.map((ev) => ev.type + '(' + ev.detail + ')').join('，'))
  }
  return lines.join('\n') + '\n\n' + JSON.stringify(g, null, 1)
})

// 建议（仅当 enabled 且已有结果时展示）
const advice = computed(() => (llm.unsupported ? null : aData.value?.advice || null))
const showAdvice = computed(() => {
  if (llm.unsupported) return false
  if (!aEnabled.value) return false
  return !!advice.value || aStatus.value === 'ok'
})

const situationHtml = computed(() => {
  const a = advice.value
  if (!a) return aStatus.value === 'ok' ? '（模型未返回可解析的建议）' : ''
  const sev = a.severity || 'info'
  return (
    '<span style="color:' + (LLM_SEV_COLOR[sev] || '#9cf') + ';">[' + llmEsc(sev) + ']</span> ' +
    llmEsc(a.situation || '')
  )
})

const risksHtml = computed(() => {
  const a = advice.value
  const risks = (a && a.risks) || []
  if (!a || !risks.length) return ''
  return (
    '<div style="margin:3px 0; color:#fa6;">风险：</div><ul style="margin:0 0 4px 16px; padding:0;">' +
    risks.map((r) => '<li>' + llmEsc(r) + '</li>').join('') +
    '</ul>'
  )
})

const suggestionsHtml = computed(() => {
  const a = advice.value
  if (!a) return ''
  const list = a.suggestions || []
  if (!list.length) return '<div style="color:#8a8; margin:4px 0;">当前无需干预建议。</div>'
  return (
    '<div style="margin:3px 0; color:#9cf;">建议（' + list.length + ' 条 · 点「采纳」才会生效）：</div>' +
    list
      .map((s, i) => {
        const p = llmFormatParams(s.params)
        const conf = typeof s.confidence === 'number' ? Math.round(s.confidence * 100) + '%' : ''
        const applyBtn = aLegacy.value
          ? '<span title="当前引擎为老引擎 MASON：没有干预原语，不支持采纳；请切到新引擎 SimEngine（8089）" style="font-size:11px; padding:2px 6px; border:1px solid #4a5a6a; border-radius:4px; color:#89a; cursor:not-allowed;">仅参考</span>'
          : '<button class="llm-apply-btn" data-i="' + i + '" style="font-size:12px; padding:2px 8px; cursor:pointer;">采纳</button>'
        return (
          '<div style="border:1px solid #3a4a5a; border-radius:6px; padding:6px; margin:4px 0; background:rgba(30,45,60,0.6);">' +
          '<div style="display:flex; justify-content:space-between; gap:6px; align-items:center;">' +
          '<b style="color:#cfe;">' + llmEsc(LLM_ACTION_LABEL[s.action] || s.action) + '</b>' +
          '<span style="font-size:11px; color:#8ab; flex:1;">' + llmEsc(p) + (conf ? ' · 置信 ' + conf : '') + '</span>' +
          applyBtn +
          '</div>' +
          (s.why ? '<div style="color:#bcd; margin-top:3px;">' + llmEsc(s.why) + '</div>' : '') +
          (s.expectedEffect ? '<div style="color:#89a; margin-top:2px;">预期：' + llmEsc(s.expectedEffect) + '</div>' : '') +
          '</div>'
        )
      })
      .join('')
  )
})

function onSuggestionsClick(ev: MouseEvent): void {
  const target = ev.target as HTMLElement | null
  const el = target && target.closest ? (target.closest('.llm-apply-btn') as HTMLElement | null) : null
  if (!el) return
  const i = parseInt(el.getAttribute('data-i') || '', 10)
  if (!Number.isNaN(i)) void applySuggestion(i)
}

// ================================================================ 指挥员
const CMD_MODES = ['off', 'heuristic', 'llm']
const cData = computed(() => llm.cmd.data)
const cmdMode = computed(() => cData.value?.mode || 'off')

const cmdBadgeText = computed(() =>
  llm.unsupported ? '不支持' : cData.value ? CMD_MODE_TEXT[cmdMode.value] || cmdMode.value : '--'
)
const cmdBadgeColor = computed(() => {
  if (llm.unsupported) return '#9cf'
  if (cmdMode.value === 'llm') return '#3cdc78'
  if (cmdMode.value === 'heuristic') return '#fc6'
  return '#9cf'
})

const cmdHead = computed(() => {
  if (llm.unsupported) return ''
  const d = cData.value
  if (!d) return ''
  const bits: string[] = []
  if (typeof d.decisions === 'number') bits.push('决策 ' + d.decisions)
  if (typeof d.actionsApplied === 'number') bits.push('落地 ' + d.actionsApplied)
  if ((d.actionsFailed ?? 0) > 0) bits.push('失败 ' + d.actionsFailed)
  if (typeof d.callsUsed === 'number' && d.callsUsed > 0) bits.push('调用 ' + d.callsUsed + '/' + d.maxCalls)
  if (d.inFlight) bits.push('思考中…')
  return bits.join(' · ')
})

const cmdHint = computed<{ text: string; color: string }>(() => {
  if (llm.unsupported) return { text: llmUnsupportedMessage(), color: '#fa6' }
  const d = cData.value
  if (!d) return { text: '', color: '#888' }
  return {
    text:
      d.hint ||
      (cmdMode.value === 'off'
        ? '关闭：不做任何指挥（默认，不改变既有数值）。「规则基线」= 无模型的启发式规则；「LLM 指挥」需配置模型。'
        : ''),
    color: '#888'
  }
})

function cmdBtnDisabled(m: string): boolean {
  if (llm.unsupported) return true
  const d = cData.value
  if (!d) return false
  const modes = (d.modes || 'off|heuristic|llm').split('|')
  return modes.indexOf(m) < 0 || (m === 'llm' && !d.llmAvailable)
}

function cmdBtnStyle(m: string): Record<string, string | number> {
  const dis = cmdBtnDisabled(m)
  return {
    fontSize: '12px',
    padding: '3px 8px',
    cursor: dis ? 'default' : 'pointer',
    opacity: dis ? 0.4 : 1,
    fontWeight: m === cmdMode.value ? 'bold' : 'normal'
  }
}

const cmdStatusHtml = computed(() => {
  if (llm.unsupported) return ''
  const d = cData.value
  if (!d) return ''
  const lines: string[] = []
  if (d.lastError) lines.push('<div style="color:#f88;">上次错误：' + llmEsc(String(d.lastError)) + '</div>')
  const ld = d.lastDecision
  if (ld && ld.actions) {
    lines.push(
      '<div style="color:#9cf;">第 ' + llmEsc(String(ld.step)) + ' 步（' +
        llmEsc(ld.source === 'llm' ? 'LLM' : '规则') +
        (ld.ok ? '' : ' · 失败') +
        '）：</div>'
    )
    if (!ld.actions.length) {
      lines.push('<div style="color:#8a8;">未下发动作（保持现状）</div>')
    }
    ld.actions.forEach((a) => {
      lines.push(
        '<div style="border-left:2px solid #3a4a5a; padding-left:5px; margin:2px 0;">' +
          '<b style="color:#cfe;">' + llmEsc(LLM_ACTION_LABEL[a.action] || a.action) + '</b> ' +
          '<span style="font-size:11px; color:#8ab;">' + llmEsc(llmFormatParams(a.params)) + '</span> ' +
          (a.ok
            ? '<span style="color:#3cdc78;">✓</span>'
            : '<span style="color:#f66;">✗ ' + llmEsc(String(a.error || '')) + '</span>') +
          (a.why ? '<div style="font-size:11px; color:#bcd;">依据：' + llmEsc(String(a.why)) + '</div>' : '') +
          '</div>'
      )
    })
  }
  return lines.join('')
})

// ================================================================ 全楼同场 AI 诊断
const REVIEW_PRI_LABEL: Record<string, string> = { high: '高', medium: '中', low: '低' }
const reviewState = computed(() => llm.review.state)
const rData = computed(() => llm.review.data)
const reviewEnabled = computed(() => !!(reviewState.value && reviewState.value.enabled))

const reviewBadgeText = computed(() => {
  if (llm.unsupported) return '不支持'
  const st = reviewState.value
  if (!st) return '--'
  if (st.engineUnsupported) return '不支持'
  if (llm.review.busy) return '诊断中…'
  if (!reviewEnabled.value) return '未配置'
  return rData.value && rData.value.review ? '已完成' : '可用'
})

const reviewBadgeColor = computed(() => {
  if (llm.unsupported) return '#9cf'
  const st = reviewState.value
  if (st && st.engineUnsupported) return '#9cf'
  if (llm.review.busy) return '#9cf'
  if (rData.value && rData.value.review) return '#3cdc78'
  if (!reviewEnabled.value) return '#fa6'
  return '#9cf'
})

const reviewBtnDisabled = computed(() => llm.unsupported || llm.review.busy || !reviewEnabled.value)
const reviewBtnStyle = computed(() => ({
  fontSize: '12px',
  padding: '3px 10px',
  cursor: reviewBtnDisabled.value ? 'default' : 'pointer',
  opacity: reviewBtnDisabled.value ? 0.45 : 1
}))

const reviewStatus = computed<{ text: string; color: string }>(() => {
  if (llm.unsupported) return { text: '当前引擎不支持全楼诊断', color: '#fa6' }
  const st = reviewState.value
  if (st && st.engineUnsupported) return { text: '当前引擎不支持全楼诊断', color: '#fa6' }
  return { text: llm.review.statusText, color: llm.review.statusColor }
})

const reviewHint = computed<{ text: string; color: string }>(() => {
  if (llm.unsupported) return { text: llmUnsupportedMessage(), color: '#fa6' }
  const st = reviewState.value
  if (st && st.engineUnsupported) {
    return { text: st.hint || '当前引擎不支持全楼同场 AI 诊断：请切到新引擎 SimEngine（8089）。', color: '#fa6' }
  }
  if (st && !reviewEnabled.value) {
    return { text: st.hint || '未配置 LLM：请检查 config/llm.properties。', color: '#fa6' }
  }
  return { text: (st && st.hint) || '', color: '#888' }
})

const reviewHead = computed(() => {
  if (llm.unsupported) return ''
  const d = rData.value
  if (!d) return '尚未诊断'
  const bits: string[] = []
  if (d.base) bits.push('楼栋 ' + d.base)
  if ((d.latencyMs ?? 0) > 0) bits.push(((d.latencyMs as number) / 1000).toFixed(1) + 's')
  if (d.attempts) bits.push(d.attempts + ' 轮')
  if (d.model) bits.push(d.model)
  if (d.at) bits.push(new Date(d.at as number).toLocaleTimeString())
  return bits.join(' · ') || '尚未诊断'
})

const reviewResultHtml = computed(() => {
  if (llm.unsupported) {
    return '<span style="color:#fa6;">当前引擎不支持全楼同场诊断：请切到新引擎 SimEngine（8089）。</span>'
  }
  const st = reviewState.value
  if (st && st.engineUnsupported) {
    return '<span style="color:#fa6;">当前引擎不支持全楼同场诊断：请切到新引擎 SimEngine（8089）。</span>'
  }
  const d = rData.value
  if (!d || !d.ok || !d.review) {
    return '<span style="color:#8ab;">尚未诊断：点击「开始整楼诊断」。</span>'
  }
  const rv = d.review
  const sev = rv.severity || 'info'
  const sevColor = LLM_SEV_COLOR[sev] || '#9cf'
  const html: string[] = []
  html.push(
    '<div style="margin:2px 0;"><span style="color:' + sevColor + ';">[' + llmEsc(sev) + ']</span> ' +
      '<span style="color:#dde;">' + llmEsc(rv.summary || '') + '</span></div>'
  )
  const bs = rv.bottlenecks || []
  if (bs.length) {
    html.push('<div style="color:#fa6; margin:4px 0 2px;">瓶颈（' + bs.length + '）：</div>')
    html.push('<ul style="margin:0 0 4px 16px; padding:0;">')
    bs.forEach((b) => {
      html.push(
        '<li style="margin:2px 0;"><b style="color:#cfe;">' + llmEsc(b.area || '') + '</b>' +
          (b.evidence ? ' — ' + llmEsc(b.evidence) : '') +
          (b.impact ? '<div style="font-size:11px; color:#8ab;">影响：' + llmEsc(b.impact) + '</div>' : '') +
          '</li>'
      )
    })
    html.push('</ul>')
  }
  const rs = rv.recommendations || []
  if (rs.length) {
    html.push('<div style="color:#9cf; margin:4px 0 2px;">建议（只读参考，' + rs.length + ' 条）：</div>')
    rs.forEach((r) => {
      const pc = r.priority === 'high' ? '#f66' : r.priority === 'medium' ? '#fa6' : '#9cf'
      const pct = typeof r.confidence === 'number' ? Math.round(r.confidence * 100) + '%' : ''
      html.push(
        '<div style="border:1px solid #3a4a5a; border-radius:6px; padding:6px; margin:4px 0; background:rgba(30,45,60,0.6);">' +
          '<div style="display:flex; gap:6px; align-items:center;">' +
          '<span style="font-size:11px; color:' + pc + '; border:1px solid ' + pc + '; border-radius:3px; padding:0 4px;">' +
          (REVIEW_PRI_LABEL[r.priority || 'medium'] || '中') + '</span>' +
          '<b style="color:#cfe;">' + llmEsc(r.target || '全楼') + '</b>' +
          '<span style="flex:1;"></span>' +
          (pct ? '<span style="font-size:11px; color:#8ab;">置信 ' + pct + '</span>' : '') +
          '</div>' +
          '<div style="color:#dde; margin-top:3px;">' + llmEsc(r.action || '') + '</div>' +
          (r.reason ? '<div style="color:#bcd; margin-top:2px; font-size:11px;">依据：' + llmEsc(r.reason) + '</div>' : '') +
          (r.expectedEffect
            ? '<div style="color:#89a; margin-top:2px; font-size:11px;">预期：' + llmEsc(r.expectedEffect) + '</div>'
            : '') +
          '</div>'
      )
    })
  }
  const fs = rv.floorNotes || []
  if (fs.length) {
    html.push('<div style="color:#9cf; margin:4px 0 2px;">楼层提示：</div>')
    fs.forEach((f) => {
      html.push(
        '<div style="margin:1px 0;"><b style="color:#cfe;">' + llmEsc(f.floor || '全楼') + '</b>：' +
          llmEsc(f.note || '') + '</div>'
      )
    })
  }
  return html.join('')
})

const reviewDigestText = computed(() => {
  const g = rData.value && rData.value.digest
  return g ? JSON.stringify(g, null, 1) : ''
})

function onReviewClick(): void {
  void runBuildingReview()
}

// ================================================================ 仿真复盘报告（V3-15）
const debriefState = computed(() => llm.debrief.state)
const dData = computed(() => llm.debrief.data)
const debriefEnabled = computed(() => !!(debriefState.value && debriefState.value.enabled))

const debriefBadgeText = computed(() => {
  if (llm.unsupported) return '不支持'
  const st = debriefState.value
  if (!st) return '--'
  if (st.engineUnsupported) return '不支持'
  if (llm.debrief.busy) return '复盘中…'
  if (!debriefEnabled.value) return '未配置'
  return dData.value && dData.value.review ? '已完成' : '可用'
})

const debriefBadgeColor = computed(() => {
  if (llm.unsupported) return '#9cf'
  const st = debriefState.value
  if (st && st.engineUnsupported) return '#9cf'
  if (llm.debrief.busy) return '#9cf'
  if (dData.value && dData.value.review) {
    return debriefVerdictColor(dData.value.review.verdict)
  }
  if (!debriefEnabled.value) return '#fa6'
  return '#9cf'
})

const debriefBtnDisabled = computed(() => llm.unsupported || llm.debrief.busy || !debriefEnabled.value)
const debriefBtnStyle = computed(() => ({
  fontSize: '12px',
  padding: '3px 10px',
  cursor: debriefBtnDisabled.value ? 'default' : 'pointer',
  opacity: debriefBtnDisabled.value ? 0.45 : 1
}))

const debriefStatus = computed<{ text: string; color: string }>(() => {
  if (llm.unsupported) return { text: '当前引擎不支持复盘报告', color: '#fa6' }
  const st = debriefState.value
  if (st && st.engineUnsupported) return { text: '当前引擎不支持复盘报告', color: '#fa6' }
  return { text: llm.debrief.statusText, color: llm.debrief.statusColor }
})

const debriefHint = computed<{ text: string; color: string }>(() => {
  if (llm.unsupported) return { text: llmUnsupportedMessage(), color: '#fa6' }
  const st = debriefState.value
  if (st && st.engineUnsupported) {
    return { text: st.hint || '当前引擎不支持仿真复盘报告：请切到新引擎 SimEngine（8089）。', color: '#fa6' }
  }
  if (st && !debriefEnabled.value) {
    return { text: st.hint || '未配置 LLM：请检查 config/llm.properties。', color: '#fa6' }
  }
  return { text: (st && st.hint) || '', color: '#888' }
})

const debriefHead = computed(() => {
  if (llm.unsupported) return ''
  const d = dData.value
  const bits: string[] = []
  if (d) {
    if (d.scenarioId) bits.push('场景 ' + d.scenarioId)
    if ((d.latencyMs ?? 0) > 0) bits.push(((d.latencyMs as number) / 1000).toFixed(1) + 's')
    if (d.attempts) bits.push(d.attempts + ' 轮')
    if (d.model) bits.push(d.model)
    if (d.at) bits.push(new Date(d.at as number).toLocaleTimeString())
  }
  const rs = debriefState.value && debriefState.value.runStatus
  if (rs && rs.loaded) {
    bits.push(rs.finalized ? '已收尾' : (rs.terminated ? '已终止未保存' : '进行中/未收尾'))
  }
  return bits.join(' · ') || '尚未复盘'
})

const debriefResultHtml = computed(() => {
  if (llm.unsupported) {
    return '<span style="color:#fa6;">当前引擎不支持仿真复盘报告：请切到新引擎 SimEngine（8089）。</span>'
  }
  const st = debriefState.value
  if (st && st.engineUnsupported) {
    return '<span style="color:#fa6;">当前引擎不支持仿真复盘报告：请切到新引擎 SimEngine（8089）。</span>'
  }
  const d = dData.value
  if (!d || !d.ok || !d.review) {
    return '<span style="color:#8ab;">尚未复盘：点击「生成复盘报告」（未收尾时生成阶段性复盘；收尾并保存后含 output.json 指标）。</span>'
  }
  const rv = d.review
  const rvColor = debriefVerdictColor(rv.verdict)
  const html: string[] = []
  const dg = (d.digest || {}) as { run?: { finalized?: boolean } }
  if (dg.run && dg.run.finalized === false) {
    html.push('<div style="color:#fa6; font-size:11px; margin:2px 0;">⚠ 本次运行尚未收尾/保存：这是阶段性复盘，未包含 output.json 最终指标。</div>')
  }
  html.push(
    '<div style="margin:2px 0;"><span style="color:' + rvColor + '; border:1px solid ' + rvColor +
      '; border-radius:3px; padding:0 4px; font-size:11px;">' +
      llmEsc(debriefVerdictLabel(rv.verdict)) + '</span> ' +
      '<span style="color:#dde;">' + llmEsc(rv.summary || '') + '</span></div>'
  )
  const strengths = rv.strengths || []
  if (strengths.length) {
    html.push('<div style="color:#3cdc78; margin:4px 0 2px;">有效环节（' + strengths.length + '）：</div>')
    html.push('<ul style="margin:0 0 4px 16px; padding:0;">')
    strengths.forEach((s) => html.push('<li style="margin:1px 0; color:#cfe;">' + llmEsc(s) + '</li>'))
    html.push('</ul>')
  }
  const problems = rv.problems || []
  if (problems.length) {
    html.push('<div style="color:#fa6; margin:4px 0 2px;">问题（' + problems.length + '）：</div>')
    problems.forEach((p) => {
      html.push(
        '<div style="border:1px solid #3a4a5a; border-radius:6px; padding:5px 6px; margin:3px 0; background:rgba(45,35,30,0.45);">' +
          '<b style="color:#fcc;">' + llmEsc(p.issue || '') + '</b>' +
          (p.evidence ? '<div style="font-size:11px; color:#bcd; margin-top:2px;">依据：' + llmEsc(p.evidence) + '</div>' : '') +
          (p.impact ? '<div style="font-size:11px; color:#8ab; margin-top:2px;">影响：' + llmEsc(p.impact) + '</div>' : '') +
          '</div>'
      )
    })
  }
  const rs = rv.recommendations || []
  if (rs.length) {
    html.push('<div style="color:#9cf; margin:4px 0 2px;">改进建议（只读参考，' + rs.length + ' 条）：</div>')
    rs.forEach((r) => {
      const pc = r.priority === 'high' ? '#f66' : r.priority === 'medium' ? '#fa6' : '#9cf'
      const pct = typeof r.confidence === 'number' ? Math.round(r.confidence * 100) + '%' : ''
      html.push(
        '<div style="border:1px solid #3a4a5a; border-radius:6px; padding:6px; margin:4px 0; background:rgba(30,45,60,0.6);">' +
          '<div style="display:flex; gap:6px; align-items:center;">' +
          '<span style="font-size:11px; color:' + pc + '; border:1px solid ' + pc + '; border-radius:3px; padding:0 4px;">' +
          (REVIEW_PRI_LABEL[r.priority || 'medium'] || '中') + '</span>' +
          '<b style="color:#cfe;">' + llmEsc(r.target || '本次运行') + '</b>' +
          '<span style="flex:1;"></span>' +
          (pct ? '<span style="font-size:11px; color:#8ab;">置信 ' + pct + '</span>' : '') +
          '</div>' +
          '<div style="color:#dde; margin-top:3px;">' + llmEsc(r.action || '') + '</div>' +
          (r.reason ? '<div style="color:#bcd; margin-top:2px; font-size:11px;">依据：' + llmEsc(r.reason) + '</div>' : '') +
          (r.expectedEffect
            ? '<div style="color:#89a; margin-top:2px; font-size:11px;">预期：' + llmEsc(r.expectedEffect) + '</div>'
            : '') +
          '</div>'
      )
    })
  }
  const exps = rv.nextExperiments || []
  if (exps.length) {
    html.push('<div style="color:#9cf; margin:4px 0 2px;">下一轮对照实验（参数化设想，未执行）：</div>')
    html.push('<ul style="margin:0 0 4px 16px; padding:0;">')
    exps.forEach((s) => html.push('<li style="margin:1px 0; color:#cfe;">' + llmEsc(s) + '</li>'))
    html.push('</ul>')
  }
  return html.join('')
})

const debriefDigestText = computed(() => {
  const g = dData.value && dData.value.digest
  return g ? JSON.stringify(g, null, 1) : ''
})

function onDebriefClick(): void {
  void runDebrief()
}

// ================================================================ 场景生成器
const genReq = ref('')
const gState = computed(() => llm.gen.state)

const genBadgeText = computed(() =>
  llm.unsupported ? '不支持' : gState.value ? (gState.value.enabled ? '可用' : '未配置') : '--'
)
const genBadgeColor = computed(() => (gState.value && gState.value.enabled ? '#3cdc78' : '#9cf'))

const genBtnDisabled = computed(
  () => llm.unsupported || llm.gen.busy || !(gState.value && gState.value.enabled)
)
const genBtnStyle = computed(() => ({
  fontSize: '12px',
  padding: '3px 10px',
  cursor: genBtnDisabled.value ? 'default' : 'pointer',
  opacity: genBtnDisabled.value ? 0.45 : 1
}))

const genStatus = computed<{ text: string; color: string }>(() => {
  if (llm.unsupported) return { text: '当前引擎不支持场景生成', color: '#fa6' }
  return { text: llm.gen.statusText, color: llm.gen.statusColor }
})

const genHint = computed<{ text: string; color: string }>(() => {
  if (llm.unsupported) return { text: llmUnsupportedMessage(), color: '#fa6' }
  return { text: gState.value?.hint || '', color: '#888' }
})

const genHistoryHtml = computed(() => {
  const h = llm.gen.history
  if (!h || !h.length) return ''
  return (
    '<div style="color:#9cf; margin:2px 0;">生成过程（' + h.length + ' 轮）：</div>' +
    h
      .map((item) => {
        const ok = !!item.ok
        const lat = (item.latencyMs ?? 0) > 0 ? '（' + ((item.latencyMs as number) / 1000).toFixed(1) + 's）' : ''
        return (
          '<div style="display:flex; gap:4px; align-items:flex-start; margin:1px 0;">' +
          '<span style="color:' + (ok ? '#3cdc78' : '#f66') + '; flex:none;">第 ' +
          llmEsc(String(item.round)) + ' 轮 ' + (ok ? '✓' : '✗') + '</span>' +
          '<span style="flex:1; word-break:break-all; color:' + (ok ? '#8a8' : '#f8a') + ';">' +
          llmEsc(ok ? '通过校验' + lat : String(item.error || '未通过')) +
          '</span></div>'
        )
      })
      .join('')
  )
})

function genItemName(g: { name?: string; file?: string }): string {
  return g.name || 'generated/' + g.file
}

function onGenClick(): void {
  void runGenerate(genReq.value)
}

function onGenLoad(name: string): void {
  void loadGeneratedScenario(name)
}

// 供模板判断/调用
void CMD_MODES
</script>

<template>
  <div class="info-box" style="flex: 1 1 auto; min-height: 0; overflow-y: auto;">
      <h3>
        🤖 AI 态势分析
        <span
          id="llmBadge"
          style="margin-left: 6px; font-size: 11px; font-weight: normal;"
          :style="{ color: llmBadgeColor }"
        >{{ llmBadge }}</span>
      </h3>
      <div style="display: flex; gap: 6px; align-items: center; margin-bottom: 4px;">
        <button
          id="llmAnalyzeBtn"
          :disabled="llmAnalyzeDisabled"
          :style="llmAnalyzeStyle"
          @click="analyzeNow"
        >
          🔍 立即分析
        </button>
        <span id="llmHead" style="font-size: 11px; color: #9cf;">{{ llmHead }}</span>
      </div>
      <div
        id="llmHint"
        style="font-size: 12px; line-height: 1.5;"
        :style="{ display: llmHint.display, color: llmHint.color }"
      >{{ llmHint.text }}</div>
      <div id="llmAdvice" :style="{ display: showAdvice ? '' : 'none', fontSize: '12px', lineHeight: 1.5 }">
        <div id="llmSituation" style="color: #ddd; margin: 4px 0;" v-html="situationHtml"></div>
        <div id="llmRisks" style="color: #fa6;" v-html="risksHtml"></div>
        <div id="llmSuggestions" v-html="suggestionsHtml" @click="onSuggestionsClick"></div>
      </div>
      <details id="llmDigestBox" style="margin-top: 6px; font-size: 12px; color: #8ab;">
        <summary style="cursor: pointer;">📄 模型看到的局面摘要</summary>
        <pre
          id="llmDigestPre"
          style="white-space: pre-wrap; word-break: break-all; font-size: 11px; color: #8ab; max-height: 180px; overflow: auto; margin: 4px 0 0 0;"
        >{{ digestText }}</pre>
      </details>

      <!-- ★ V1.3 M4 在线指挥员（off / heuristic 规则基线 / llm）：默认 off -->
      <hr style="border: none; border-top: 1px solid #2e3f50; margin: 8px 0;" />
      <h3>
        🎖️ AI 指挥员
        <span
          id="cmdBadge"
          style="margin-left: 6px; font-size: 11px; font-weight: normal;"
          :style="{ color: cmdBadgeColor }"
        >{{ cmdBadgeText }}</span>
      </h3>
      <div style="display: flex; gap: 4px; align-items: center; margin-bottom: 4px; flex-wrap: wrap;">
        <button
          v-for="m in CMD_MODES"
          :key="m"
          class="cmd-mode-btn"
          :data-mode="m"
          :disabled="cmdBtnDisabled(m)"
          :style="cmdBtnStyle(m)"
          @click="setCommanderMode(m)"
        >
          {{ m === 'off' ? '关闭' : m === 'heuristic' ? '规则基线' : 'LLM 指挥' }}
        </button>
        <span id="cmdHead" style="font-size: 11px; color: #9cf;">{{ cmdHead }}</span>
      </div>
      <div id="cmdHint" style="font-size: 11px; line-height: 1.5;" :style="{ color: cmdHint.color }">{{ cmdHint.text }}</div>
      <div id="cmdStatus" style="font-size: 12px; color: #bcd; line-height: 1.5; margin-top: 2px;" v-html="cmdStatusHtml"></div>

      <!-- ★ V3-14 全楼同场 AI 诊断（只读建议；复用 /buildingSummary 四层+折展同场事实） -->
      <hr style="border: none; border-top: 1px solid #2e3f50; margin: 8px 0;" />
      <h3>
        🏢 全楼同场 AI 诊断
        <span
          id="reviewBadge"
          style="margin-left: 6px; font-size: 11px; font-weight: normal;"
          :style="{ color: reviewBadgeColor }"
        >{{ reviewBadgeText }}</span>
      </h3>
      <div style="display: flex; gap: 6px; align-items: center; margin-bottom: 4px; flex-wrap: wrap;">
        <button id="reviewBtn" :disabled="reviewBtnDisabled" :style="reviewBtnStyle" @click="onReviewClick">
          🧠 开始整楼诊断
        </button>
        <span id="reviewHead" style="font-size: 11px; color: #9cf;">{{ reviewHead }}</span>
      </div>
      <div id="reviewStatus" style="font-size: 11px;" :style="{ color: reviewStatus.color }">{{ reviewStatus.text }}</div>
      <div id="reviewHint" style="font-size: 11px; line-height: 1.5;" :style="{ color: reviewHint.color }">{{ reviewHint.text }}</div>
      <div id="reviewResult" style="font-size: 12px; line-height: 1.5; margin-top: 4px;" v-html="reviewResultHtml"></div>
      <details id="reviewDigestBox" style="margin-top: 6px; font-size: 12px; color: #8ab;">
        <summary style="cursor: pointer;">📄 模型看到的整楼摘要</summary>
        <pre
          id="reviewDigestPre"
          style="white-space: pre-wrap; word-break: break-all; font-size: 11px; color: #8ab; max-height: 200px; overflow: auto; margin: 4px 0 0 0;"
        >{{ reviewDigestText }}</pre>
      </details>

      <!-- ★ V3-15 仿真复盘报告（只读；最新局面 + output.json 指标 + 干预记录 + 指挥状态） -->
      <hr style="border: none; border-top: 1px solid #2e3f50; margin: 8px 0;" />
      <h3>
        🧾 仿真复盘报告
        <span
          id="debriefBadge"
          style="margin-left: 6px; font-size: 11px; font-weight: normal;"
          :style="{ color: debriefBadgeColor }"
        >{{ debriefBadgeText }}</span>
      </h3>
      <div style="display: flex; gap: 6px; align-items: center; margin-bottom: 4px; flex-wrap: wrap;">
        <button id="debriefBtn" :disabled="debriefBtnDisabled" :style="debriefBtnStyle" @click="onDebriefClick">
          📝 生成复盘报告
        </button>
        <span id="debriefHead" style="font-size: 11px; color: #9cf;">{{ debriefHead }}</span>
      </div>
      <div id="debriefStatus" style="font-size: 11px;" :style="{ color: debriefStatus.color }">{{ debriefStatus.text }}</div>
      <div id="debriefHint" style="font-size: 11px; line-height: 1.5;" :style="{ color: debriefHint.color }">{{ debriefHint.text }}</div>
      <div id="debriefResult" style="font-size: 12px; line-height: 1.5; margin-top: 4px;" v-html="debriefResultHtml"></div>
      <details id="debriefDigestBox" style="margin-top: 6px; font-size: 12px; color: #8ab;">
        <summary style="cursor: pointer;">📄 模型看到的复盘摘要</summary>
        <pre
          id="debriefDigestPre"
          style="white-space: pre-wrap; word-break: break-all; font-size: 11px; color: #8ab; max-height: 200px; overflow: auto; margin: 4px 0 0 0;"
        >{{ debriefDigestText }}</pre>
      </details>

      <!-- ★ V1.3 M6 AI 场景生成器 -->
      <hr style="border: none; border-top: 1px solid #2e3f50; margin: 8px 0;" />
      <h3>
        🧪 AI 场景生成
        <span
          id="genBadge"
          style="margin-left: 6px; font-size: 11px; font-weight: normal;"
          :style="{ color: genBadgeColor }"
        >{{ genBadgeText }}</span>
      </h3>
      <textarea
        id="genReq"
        v-model="genReq"
        rows="3"
        placeholder="用中文描述场景，例如：20m×15m 的开放办公室，40 人，北侧和南侧各一个 1.5m 出口，西北角起火 1500kW，用协同模块，最大步数 600"
        style="width: 100%; box-sizing: border-box; background: #121a22; color: #eee; border: 1px solid #3a4a5a; border-radius: 4px; padding: 4px; font-size: 12px; resize: vertical;"
      ></textarea>
      <div style="display: flex; gap: 6px; align-items: center; margin-top: 4px;">
        <button id="genBtn" :disabled="genBtnDisabled" :style="genBtnStyle" @click="onGenClick">✨ 生成场景</button>
        <span id="genStatus" style="font-size: 11px;" :style="{ color: genStatus.color }">{{ genStatus.text }}</span>
      </div>
      <div id="genHint" style="font-size: 11px; line-height: 1.5;" :style="{ color: genHint.color }">{{ genHint.text }}</div>
      <div id="genHistory" style="font-size: 11px; color: #bcd; line-height: 1.5; margin-top: 3px;" v-html="genHistoryHtml"></div>
      <div style="margin-top: 6px;">
        <div style="font-size: 12px; color: #9cf; margin-bottom: 2px;">已生成场景（点「加载」切换仿真）</div>
        <div id="genList" style="font-size: 12px; color: #bcd;">
          <template v-if="llm.gen.generated === null">—</template>
          <template v-else-if="gState && gState.engineUnsupported">（当前引擎不支持场景生成；切到新引擎 SimEngine 后可查看/加载已生成场景）</template>
          <template v-else-if="!llm.gen.generated.length">（还没有生成过的场景）</template>
          <template v-else>
            <div
              v-for="(g, i) in llm.gen.generated"
              :key="i"
              style="display: flex; gap: 6px; align-items: center; margin: 2px 0;"
            >
              <span style="flex: 1; word-break: break-all;">{{ g.scenarioId || g.file || '' }}</span>
              <button
                class="gen-load-btn"
                :data-name="genItemName(g)"
                style="font-size: 11px; padding: 1px 8px; cursor: pointer;"
                @click="onGenLoad(genItemName(g))"
              >
                加载
              </button>
            </div>
          </template>
        </div>
      </div>
  </div>
</template>