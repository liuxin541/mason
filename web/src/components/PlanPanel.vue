<script setup lang="ts">
/**
 * V3-3b 平面图页（旧页 #rpPagePlan：楼层信息条 / 楼层缩略条 / 小地图 / 工具栏 / 图例 / 悬停提示 / 放大弹窗）。
 *
 * DOM id/class/文案与旧页一致；画布绘制与交互逻辑在 stores/plan.ts + render2d/minimap.ts。
 * 房间监控（📹）在旧页默认停用，点击只提示「房间监控功能已停用」。
 */
import { onBeforeUnmount, onMounted, ref } from 'vue'
import {
  planUi,
  miniTip,
  setMinimapCanvas,
  planOnShow,
  floorStep,
  selectFloorIndex,
  toggleOption,
  toggleLegend,
  fitView,
  toggleMonitorMode,
  minimapWheel,
  minimapMouseDown,
  minimapDocMouseMove,
  minimapDocMouseUp,
  minimapClick,
  minimapHover,
  minimapLeave,
  openZoomModal
} from '@/stores/plan'
import PlanZoomModal from '@/components/PlanZoomModal.vue'

const minimapRef = ref<HTMLCanvasElement | null>(null)

onMounted(() => {
  setMinimapCanvas(minimapRef.value)
  document.addEventListener('mousemove', minimapDocMouseMove)
  document.addEventListener('mouseup', minimapDocMouseUp)
  planOnShow()
})

onBeforeUnmount(() => {
  document.removeEventListener('mousemove', minimapDocMouseMove)
  document.removeEventListener('mouseup', minimapDocMouseUp)
  setMinimapCanvas(null)
})
</script>

<template>
  <div class="plan-box" style="flex: 1 1 auto; min-height: 0;">
    <h3>🗺️ 楼层平面图</h3>
    <!-- ★ 楼层信息条 -->
    <div id="floor-info-bar">
      <span id="fi-floor" class="fi-pill">{{ planUi.fiFloor }}</span>
      <span class="fi-item">📐 建筑面积: <strong id="fi-area">{{ planUi.fiArea }}</strong> m²</span>
      <span class="fi-item">👥 人员: <strong id="fi-persons">{{ planUi.fiPersons }}</strong></span>
      <span class="fi-item">🚪 出口: <strong id="fi-exits">{{ planUi.fiExits }}</strong></span>
      <span class="fi-item" id="fi-status-wrap">⚠️ 状态: <strong id="fi-status" :class="planUi.fiStatusClass">{{ planUi.fiStatus }}</strong></span>
    </div>
    <div class="plan-body">
      <!-- ★ 楼层缩略条（点击直跳楼层） -->
      <div id="floor-thumb-strip" :style="{ display: planUi.thumbShow ? 'flex' : 'none' }">
        <template v-for="n in planUi.thumbCount" :key="n">
          <div>
            <div class="thumb-label">F{{ n }}</div>
            <canvas
              width="60"
              height="60"
              :class="{ active: planUi.thumbActive === n - 1 }"
              :title="`楼层 F${n}`"
              :data-floor-idx="n - 1"
              @click="selectFloorIndex(n - 1)"
            ></canvas>
          </div>
        </template>
      </div>
      <!-- ★ 小地图（主图） -->
      <div id="minimap-container">
        <div id="minimap-title">
          <span>◉ FLOOR PLAN</span>
          <div id="floor-controls">
            <button id="floor-down" title="下一层" @click="floorStep(-1)">▼</button>
            <span id="floor-label">{{ planUi.floorLabel }}</span>
            <button id="floor-up" title="上一层" @click="floorStep(1)">▲</button>
          </div>
        </div>
        <canvas
          id="minimap"
          ref="minimapRef"
          width="720"
          height="720"
          @wheel.prevent="minimapWheel"
          @mousedown="minimapMouseDown"
          @click="minimapClick"
          @mousemove="minimapHover"
          @mouseleave="minimapLeave"
          @contextmenu.prevent
        ></canvas>
        <!-- ★ 工具栏：图层切换 -->
        <div id="minimap-toolbar">
          <button id="btn-legend" :class="{ active: planUi.legendOpen }" title="图例" @click="toggleLegend">📋 图例</button>
          <button id="btn-grid" :class="{ active: planUi.optGrid }" title="网格线" @click="toggleOption('grid')">🔲 网格</button>
          <button id="btn-overlay" :class="{ active: planUi.optOverlay }" title="楼层偏移叠加" @click="toggleOption('overlay')">🗂️ 叠加</button>
          <button id="btn-scale" :class="{ active: planUi.optScale }" title="比例尺/指北针" @click="toggleOption('scale')">📏 比例</button>
          <button id="btn-fit" title="自动适配视图" @click="fitView">🖼️ 适配</button>
          <button id="btn-focus" :class="{ active: planUi.optFocus }" title="点击地图定位主视图" @click="toggleOption('focus')">🎯 定位</button>
          <button id="btn-zoom" title="全屏放大查看" @click="openZoomModal">🔍 放大</button>
          <button id="btn-monitor" title="监控模式：点击房间查看监控" @click="toggleMonitorMode">📹 监控</button>
        </div>
      </div>
      <!-- ★ 悬停信息 -->
      <div
        id="minimap-tooltip"
        :style="{ display: miniTip.show ? 'block' : 'none', left: miniTip.left + 'px', top: miniTip.top + 'px' }"
        v-html="miniTip.html"
      ></div>
    </div>
    <!-- ★ 图例（浮层，在 plan-box 层级，不受 plan-body overflow:hidden 限制） -->
    <div id="minimap-legend" :style="{ display: planUi.legendOpen ? 'block' : 'none' }">
      <div class="lg-row"><span class="lg-swatch" style="background: #3a3a4a"></span>墙体</div>
      <div class="lg-row"><span class="lg-swatch" style="background: #4caf50"></span>出口</div>
      <div class="lg-row"><span class="lg-swatch" style="background: #ff5722"></span>火源</div>
      <div class="lg-row"><span class="lg-swatch" style="background: rgba(100, 140, 180, 0.6)"></span>烟雾</div>
      <div class="lg-row"><span class="lg-swatch" style="background: #ffffff"></span>人员</div>
      <div class="lg-row" id="lg-monitor"><span class="lg-swatch" style="background: #00aaff"></span>监控点</div>
    </div>
  </div>
  <PlanZoomModal />
</template>