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
  openZoomModal,
  toggleFoldedPlan,
  foldedTogglePlay,
  foldedSeek
} from '@/stores/plan'
import PlanZoomModal from '@/components/PlanZoomModal.vue'

const minimapRef = ref<HTMLCanvasElement | null>(null)

function onFoldedSeek(e: Event): void {
  const v = Number((e.target as HTMLInputElement | null)?.value || '0')
  foldedSeek(v)
}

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
      <span v-if="planUi.modelDriven" id="fi-model-tag" class="fi-item" title="平面图已联动 Blender 教学楼模型驱动场景（F1~F4 与顶栏/3D 同步）">🏫 模型驱动 · 4 层</span>
      <button
        v-if="planUi.foldedAvailable"
        id="btn-folded-plan"
        :disabled="planUi.foldedLoading"
        :title="planUi.foldedMode ? '退出折展全楼同场平面，返回当前楼层' : '查看折展全楼同场平面（四层 59×124 单网格 + 112 人回放）'"
        style="margin-left: auto; padding: 3px 10px; border-radius: 6px; border: 1px solid #4a90d9; background: #eaf3ff; color: #1a5fb4; cursor: pointer; font-size: 11px; font-weight: 600;"
        @click="toggleFoldedPlan"
      >
        {{ planUi.foldedMode ? '↩ 返回楼层' : planUi.foldedLoading ? '⏳ 生成全楼…' : '🧬 全楼同场' }}
      </button>
    </div>
    <!-- ★ V3-13：折展全楼同场回放控制条 -->
    <div
      v-if="planUi.foldedMode"
      id="folded-plan-bar"
      style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap; padding: 4px 8px; margin-bottom: 4px; border-radius: 8px; border: 1px solid rgba(100, 160, 255, 0.3); background: rgba(20, 35, 65, 0.85); font-size: 11px; color: #bcd;"
    >
      <button
        id="folded-plan-play"
        style="padding: 2px 9px; border-radius: 5px; border: 1px solid #4a90d9; background: #eaf3ff; color: #1a5fb4; cursor: pointer; font-weight: 600;"
        @click="foldedTogglePlay"
      >
        {{ planUi.foldedPlaying ? '⏸ 暂停' : '▶ 播放' }}
      </button>
      <input
        id="folded-plan-slider"
        type="range"
        min="0"
        :max="Math.max(0, planUi.foldedFrameCount - 1)"
        :value="planUi.foldedFrameIdx"
        style="flex: 1 1 160px; min-width: 120px;"
        @input="onFoldedSeek"
      />
      <span id="folded-plan-label" style="white-space: nowrap;">
        t={{ planUi.foldedTime }} s · 在场 {{ planUi.foldedActive }} · 撤离 {{ planUi.foldedEvac }}/{{ planUi.foldedAgents }}（完成 {{ planUi.foldedFinalTime.toFixed(1) }} s）
      </span>
      <button
        id="folded-plan-exit"
        style="padding: 2px 8px; border-radius: 5px; border: 1px solid #6b7f9e; background: transparent; color: #bcd; cursor: pointer;"
        @click="toggleFoldedPlan"
      >
        ✕ 退出全楼
      </button>
    </div>
    <div
      v-if="planUi.foldedMode"
      id="folded-plan-legend"
      style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap; padding: 2px 8px; margin-bottom: 4px; font-size: 10px; color: #8fa8c8;"
    >
      <span>折展全楼 {{ planUi.foldedGridLabel }} · {{ planUi.foldedFrameCount }} 帧</span>
      <span style="color: #ffd54f;">● F1</span>
      <span style="color: #4fc3f7;">● F2</span>
      <span style="color: #81c784;">● F3</span>
      <span style="color: #e57373;">● F4</span>
      <span style="color: #00c8ff;">▮ 楼梯井</span>
      <span style="color: #4caf50;">● 出口</span>
      <span>人员按出生楼层着色；已撤离/失能不再绘制；无烟火（仅楼梯/出口流量耦合）</span>
    </div>
    <div v-if="planUi.foldedError" id="folded-plan-error" style="color: #ff8a80; font-size: 11px; padding: 2px 6px;">{{ planUi.foldedError }}</div>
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
          <span>{{ planUi.foldedMode ? '🧬 FOLDED WHOLE BUILDING · ' + planUi.foldedGridLabel : '◉ FLOOR PLAN' }}</span>
          <div id="floor-controls" v-show="!planUi.foldedMode">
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