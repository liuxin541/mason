<script setup lang="ts">
/**
 * V3-3b(下) 地图管理弹窗（旧页 #mapModal，HTML 902–1043 + 逻辑 mapModal.ts）。
 *
 * 四块：已保存地图列表（/listMaps、点击加载 /loadMap?name=&module=&exitFlow=…）、
 *       智能体模块 + 对照实验（/modules、/compare、/compareMatrix 多种子矩阵 + 取消/续跑）、
 *       绘制新地图（120×80 编辑器：空地/墙/可燃物/门/出口/边界/火源、清除、保存 /saveMap）、
 *       从图片生成地图（/uploadMapImage）。
 * 关闭方式：✕ / 点遮罩 → closeMapModal（恢复 OrbitControls，旧页 controls.enabled = true）。
 */
import { onBeforeUnmount, onMounted, ref } from 'vue'
import {
  mm,
  setEditorCanvas,
  closeMapModal,
  loadMapList,
  clickMap,
  runCompare,
  runMatrix,
  cancelMatrix,
  resumeMatrix,
  editorClick,
  editorContextMenu,
  editorDblClick,
  setDrawType,
  clearMap,
  saveNewMap,
  toggleBoundary,
  toggleFire,
  generateMapFromFile,
  disposeMapModal
} from '@/stores/mapModal'

const editorRef = ref<HTMLCanvasElement | null>(null)
const fileRef = ref<HTMLInputElement | null>(null)

onMounted(() => {
  setEditorCanvas(editorRef.value)
})

onBeforeUnmount(() => {
  disposeMapModal()
  setEditorCanvas(null)
})
</script>

<template>
  <div id="mapModal" class="modal" :style="{ display: mm.open ? 'block' : 'none' }" @click.self="closeMapModal">
    <div class="modal-content">
      <div class="modal-header">
        <h2>🗺️ 地图管理</h2>
        <span class="close" @click="closeMapModal">&times;</span>
      </div>
      <div class="map-list">
        <h3>已保存的地图</h3>
        <ul id="mapList">
          <li v-if="mm.maps.length === 0" style="justify-content: center;">暂无地图文件</li>
          <li v-for="m in mm.maps" :key="m">
            <span @click="clickMap(m)">{{ m }}</span>
          </li>
        </ul>
        <p v-if="mm.mapsUnsupported" style="font-size: 12px; color: #e8b04a;">当前引擎不提供 /listMaps 接口，无法列出地图文件。</p>
        <button id="refreshMapsBtn" @click="loadMapList">刷新列表</button>
      </div>
      <div class="map-list" id="experimentPanel">
        <h3>智能体模块（同场景对照实验）</h3>
        <p v-if="mm.modulesUnsupported" style="font-size: 12px; color: #e8b04a;">当前引擎不提供 /modules 接口，同场景对照实验不可用（default / coordinated 模块由新引擎提供）。</p>
        <label style="margin-right: 14px;">模块
          <select
            id="agentModuleSel"
            v-model="mm.curModule"
            style="background: #1b1b22; color: #eee; border: 1px solid #444; padding: 2px 6px;"
          >
            <option v-for="m in mm.modules" :key="m.id" :value="m.id">{{ (m.id + ' ' + (m.version || '')).trim() }}</option>
          </select>
        </label>
        <label><input id="exitFlowChk" v-model="mm.exitFlow" type="checkbox" /> 出口通行模型（比流量 × 门宽）</label>
        <div style="margin-top: 8px; display: flex; gap: 10px; align-items: center; flex-wrap: wrap;">
          <span style="font-size: 12px; color: #aaa;">协同参数</span>
          <label style="font-size: 12px;">发现 ≤
            <input
              id="coordDiscover"
              v-model="mm.coordDiscover"
              type="number"
              min="1"
              max="64"
              style="width: 52px; background: #1b1b22; color: #eee; border: 1px solid #444; padding: 1px 4px;"
            />
          </label>
          <label style="font-size: 12px;">传播半径
            <input
              id="coordShare"
              v-model="mm.coordShare"
              type="number"
              min="0"
              max="32"
              style="width: 52px; background: #1b1b22; color: #eee; border: 1px solid #444; padding: 1px 4px;"
            />
          </label>
          <label style="font-size: 12px;">信任阈值
            <input
              id="coordTrust"
              v-model="mm.coordTrust"
              type="number"
              min="0"
              max="2"
              step="0.05"
              style="width: 62px; background: #1b1b22; color: #eee; border: 1px solid #444; padding: 1px 4px;"
            />
          </label>
        </div>
        <p style="font-size: 12px; color: #aaa; margin: 6px 0 0;">
          人员颜色表示「知道往哪走」：<span style="color: #fff;">白</span> 还没打听到出口、
          <span style="color: #50a0ff;">蓝</span> 已知道可用出口、
          <span style="color: #3cdc78;">绿</span> 已采信指挥广播的出口。
        </p>
        <p style="font-size: 12px; color: #aaa; margin: 6px 0 0;">
          指挥广播是「宣布」不是「命令」：只有 <b>coordinated</b> 采纳，且仍受信任阈值约束
          （广播出口明显更差时 agent 会自己找路）；<b>default</b> 完全无感。
          每次下发/撤销都会追加一行 <code>interventions.jsonl</code> 供实验记录。
        </p>
        <p style="font-size: 12px; color: #aaa; margin: 8px 0 0;">
          切换后点击左侧场景即按所选模块重新加载：<b>default</b> 为基线行为，
          <b>coordinated</b> 为协同疏散（发现-传播-承诺），三个参数在<b>加载时</b>生效。
          出口通行模型默认开启（V1.1 语义：比流量 × 门宽），取消勾选退回 V1.0 容量节流语义。
        </p>
        <div style="margin-top: 10px; display: flex; gap: 8px; align-items: center; flex-wrap: wrap;">
          <select
            id="cmpScenarioSel"
            v-model="mm.cmpSel"
            style="background: #1b1b22; color: #eee; border: 1px solid #444; padding: 2px 6px;"
          >
            <option v-for="s in mm.cmpScenarios" :key="s" :value="s">{{ s }}</option>
          </select>
          <button id="cmpRunBtn" @click="runCompare">跑对比（default vs coordinated）</button>
          <span id="cmpStatus" style="font-size: 12px; color: #8bd;">{{ mm.cmpStatus }}</span>
        </div>
        <div id="cmpResult" style="margin-top: 8px; font-size: 12px; color: #ddd;" v-html="mm.cmpResultHtml"></div>
        <div style="margin-top: 10px; display: flex; gap: 8px; align-items: center; flex-wrap: wrap;">
          <span style="font-size: 12px; color: #aaa;">种子</span>
          <input
            id="cmpSeeds"
            v-model="mm.cmpSeeds"
            type="text"
            style="width: 160px; background: #1b1b22; color: #eee; border: 1px solid #444; padding: 2px 6px;"
          />
          <button id="cmpMatrixBtn" @click="runMatrix">跑多种子矩阵</button>
          <button id="cmpMatrixCancelBtn" :style="{ display: mm.matrixRunning ? '' : 'none' }" @click="cancelMatrix">取消</button>
          <button id="cmpMatrixResumeBtn" :style="{ display: mm.matrixResumable ? '' : 'none' }" @click="resumeMatrix">继续</button>
          <span id="cmpMatrixStatus" style="font-size: 12px; color: #8bd;">{{ mm.cmpMatrixStatus }}</span>
        </div>
        <div id="cmpMatrixResult" style="margin-top: 8px; font-size: 12px; color: #ddd;" v-html="mm.cmpMatrixResultHtml"></div>
      </div>
      <div class="map-editor">
        <h3>绘制新地图</h3>
        <canvas
          id="editorCanvas"
          ref="editorRef"
          width="600"
          height="400"
          class="editor-canvas"
          @click="editorClick"
          @contextmenu="editorContextMenu"
          @dblclick="editorDblClick"
        ></canvas>
        <div class="editor-controls">
          <button id="drawEmptyBtn" style="background: #111; color: white;" @click="setDrawType(0)">⬛ 空地(0)</button>
          <button id="drawWallBtn" style="background: #4a4a5a; color: white;" @click="setDrawType(1)">🧱 墙(1)</button>
          <button id="drawCombustBtn" style="background: #ff8c00; color: black;" @click="setDrawType(2)">🔥 可燃物(2)</button>
          <button id="drawDoorBtn" style="background: #2196f3; color: white;" @click="setDrawType(3)">🚪 门(3)</button>
          <button id="drawExitBtn" style="background: #4caf50; color: white;" @click="setDrawType(4)">🚪 出口(4)</button>
          <button id="drawBoundaryBtn" style="background: #ffeb3b; color: black;" @click="toggleBoundary">
            {{ mm.drawingBoundary ? '🟨 取消边界' : '🟨 边界' }}
          </button>
          <button id="drawFireBtn" style="background: #ff1744; color: white;" @click="toggleFire">
            {{ mm.drawingFire ? '🔥 取消火源' : '🔥 火源' }}
          </button>
          <button id="clearMapBtn" @click="clearMap">清除全部(设为0)</button>
          <input id="newMapName" v-model="mm.newMapName" type="text" placeholder="地图名称.map" />
          <button id="saveNewMapBtn" @click="saveNewMap">保存地图</button>
        </div>
        <p style="font-size: 12px;">提示：点击"火源"后在地图上点击放置/删除火源（红色圆点）。点击"边界"后点击画点，双击闭合。</p>
      </div>
      <div class="image-upload-area">
        <h3>从图片生成地图</h3>
        <p style="font-size: 12px;">上传建筑平面图（白色背景，黑色墙体），调整阈值后生成障碍物地图。</p>
        <input id="imageInput" ref="fileRef" type="file" accept="image/*" />
        <br />
        <label>二值化阈值: <span id="thresholdLabel">{{ mm.threshold }}</span></label>
        <input id="thresholdSlider" v-model.number="mm.threshold" type="range" min="0" max="255" />
        <br />
        <button id="generateMapBtn" @click="generateMapFromFile(fileRef?.files?.[0])">生成地图并应用</button>
        <br />
        <img id="previewImage" class="preview-img" style="display: none;" alt="预览" />
      </div>
    </div>
  </div>
</template>