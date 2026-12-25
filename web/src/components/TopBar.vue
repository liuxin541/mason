<script setup lang="ts">
import { computed } from 'vue'
import { activeEngine, engAbsBase, openEngineModal } from '@/stores/engine'
import { modelFloor, modelLabel, modelPick, switchModelPick, switchTeachingFloor, type ModelPick } from '@/stores/model'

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
    <div class="model-name">📌 当前模型: <span id="currentModel">{{ modelLabel }}</span></div>
  </div>
</template>