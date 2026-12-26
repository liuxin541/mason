<script setup lang="ts">
import { ref } from 'vue'
import { sendCommand } from '@/stores/sim'
import { addLog } from '@/stores/ui'
import { stageFrameScene, stageResetScene } from '@/stores/bridge'
import { openMapModal as openMapModalDialog } from '@/stores/mapModal'
import { agentCam, toggleAgentCam } from '@/stores/agentCam'

const personsHidden = ref(false)
const noFireActive = ref(false)
const activeSpeed = ref(1)
const speeds = [1, 2, 3, 4, 8]

function togglePersons(): void {
  sendCommand('togglePersons')
  personsHidden.value = !personsHidden.value
}

function toggleNoFire(): void {
  noFireActive.value = !noFireActive.value
  if (noFireActive.value) {
    sendCommand('noFire')
    addLog('🚭 无火模式已开启（仅观察人员行为）', 'info')
  } else {
    // 退出无火模式：恢复正常火灾模拟
    sendCommand('start')
    addLog('🔥 恢复火灾模拟模式', 'info')
  }
}

function setSpeed(s: number): void {
  activeSpeed.value = s
  sendCommand('speed_' + s)
  addLog(`速度切换至 ${s} 倍`, 'info')
}

function openMapModal(): void {
  // V3-3b(下)：地图管理弹窗（已保存地图 / 绘制编辑器 / 图片生成 / 对照实验与矩阵）
  openMapModalDialog()
}

// V3-2：3D 视角按当前 BIM 包围盒 / 网格重新取全景（旧页 btn-fit3d）
function fit3d(): void {
  stageFrameScene()
}

// V3-2：旧页 resetBtn = 清墙体/楼体并重新加载建筑模型 + 下发 reset
function resetScene(): void {
  stageResetScene()
  sendCommand('reset')
}
</script>

<template>
  <div class="control-bar">
    <button id="startBtn" class="start-btn" @click="sendCommand('start')">▶ 启动/重置</button>
    <button id="pauseBtn" class="pause-btn" @click="sendCommand('pause')">⏸ 暂停</button>
    <button id="resumeBtn" class="resume-btn" @click="sendCommand('resume')">▶ 继续</button>
    <button id="stepBtn" class="step-btn" @click="sendCommand('step')">⏩ 单步</button>
    <button id="resetBtn" class="reset-btn" @click="resetScene">🔄 重置</button>
    <button id="mapBtn" class="map-btn" @click="openMapModal">🗺️ 地图</button>
    <button id="togglePersonsBtn" class="toggle-persons-btn" @click="togglePersons">
      {{ personsHidden ? '👤 显示人员' : '👤 隐藏人员' }}
    </button>
    <button
      id="agentCamBtn"
      class="toggle-persons-btn agent-cam-btn"
      :class="{ active: agentCam.open }"
      title="逃生人员第一视角小窗（可切换跟随人员）"
      @click="toggleAgentCam"
    >
      {{ agentCam.open ? '📹 人视角(开)' : '📹 人视角' }}
    </button>
    <button id="btn-fit3d" class="toggle-persons-btn" title="3D 视角：按 BIM 模型包围盒重新取全景" @click="fit3d">
      🖼️ 3D 适配
    </button>
    <button id="noFireBtn" class="nofire-btn" :class="{ active: noFireActive }" @click="toggleNoFire">
      {{ noFireActive ? '🚭 无火模式(开)' : '🚭 无火模式' }}
    </button>
    <span class="speed-label">速度:</span>
    <button
      v-for="s in speeds"
      :key="s"
      class="speed-btn"
      :class="{ active: activeSpeed === s }"
      :data-speed="s"
      @click="setSpeed(s)"
    >
      {{ s }}×
    </button>
  </div>
</template>