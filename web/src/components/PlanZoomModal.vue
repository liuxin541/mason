<script setup lang="ts">
/**
 * V3-3b 平面图全屏放大弹窗（旧页 #zoom-modal / setupZoomModal 4515–4944）。
 * 独立坐标系 zoomView；滚轮缩放、左/右键拖动平移、双击定位 3D 视图、ESC 关闭、悬停体素提示。
 */
import { onBeforeUnmount, onMounted, ref } from 'vue'
import {
  planUi,
  zoomTip,
  setZoomEls,
  zoomStepFloor,
  zoomFit,
  closeZoomModal,
  zoomWheel,
  zoomMouseDown,
  zoomDocMouseMove,
  zoomDocMouseUp,
  zoomDblClick,
  zoomHoverMove,
  zoomHoverLeave
} from '@/stores/plan'

const canvasRef = ref<HTMLCanvasElement | null>(null)
const bodyRef = ref<HTMLDivElement | null>(null)

function onKeyDown(e: KeyboardEvent): void {
  if (e.key === 'Escape' && planUi.zoomOpen) closeZoomModal()
}

onMounted(() => {
  setZoomEls(canvasRef.value, bodyRef.value)
  document.addEventListener('mousemove', zoomDocMouseMove)
  document.addEventListener('mouseup', zoomDocMouseUp)
  document.addEventListener('keydown', onKeyDown)
})

onBeforeUnmount(() => {
  document.removeEventListener('mousemove', zoomDocMouseMove)
  document.removeEventListener('mouseup', zoomDocMouseUp)
  document.removeEventListener('keydown', onKeyDown)
  setZoomEls(null, null)
})
</script>

<template>
  <div id="zoom-modal" class="zoom-modal" :style="{ display: planUi.zoomOpen ? 'flex' : 'none' }">
    <div class="zoom-modal-header">
      <span id="zoom-modal-title">2D 俯视图 - 放大模式</span>
      <div class="zoom-modal-controls">
        <button id="zoom-floor-down" title="下一层" @click="zoomStepFloor(-1)">▼</button>
        <span id="zoom-floor-label">{{ planUi.zoomFloorLabel }}</span>
        <button id="zoom-floor-up" title="上一层" @click="zoomStepFloor(1)">▲</button>
        <button id="zoom-fit" title="自动适配" @click="zoomFit">适配</button>
        <button id="zoom-close" title="关闭 (ESC)" @click="closeZoomModal">✕ 关闭</button>
      </div>
    </div>
    <div class="zoom-modal-body" ref="bodyRef">
      <canvas
        id="zoom-canvas"
        ref="canvasRef"
        @wheel.prevent="zoomWheel"
        @mousedown="zoomMouseDown"
        @dblclick="zoomDblClick"
        @mousemove="zoomHoverMove"
        @mouseleave="zoomHoverLeave"
        @contextmenu.prevent
      ></canvas>
      <div id="zoom-legend" class="zoom-legend">
        <div class="lg-row"><span class="lg-swatch" style="background: #3a3a4a"></span>墙体</div>
        <div class="lg-row"><span class="lg-swatch" style="background: #4caf50"></span>出口</div>
        <div class="lg-row"><span class="lg-swatch" style="background: #ff5722"></span>火源</div>
        <div class="lg-row"><span class="lg-swatch" style="background: rgba(100, 140, 180, 0.6)"></span>烟雾</div>
        <div class="lg-row"><span class="lg-swatch" style="background: #ffffff"></span>人员</div>
        <div class="lg-row"><span class="lg-swatch" style="background: #ffff00"></span>相机</div>
      </div>
      <div
        id="zoom-tooltip"
        class="zoom-tooltip"
        :style="{ display: zoomTip.show ? 'block' : 'none', left: zoomTip.left + 'px', top: zoomTip.top + 'px' }"
        v-html="zoomTip.html"
      ></div>
    </div>
    <div class="zoom-modal-footer">
      <span>💡 滚轮缩放 · 左键拖动平移 · 双击定位 3D 视图 · ESC 关闭</span>
    </div>
  </div>
</template>