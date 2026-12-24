<script setup lang="ts">
import { computed, ref } from 'vue'
import { activeEngine, engAbsBase, openEngineModal } from '@/stores/engine'
import { sendCommand } from '@/stores/sim'
import { addLog } from '@/stores/ui'

const modelMode = ref<'simple' | 'building'>('simple')
const modelLabel = ref('简单矩形房间')

const engineName = computed(() => activeEngine()?.name || '未设置')

function engineTitle(): string {
  const e = activeEngine()
  return '引擎设置（当前：' + (e ? e.name : '未设置') + (e ? ' @ ' + engAbsBase(e) : '') + '）'
}

function onModelChange(): void {
  if (modelMode.value === 'simple') {
    sendCommand('map_simple')
    modelLabel.value = '简单矩形房间'
    addLog('🏠 切换到简单矩形房间 (20x14x8)', 'info')
  } else {
    sendCommand('map_building')
    modelLabel.value = 'BIM大楼模型'
    addLog('🏢 切换到BIM大楼模型', 'info')
  }
  // 3D 楼体清理/重建与背景色切换由 V3-2 的渲染层接管（通过 modelMode 监听）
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
    <select id="modelSelect" v-model="modelMode" @change="onModelChange">
      <option value="simple" selected>🏠 简单矩形房间</option>
      <option value="building">🏢 BIM 大楼模型</option>
    </select>
    <div class="model-name">📌 当前模型: <span id="currentModel">{{ modelLabel }}</span></div>
  </div>
</template>