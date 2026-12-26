<script setup lang="ts">
/**
 * V3-17：逃生人员第一视角小窗。
 * - 控制条「📹 人视角」打开；窗口右上角关闭/上一人/下一人；
 * - 画布由 RenderStage 用第二个小 WebGLRenderer 渲染同一场景（约 15 fps），关闭即销毁；
 * - 状态由 stage 写回 stores/agentCam（跟随者、序号、切换提示）。
 */
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { agentCam, setAgentCamOpen } from '@/stores/agentCam'
import { stageAttachAgentCamCanvas, stageCycleAgentCam } from '@/stores/bridge'

const canvasRef = ref<HTMLCanvasElement | null>(null)

onMounted(() => {
  if (canvasRef.value) stageAttachAgentCamCanvas(canvasRef.value)
})

onBeforeUnmount(() => {
  stageAttachAgentCamCanvas(null)
})

function close(): void {
  setAgentCamOpen(false)
}
</script>

<template>
  <div v-if="agentCam.open" id="agentCamWindow" class="agent-cam-window">
    <div class="agent-cam-head">
      <span class="agent-cam-title">
        <span class="agent-cam-live" aria-hidden="true"></span>
        📹 逃生人员视角
        <span id="agentCamWho" class="agent-cam-who">{{ agentCam.following || '--' }}</span>
      </span>
      <div class="agent-cam-actions">
        <button
          id="agentCamPrev"
          type="button"
          title="上一位可行动人员"
          :disabled="agentCam.state !== 'following' || agentCam.total <= 1"
          @click="stageCycleAgentCam(-1)"
        >
          ‹
        </button>
        <button
          id="agentCamNext"
          type="button"
          title="下一位可行动人员"
          :disabled="agentCam.state !== 'following' || agentCam.total <= 1"
          @click="stageCycleAgentCam(1)"
        >
          ›
        </button>
        <button id="agentCamClose" type="button" title="关闭小窗" @click="close">✕</button>
      </div>
    </div>
    <div class="agent-cam-view">
      <canvas id="agentCamCanvas" ref="canvasRef" width="384" height="240"></canvas>
      <div v-if="agentCam.state === 'following'" class="agent-cam-hud">
        <span id="agentCamIndex">{{ agentCam.index + 1 }}/{{ agentCam.total }}</span>
        <span class="agent-cam-status">跟随中</span>
      </div>
      <div v-if="agentCam.state === 'no-person'" id="agentCamEmpty" class="agent-cam-empty">
        暂无行动人员
        <small>启动仿真或等待人员出现后自动跟随</small>
      </div>
    </div>
    <div id="agentCamHint" class="agent-cam-hint">{{ agentCam.hint || '等待人员数据…' }}</div>
  </div>
</template>