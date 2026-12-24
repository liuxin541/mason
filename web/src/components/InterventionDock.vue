<script setup lang="ts">
/**
 * 干预台（V3-3，旧页 mountInterventionDock 搬入的四个块，顺序与旧页一致）：
 *   1. 剂量曲线（实线累计剂量 · 虚线影子基线 · 竖线变更点）
 *   2. 参数预设（/reconfigure hot + /hold + 打变更点）
 *   3. 指挥干预（/guidance 广播 / 撤销 + /blockExit 封堵）
 *   4. 就地避险（/hold 停令：步数 / 范围 / 周期 / 错峰）
 * 所有 id / 文案 / 内联样式与旧页一致（4 套 e2e 在 V3-4 前仍跑正式页，V3-4 切换后直接复用）。
 */
import { onMounted, ref, watch } from 'vue'
import { dose, drawDoseChart, setDoseCanvas } from '@/stores/dose'
import {
  DOSE_PRESETS,
  HD_SCOPES,
  applyPreset,
  blockExit,
  guidanceCommand,
  guidanceSetSelected,
  holdCommand,
  iv
} from '@/stores/intervention'

const canvasRef = ref<HTMLCanvasElement | null>(null)

onMounted(() => {
  setDoseCanvas(canvasRef.value)
  drawDoseChart(canvasRef.value)
})

// 每次采样 / 打变更点 → 重绘（等价旧页 doseSample / doseMarkFork 里直接调 drawDoseChart）
watch(
  () => dose.tick,
  () => drawDoseChart(canvasRef.value)
)
</script>

<template>
  <div id="dockBody" style="display: flex; flex-direction: column; gap: 6px;">
    <!-- 剂量曲线：实线 = 累计剂量（Σ 每人所在格烟浓度 · 步），虚线 = 影子基线（变更前斜率外推），竖线 = 变更点 -->
    <div id="doseRow">
      <div style="display: flex; justify-content: space-between; align-items: baseline;">
        <span style="font-size: 12px; color: #f3b;">剂量曲线</span>
        <span id="doseStat" style="font-size: 12px; color: #9cf;">{{ dose.statText }}</span>
      </div>
      <canvas
        id="dose-canvas"
        ref="canvasRef"
        width="440"
        height="120"
        style="width: 100%; height: 120px; margin-top: 4px; background: #0f0f14; border: 1px solid #333; border-radius: 4px;"
      ></canvas>
      <div style="font-size: 11px; color: #888; margin-top: 2px;">
        实线 累计剂量 · 虚线 影子基线（改参数前的斜率外推） · 竖线 + 标签 参数变更点
      </div>
    </div>

    <!-- 参数预设：一键把「三通道 + 行为零件」拨到实验里验证过的档位；每次应用都会在剂量曲线上打一个变更点 -->
    <div id="psRow" style="display: flex; gap: 8px; align-items: center; flex-wrap: wrap;">
      <span style="font-size: 12px; color: #f3b;">参数预设</span>
      <select
        id="psSel"
        v-model="iv.psSel"
        style="background: #1b1b22; color: #eee; border: 1px solid #444; padding: 2px 6px; max-width: 260px;"
      >
        <option v-for="p in DOSE_PRESETS" :key="p.id" :value="p.id">{{ p.label }}</option>
      </select>
      <button id="psApplyBtn" @click="applyPreset()">一键应用</button>
      <span id="psStatus" :style="{ fontSize: '12px', color: iv.psStatusColor }">{{ iv.psStatusText }}</span>
    </div>

    <div
      id="gdRow"
      style="margin-top: 10px; padding-top: 8px; border-top: 1px dashed #333; display: flex; gap: 8px; align-items: center; flex-wrap: wrap;"
    >
      <span style="font-size: 12px; color: #f3b;">指挥干预</span>
      <select
        id="gdExitSel"
        v-model="iv.gdExitSel"
        style="background: #1b1b22; color: #eee; border: 1px solid #444; padding: 2px 6px;"
      >
        <option v-for="e in iv.exits" :key="e.id" :value="e.id" :title="iv.exitLabels[e.id] ? e.id : undefined">
          {{ e.label || e.id }}
        </option>
      </select>
      <button id="gdSetBtn" @click="guidanceSetSelected()">广播引导</button>
      <button id="gdClearBtn" @click="guidanceCommand('clear')">撤销引导</button>
      <button id="gdBlockBtn" style="color: #f88;" @click="blockExit()">封堵该出口</button>
      <span id="gdStatus" :style="{ fontSize: '12px', color: iv.guidanceColor }">{{ iv.guidanceText }}</span>
    </div>

    <!-- 就地避险：POST /hold?steps&scope&period&stagger。
         period=0 是一次性停令；period>0 变成占空比（每 period 步停 steps 步），
         stagger 只在占空比下有意义：0 全员同相、1 按序号错相位。 -->
    <div id="hdRow" style="display: flex; gap: 8px; align-items: center; flex-wrap: wrap;">
      <span style="font-size: 12px; color: #f3b;">就地避险</span>
      <label style="font-size: 12px;" title="停多少步；0 = 解除停令"
        >停
        <input
          id="hdSteps"
          v-model="iv.hdSteps"
          type="number"
          min="0"
          max="200"
          step="1"
          style="width: 56px; background: #1b1b22; color: #eee; border: 1px solid #444; padding: 1px 4px;"
      /></label>
      <label style="font-size: 12px;" title="对谁停：全员 / 奇偶序号 / 烟区内外 / 排队中 / 流动中"
        >范围
        <select
          id="hdScope"
          v-model="iv.hdScope"
          style="background: #1b1b22; color: #eee; border: 1px solid #444; padding: 1px 4px;"
        >
          <option v-for="s in HD_SCOPES" :key="s.value" :value="s.value">{{ s.label }}</option>
        </select></label
      >
      <label style="font-size: 12px;" title="0 = 只停一次；N>0 = 每 N 步停一次，循环到结束"
        >周期
        <input
          id="hdPeriod"
          v-model="iv.hdPeriod"
          type="number"
          min="0"
          max="200"
          step="1"
          style="width: 56px; background: #1b1b22; color: #eee; border: 1px solid #444; padding: 1px 4px;"
      /></label>
      <label
        style="font-size: 12px; display: inline-flex; align-items: center; gap: 4px;"
        title="仅占空比模式：按序号错开相位，避免全员一起走停"
        ><input id="hdStagger" v-model="iv.hdStagger" type="checkbox" style="accent-color: #0d9488;" />错峰</label
      >
      <button id="hdApplyBtn" @click="holdCommand(false)">下发停令</button>
      <button id="hdClearBtn" @click="holdCommand(true)">解除停令</button>
      <span id="hdStatus" :style="{ fontSize: '12px', color: iv.holdStatusColor }">{{ iv.holdStatus }}</span>
    </div>
  </div>
</template>