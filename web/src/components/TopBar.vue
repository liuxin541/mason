<script setup lang="ts">
import { computed, ref } from 'vue'
import { getJson } from '@/api/http'
import { activeEngine, engAbsBase, openEngineModal } from '@/stores/engine'
import { addLog } from '@/stores/ui'
import { modelFloor, modelLabel, modelPick, switchModelPick, switchTeachingFloor, type ModelPick } from '@/stores/model'

interface SummaryFloor {
  scenarioId: string
  storey: string
  agents: number
  evacuated: number
  incapacitated: number
  evacCompletionTime: number
  finalTime?: number
  obstacles: number
  exits: number
}

interface CoupledEstimate {
  model: string
  evacueesConsidered: number
  stairMaxWaitSeconds: number
  groundExitMaxWaitSeconds: number
  estimatedBuildingEvacTime: number
  independentMaxFinalTime: number
  addedSeconds: number
  stairDelaySeconds: number
  stairCapacityPerSec: number
  groundWalkSeconds: number
  stairALastArrivalF1: number
  stairBLastArrivalF1: number
}

interface LinkedFloor {
  floor: number
  agents: number
  evacuated: number
  firstEvacTime: number
  lastEvacTime: number
}

interface LinkedSim {
  available?: boolean
  error?: string
  model?: string
  scenarioId?: string
  grid?: string
  agents?: number
  exits?: number
  description?: string
  boundaries?: string
  status?: string
  terminationReason?: string
  finalStep?: number
  finalTime?: number
  evacuated?: number
  incapacitated?: number
  evacCompletionTime?: number
  bySourceFloor?: LinkedFloor[]
  exitCounts?: Record<string, number>
}

interface SummaryResp {
  ok?: boolean
  error?: string
  building?: string
  floors?: SummaryFloor[]
  coupled?: CoupledEstimate
  linked?: LinkedSim
  totals?: {
    floors: number
    agents: number
    evacuated: number
    incapacitated: number
    maxEvacCompletionTime: number
    maxFinalTime?: number
  }
}

const summaryOpen = ref(false)
const summaryLoading = ref(false)
const summaryError = ref('')
const summaryData = ref<SummaryResp | null>(null)

async function runBuildingSummary(): Promise<void> {
  summaryOpen.value = true
  summaryLoading.value = true
  summaryError.value = ''
  summaryData.value = null
  try {
    const d = await getJson<SummaryResp>('/buildingSummary?base=teaching-building', 60000)
    if (!d || !d.ok) {
      summaryError.value = '全楼汇总失败：' + ((d && d.error) || '未知原因')
      addLog('⚠️ ' + summaryError.value, 'warn')
    } else {
      summaryData.value = d
      const t = d.totals
      addLog(
        `🏢 全楼逐层汇总：${t ? t.floors : 0} 层 / ${t ? t.agents : 0} 人 / 撤离 ${t ? t.evacuated : 0} / 失能 ${t ? t.incapacitated : 0} / 最长 ${t && t.maxEvacCompletionTime >= 0 ? t.maxEvacCompletionTime.toFixed(1) : '—'} s`,
        'info'
      )
      const lk = d.linked
      if (lk && lk.available) {
        addLog(
          `🧬 全楼同场微观（折展单网格）：撤离 ${lk.evacuated}/${lk.agents} / 完成 ${lk.finalTime != null ? lk.finalTime.toFixed(1) : '—'} s / 失能 ${lk.incapacitated}`,
          'info'
        )
      }
    }
  } catch (e) {
    summaryError.value = '全楼汇总请求失败：' + (e instanceof Error ? e.message : String(e))
    addLog('❌ ' + summaryError.value, 'error')
  } finally {
    summaryLoading.value = false
  }
}

const engineName = computed(() => activeEngine()?.name || '未设置')

function engineTitle(): string {
  const e = activeEngine()
  return '引擎设置（当前：' + (e ? e.name : '未设置') + (e ? ' @ ' + engAbsBase(e) : '') + '）'
}

// V3-7b：顶栏模型下拉直接可选 Blender 模型（教学楼精细 / 三层小楼 / BIM glTF）
function onModelChange(ev: Event): void {
  const pick = ((ev.target as HTMLSelectElement | null)?.value || 'building') as ModelPick
  switchModelPick(pick)
}

// V3-9：教学楼楼层下拉（F1 外门出口 / F2~F4 楼梯口出口 + 3D 楼层聚焦）
function onFloorChange(ev: Event): void {
  const f = Number((ev.target as HTMLSelectElement | null)?.value || '1')
  switchTeachingFloor(f)
}
</script>

<template>
  <div class="top-bar">
    <button
      id="engineBtn"
      style="margin-right: 10px; padding: 6px 14px; border-radius: 6px; border: 1px solid #4a90d9; background: #eaf3ff; color: #1a5fb4; cursor: pointer; font-size: 13px; font-weight: 600;"
      :title="engineTitle()"
      @click="openEngineModal"
    >
      ⚙️ 引擎：{{ engineName }}
    </button>
    <select id="modelSelect" :value="modelPick" @change="onModelChange">
      <option value="simple">🏠 简单矩形房间</option>
      <option value="building">🏢 BIM 大楼模型</option>
      <option value="blender">🧱 Blender 外观模型（三层小楼）</option>
      <option value="teaching">🎓 Blender 教学楼（精细）</option>
    </select>
    <select
      v-if="modelPick === 'teaching'"
      id="floorSelect"
      :value="modelFloor"
      title="教学楼楼层：每层由同一 GLB 生成独立仿真平面；F2~F4 经楼梯口撤离并在 3D 中聚焦该层"
      style="margin-left: 6px;"
      @change="onFloorChange"
    >
      <option :value="1">F1 一层（外门出口）</option>
      <option :value="2">F2 二层（楼梯口）</option>
      <option :value="3">F3 三层（楼梯口）</option>
      <option :value="4">F4 四层（楼梯口）</option>
    </select>
    <button
      v-if="modelPick === 'teaching'"
      id="buildingSummaryBtn"
      :disabled="summaryLoading"
      title="逐层跑完教学楼 F1~F4，并做宏观跨层估算与折展全楼同场微观耦合（112 人同场、共用楼梯井与首层外门）"
      style="margin-left: 6px; padding: 4px 10px; border-radius: 6px; border: 1px solid #4a90d9; background: #eaf3ff; color: #1a5fb4; cursor: pointer; font-size: 12px; font-weight: 600;"
      @click="runBuildingSummary"
    >
      {{ summaryLoading ? '⏳ 推演中…' : '🏢 全楼汇总' }}
    </button>
    <div class="model-name">📌 当前模型: <span id="currentModel">{{ modelLabel }}</span></div>

    <div
      v-if="summaryOpen"
      id="buildingSummaryPanel"
      style="position: fixed; right: 16px; top: 64px; z-index: 9999; background: #fff; border: 1px solid #cfd8e3; border-radius: 10px; box-shadow: 0 8px 28px rgba(0, 0, 0, 0.18); padding: 12px 14px; font-size: 13px; min-width: 500px; color: #222;"
    >
      <div style="display: flex; justify-content: space-between; align-items: center; margin-bottom: 8px;">
        <strong>🏢 全楼逐层汇总（模型驱动）</strong>
        <button
          id="buildingSummaryClose"
          style="border: none; background: transparent; cursor: pointer; font-size: 15px; color: #666;"
          @click="summaryOpen = false"
        >
          ✕
        </button>
      </div>
      <div v-if="summaryLoading" style="color: #1a5fb4;">正在逐层推演 F1~F4…</div>
      <div v-else-if="summaryError" style="color: #b00020;">{{ summaryError }}</div>
      <template v-else-if="summaryData && summaryData.floors">
        <table style="border-collapse: collapse; width: 100%;">
          <thead>
            <tr style="background: #f2f6fb; text-align: left;">
              <th style="padding: 4px 6px;">楼层</th>
              <th style="padding: 4px 6px;">人数</th>
              <th style="padding: 4px 6px;">撤离</th>
              <th style="padding: 4px 6px;">失能</th>
              <th style="padding: 4px 6px;">终点(s)</th>
              <th style="padding: 4px 6px;">障碍格</th>
              <th style="padding: 4px 6px;">出口</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="f in summaryData.floors" :key="f.scenarioId" style="border-top: 1px solid #e6ecf3;">
              <td style="padding: 4px 6px;">{{ f.storey }}</td>
              <td style="padding: 4px 6px;">{{ f.agents }}</td>
              <td style="padding: 4px 6px;">{{ f.evacuated }}</td>
              <td style="padding: 4px 6px;">{{ f.incapacitated }}</td>
              <td style="padding: 4px 6px;">{{ (f.finalTime != null ? f.finalTime : f.evacCompletionTime) >= 0 ? (f.finalTime != null ? f.finalTime : f.evacCompletionTime).toFixed(1) : '—' }}</td>
              <td style="padding: 4px 6px;">{{ f.obstacles }}</td>
              <td style="padding: 4px 6px;">{{ f.exits }}</td>
            </tr>
          </tbody>
        </table>
        <div v-if="summaryData.totals" style="margin-top: 8px; color: #1a5fb4; font-weight: 600;">
          合计：{{ summaryData.totals.agents }} 人 · 撤离 {{ summaryData.totals.evacuated }} · 失能 {{ summaryData.totals.incapacitated }} · 全楼最长终点耗时
          {{ (summaryData.totals.maxFinalTime != null && summaryData.totals.maxFinalTime >= 0 ? summaryData.totals.maxFinalTime : summaryData.totals.maxEvacCompletionTime) >= 0 ? (summaryData.totals.maxFinalTime != null && summaryData.totals.maxFinalTime >= 0 ? summaryData.totals.maxFinalTime : summaryData.totals.maxEvacCompletionTime).toFixed(1) + ' s' : '—' }}
        </div>
        <div v-if="summaryData.coupled" style="margin-top: 8px; padding-top: 8px; border-top: 1px dashed #cfd8e3;">
          <div style="color: #1a5fb4; font-weight: 600; margin-bottom: 4px;">🪜 跨层联动估算（宏观楼梯 / 出口排队）</div>
          <div>
            估算全楼撤离完成：<b>{{ summaryData.coupled.estimatedBuildingEvacTime.toFixed(1) }} s</b>
            （独立逐层最长 {{ summaryData.coupled.independentMaxFinalTime.toFixed(1) }} s，+{{ summaryData.coupled.addedSeconds.toFixed(1) }} s）
          </div>
          <div>
            楼梯口最大排队 {{ summaryData.coupled.stairMaxWaitSeconds.toFixed(1) }} s；首层出口最大排队
            {{ summaryData.coupled.groundExitMaxWaitSeconds.toFixed(1) }} s；纳入 {{ summaryData.coupled.evacueesConsidered }} 名撤离者
          </div>
          <div style="margin-top: 4px; color: #666; font-size: 12px;">
            按楼梯下行延迟 {{ summaryData.coupled.stairDelaySeconds }} s/层、楼梯容量 {{ summaryData.coupled.stairCapacityPerSec }} 人/s、首层步行
            {{ summaryData.coupled.groundWalkSeconds }} s 做流量排队估算；基于逐层微观到达时间线，不是四层人员同场微观仿真。
          </div>
        </div>
        <div v-if="summaryData.linked" style="margin-top: 8px; padding-top: 8px; border-top: 1px dashed #cfd8e3;">
          <div style="color: #1a5fb4; font-weight: 600; margin-bottom: 4px;">🧬 全楼同场微观耦合（折展单网格 · 112 人同场）</div>
          <template v-if="summaryData.linked.available">
            <div>
              同场撤离完成：<b>{{ summaryData.linked.finalTime != null ? summaryData.linked.finalTime.toFixed(1) : '—' }} s</b>
              （撤离 {{ summaryData.linked.evacuated }}/{{ summaryData.linked.agents }}，失能 {{ summaryData.linked.incapacitated }}，{{ summaryData.linked.status }}/{{ summaryData.linked.terminationReason }}）
            </div>
            <div>
              网格 {{ summaryData.linked.grid }} · 出口 {{ summaryData.linked.exits }} · 步数 {{ summaryData.linked.finalStep }}
            </div>
            <div v-if="summaryData.linked.bySourceFloor" style="margin-top: 3px;">
              <span v-for="f in summaryData.linked.bySourceFloor" :key="f.floor">
                F{{ f.floor }} 出生 {{ f.evacuated }}/{{ f.agents }}（末撤 {{ f.lastEvacTime >= 0 ? f.lastEvacTime.toFixed(1) : '—' }} s）； 
              </span>
            </div>
            <div style="margin-top: 4px; color: #666; font-size: 12px;">
              折展网格：四层平面纵向展开成 59×124 单张网格，左右两条 2 格宽楼梯井贯通四层；112 人同场经楼梯井下到首层、共用 4 个外门，排队与拥堵由内核真实涌现。
              已关闭火源/烟气与出口评分拥堵重选（fireSources=[]、smoke=none、crowdWeight=0，聚焦楼梯/出口流量耦合）；不是真 3D 网格，含烟火的全楼仿真尚未实现。
            </div>
          </template>
          <div v-else style="color: #b00020;">折展场景不可用：{{ summaryData.linked.error || '未知原因' }}</div>
        </div>
        <div style="margin-top: 6px; color: #666; font-size: 12px;">
          说明：逐层独立推演 + 宏观跨层估算 + 折展全楼同场微观耦合；每层墙体/门/家具/出口/人员由同一 GLB 生成。
        </div>
      </template>
    </div>
  </div>
</template>