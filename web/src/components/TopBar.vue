<script setup lang="ts">
import { computed } from 'vue'
import { activeEngine, engAbsBase, openEngineModal } from '@/stores/engine'
import { modelLabel, modelMode, switchModel } from '@/stores/model'
import { addLog } from '@/stores/ui'

const engineName = computed(() => activeEngine()?.name || '未设置')

function engineTitle(): string {
  const e = activeEngine()
  return '引擎设置（当前：' + (e ? e.name : '未设置') + (e ? ' @ ' + engAbsBase(e) : '') + '）'
}

// V3-2：切模式 = 渲染层清理/重建楼体 + 背景与粒子混合模式 + 下发 map_* 命令（见 stores/model.ts）
function onModelChange(): void {
  const mode = modelMode.value
  if (mode !== 'building' && mode !== 'simple') return
  addLog(mode === 'building' ? '🏢 切换到BIM大楼模型' : '🏠 切换到简单矩形房间 (20x14x8)', 'info')
  switchModel(mode, { announce: false })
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
      <option value="simple">🏠 简单矩形房间</option>
      <option value="building">🏢 BIM 大楼模型</option>
    </select>
    <div class="model-name">📌 当前模型: <span id="currentModel">{{ modelLabel }}</span></div>
  </div>
</template>