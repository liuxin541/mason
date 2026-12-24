<script setup lang="ts">
import { computed } from 'vue'
import { activeEngine, engAbsBase, openEngineModal } from '@/stores/engine'
import { modelLabel, modelPick, switchModelPick, type ModelPick } from '@/stores/model'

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
    <div class="model-name">📌 当前模型: <span id="currentModel">{{ modelLabel }}</span></div>
  </div>
</template>