<script setup lang="ts">
/**
 * 右侧栏：页签容器（干预台 / 统计 / 平面图 / AI 分析）+ 各页容器。
 *
 * V3-1 迁入：页签切换（含 localStorage 记忆 mason.rightpane.v1）、统计页实时网格（同旧页 updateStats）、
 * AI 分析页（AiPanel）；干预台 / 平面图两页 V3-3 迁移，此处保留容器与占位说明。
 */
import { computed, nextTick } from 'vue'
import { sim } from '@/stores/sim'
import { ui, setRpTab, type RpTab } from '@/stores/ui'
import { kickTask } from '@/stores/scheduler'
import { iv } from '@/stores/intervention'
import { redrawDoseChart } from '@/stores/dose'
import AiPanel from '@/components/AiPanel.vue'
import InterventionDock from '@/components/InterventionDock.vue'
import PlanPanel from '@/components/PlanPanel.vue'
import { planOnShow } from '@/stores/plan'

const TABS: { id: RpTab; label: string }[] = [
  { id: 'dock', label: '🎯 干预台' },
  { id: 'info', label: '📊 统计' },
  { id: 'plan', label: '🗺️ 平面图' },
  { id: 'ai', label: '🤖 AI 分析' }
]

function onTab(tab: RpTab): void {
  setRpTab(tab)
  // V3-4：任务带页签门控（隐藏页不轮询）；切到对应页签时立刻补跑一轮，不必等下一个节拍
  if (tab === 'ai') {
    kickTask('analyst')
    kickTask('commander')
    kickTask('generator')
  }
  if (tab === 'dock' || tab === 'info') kickTask('moduleInfo')
  // 隐藏时画布 clientWidth=0，切回干预台必须按新宽度重画一次（旧页 rpShow('dock') → drawDoseChart）
  if (tab === 'dock') void nextTick(() => redrawDoseChart())
  // 切到平面图页时画布才拿到真实尺寸：重设 canvas 物理像素并重绘（旧页 rpShow('plan') → ensurePlanViewReady + drawMinimap）
  if (tab === 'plan') void nextTick(() => planOnShow())
}

const infoHtml = computed(() => {
  const s = sim
  const timeStr = s.time ? s.time.toFixed(1) : '0.0'
  const bud = s.budget || null
  const stepTxt = bud ? `${s.step} / ${bud.maxSteps}` : `${s.step}`
  const budgetWarn =
    bud && bud.exhausted
      ? '<div class="stat-item danger"><span class="stat-label">⚠️ 预算</span><span class="stat-value">耗尽</span></div>'
      : bud && !bud.sufficient
        ? `<div class="stat-item warn"><span class="stat-label">⚠️ 预算</span><span class="stat-value">参考需 ${bud.estimatedNeed}</span></div>`
        : ''
  return `<div class="stat-grid">
    <div class="stat-item"><span class="stat-label">⏱ 时间</span><span class="stat-value">${timeStr}s</span></div>
    <div class="stat-item"><span class="stat-label">👣 步数</span><span class="stat-value">${stepTxt}</span></div>
    <div class="stat-item"><span class="stat-label">👥 存活</span><span class="stat-value">${s.active}</span></div>
    <div class="stat-item danger"><span class="stat-label">🔥 火烧死</span><span class="stat-value">${s.deadFire}</span></div>
    <div class="stat-item warn"><span class="stat-label">💨 烟熏死</span><span class="stat-value">${s.deadSmoke}</span></div>
    <div class="stat-item success"><span class="stat-label">🚪 逃出</span><span class="stat-value">${s.escaped}</span></div>
    <div class="stat-item"><span class="stat-label">👤 总人数</span><span class="stat-value">${s.total}</span></div>
    ${budgetWarn}
  </div>`
})
</script>

<template>
  <div class="right-panel">
    <!-- 右栏各块内容各自独立成"页"，用顶部切换条一次只显示一个，避免挤在一列里互相压扁 -->
    <div class="rp-tabs" id="rpTabs">
      <button
        v-for="t in TABS"
        :key="t.id"
        class="rp-tab"
        :class="{ on: ui.rpTab === t.id }"
        :data-rp="t.id"
        @click="onTab(t.id)"
      >
        {{ t.label }}
      </button>
    </div>

    <div class="rp-page" id="rpPageInfo" :style="{ display: ui.rpTab === 'info' ? 'flex' : 'none' }">
      <!-- ★ 实时统计（紧凑版） -->
      <div class="info-box">
        <h3>📊 实时统计</h3>
        <div class="info-content" id="infoContent" v-html="sim.hasState ? infoHtml : '加载中...'"></div>
        <!-- 旧页 mountInterventionDock 把 #moduleInfo 从地图弹窗搬进统计框：协同模块运行期读数 -->
        <div id="moduleInfo" style="margin-top: 6px; font-size: 12px; color: #9cf;">{{ iv.moduleInfoText }}</div>
      </div>
    </div>

    <div class="rp-page" id="rpPageDock" :style="{ display: ui.rpTab === 'dock' ? 'flex' : 'none' }">
      <div class="info-box" id="interventionDock" style="flex: 1 1 auto; min-height: 0; overflow-y: auto;">
        <h3>🎯 干预台（实时）</h3>
        <InterventionDock />
      </div>
    </div>

    <div class="rp-page" id="rpPageAi" :style="{ display: ui.rpTab === 'ai' ? 'flex' : 'none', gap: 0 }">
      <AiPanel />
    </div>

    <div class="rp-page" id="rpPagePlan" :style="{ display: ui.rpTab === 'plan' ? 'flex' : 'none', gap: 0 }">
      <PlanPanel />
    </div>
  </div>
</template>