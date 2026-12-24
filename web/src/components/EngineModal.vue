<script setup lang="ts">
import { nextTick, ref } from 'vue'
import {
  engine,
  engAll,
  engAbsBase,
  openEngineModal,
  closeEngineModal,
  pickEngine,
  testEngine,
  deleteCustomEngine,
  addCustomEngine,
  applyPickedEngine
} from '@/stores/engine'

const addName = ref('')
const addUrl = ref('')
const urlInput = ref<HTMLInputElement | null>(null)
const addTesting = ref(false)

// 供模板显示（模板内直接调用）
void openEngineModal

function stOf(id: string): { dot: string; text: string; fail: boolean } {
  const st = engine.status[id]
  if (!st) return { dot: '#94a3b8', text: '未检测', fail: false }
  if (st.state === 'testing') return { dot: '#f59e0b', text: '检测中…', fail: false }
  if (st.state === 'ok') return { dot: '#16a34a', text: st.text, fail: false }
  return { dot: '#dc2626', text: st.text, fail: true }
}

function rowStyle(id: string): Record<string, string> {
  const picked = id === engine.pickId
  return {
    display: 'flex',
    'align-items': 'flex-start',
    gap: '10px',
    padding: '10px 12px',
    'margin-bottom': '8px',
    border: '1px solid ' + (picked ? '#2563eb' : '#e5e7eb'),
    'border-radius': '8px',
    background: picked ? '#eff6ff' : '#fff',
    cursor: 'pointer'
  }
}

function toggleAdd(): void {
  engine.addOpen = !engine.addOpen
  if (engine.addOpen) {
    void nextTick(() => urlInput.value?.focus())
  }
}

async function submitAdd(): Promise<void> {
  if (addTesting.value) return
  addTesting.value = true
  try {
    await addCustomEngine(addName.value, addUrl.value)
    // 添加成功会清空 addMsg 并收起面板（与旧页一致）
    if (!engine.addMsg) {
      addName.value = ''
      addUrl.value = ''
    }
  } finally {
    addTesting.value = false
  }
}
</script>

<template>
  <div
    id="engineModal"
    v-show="engine.modalOpen"
    style="position: fixed; inset: 0; z-index: 10000; background: rgba(15, 23, 42, 0.5);"
    @click.self="closeEngineModal"
  >
    <div
      style="position: absolute; top: 50%; left: 50%; transform: translate(-50%, -50%); width: min(680px, 94vw); max-height: 88vh; overflow: auto; overscroll-behavior: contain; background: #fff; border-radius: 12px; box-shadow: 0 24px 64px rgba(0, 0, 0, 0.3); font-family: system-ui, 'Microsoft YaHei', sans-serif; color: #1f2937;"
    >
      <div style="display: flex; align-items: center; justify-content: space-between; padding: 15px 20px; border-bottom: 1px solid #e5e7eb;">
        <div style="font-size: 15px; font-weight: 700;">⚙️ 引擎设置</div>
        <button id="engCloseX" style="border: 0; background: transparent; font-size: 22px; line-height: 1; color: #9ca3af; cursor: pointer;" @click="closeEngineModal">&times;</button>
      </div>
      <div style="padding: 12px 20px 0; font-size: 12px; color: #6b7280; line-height: 1.6;">
        选择驱动仿真的后端引擎。切换会重建 3D 场景并让目标引擎开始运行；不同引擎的数据规模与能力不同。
      </div>

      <div id="engList" style="padding: 10px 20px 0;">
        <label v-for="e in engAll()" :key="e.id" :style="rowStyle(e.id)">
          <input
            type="radio"
            name="engPick"
            :value="e.id"
            :checked="e.id === engine.pickId"
            style="margin-top: 4px; cursor: pointer;"
            @change="pickEngine(e.id)"
          />
          <div style="flex: 1; min-width: 0;">
            <div style="font-size: 13px; font-weight: 600; color: #111827;">
              {{ e.name }}
              <span
                v-if="e.id === engine.activeId"
                style="display: inline-block; font-size: 10px; font-weight: 700; padding: 1px 6px; border-radius: 99px; background: #dcfce7; color: #15803d; margin-left: 6px;"
              >当前</span>
            </div>
            <div style="font-size: 11px; color: #94a3b8; margin-top: 2px; word-break: break-all;">
              {{ engAbsBase(e) }} · {{ e.note }}
            </div>
            <div v-if="e.tags && e.tags.length" style="margin-top: 4px;">
              <span
                v-for="t in e.tags"
                :key="t"
                style="display: inline-block; font-size: 10px; padding: 1px 6px; border-radius: 99px; background: #eef2ff; color: #4f46e5; margin-right: 4px;"
              >{{ t }}</span>
            </div>
            <div
              style="font-size: 11px; margin-top: 4px;"
              :style="{ color: stOf(e.id).fail ? '#dc2626' : '#64748b' }"
            >
              <span :style="{ color: stOf(e.id).dot }">●</span> {{ stOf(e.id).text }}
            </div>
          </div>
          <div style="display: flex; flex-direction: column; gap: 6px;">
            <button
              data-act="test"
              :data-id="e.id"
              style="padding: 3px 9px; border: 1px solid #cbd5e1; background: #fff; color: #475569; border-radius: 5px; cursor: pointer; font-size: 11px;"
              @click.stop.prevent="testEngine(e.id)"
            >测试</button>
            <button
              v-if="e.id.indexOf('custom-') === 0"
              data-act="del"
              :data-id="e.id"
              style="padding: 3px 9px; border: 1px solid #fecaca; background: #fff; color: #dc2626; border-radius: 5px; cursor: pointer; font-size: 11px;"
              @click.stop.prevent="deleteCustomEngine(e.id)"
            >删除</button>
          </div>
        </label>
      </div>

      <div style="margin: 14px 20px 0; padding-top: 12px; border-top: 1px solid #e5e7eb;">
        <div style="display: flex; align-items: center; justify-content: space-between;">
          <div style="font-size: 13px; font-weight: 500; color: #111827;">构件</div>
          <div style="font-size: 11px; color: #94a3b8;">跟随当前生效引擎</div>
        </div>
        <div id="engComponents" style="margin-top: 8px; font-size: 12px; color: #6b7280;">
          <span style="color: #94a3b8;">{{ engine.compNote }}</span>
        </div>
        <div style="display: flex; align-items: flex-start; gap: 10px; margin-top: 10px; flex-wrap: wrap;">
          <button
            id="engCompApply"
            disabled
            style="padding: 6px 14px; border: 0; border-radius: 6px; background: #0f766e; color: #fff; cursor: default; font-size: 12px; font-weight: 500; opacity: 0.45;"
          >应用构件设置</button>
          <button
            id="engCompHot"
            disabled
            aria-label="⚡ 立即生效（不清零）"
            title="只把标「热」的参数推给运行中的模块：不重建、不清零，下一步立即生效"
            style="padding: 6px 12px; border: 1px solid #99f6e4; border-radius: 6px; background: #f0fdfa; color: #0f766e; cursor: default; font-size: 12px; opacity: 0.45;"
          >⚡ 立即生效（不清零）</button>
          <span id="engCompMsg" style="flex: 1; min-width: 0; font-size: 12px; color: #6b7280; line-height: 1.5;"></span>
        </div>
      </div>

      <div style="padding: 10px 20px 0;">
        <button
          id="engAddToggle"
          style="padding: 6px 12px; border: 1px dashed #94a3b8; background: #fff; color: #475569; border-radius: 6px; cursor: pointer; font-size: 12px;"
          @click="toggleAdd"
        >＋ 添加自定义引擎</button>
      </div>

      <div
        id="engAddBox"
        :style="{ display: engine.addOpen ? 'block' : 'none', margin: '10px 20px 0', padding: '12px', border: '1px dashed #cbd5e1', borderRadius: '8px', background: '#f8fafc' }"
      >
        <input
          id="engNameInput"
          v-model="addName"
          placeholder="名称（可留空，自动命名）"
          style="width: 100%; box-sizing: border-box; padding: 7px 10px; border: 1px solid #cbd5e1; border-radius: 6px; font-size: 13px; margin-bottom: 8px;"
        />
        <input
          id="engUrlInput"
          ref="urlInput"
          v-model="addUrl"
          placeholder="引擎地址，如 http://localhost:8090"
          style="width: 100%; box-sizing: border-box; padding: 7px 10px; border: 1px solid #cbd5e1; border-radius: 6px; font-size: 13px;"
          @keydown.enter.prevent="submitAdd"
        />
        <div style="display: flex; align-items: center; gap: 10px; margin-top: 9px;">
          <button
            id="engTestAddBtn"
            :disabled="addTesting"
            style="padding: 6px 14px; border: 0; border-radius: 6px; background: #2563eb; color: #fff; cursor: pointer; font-size: 12px; font-weight: 600;"
            @click="submitAdd"
          >测试并添加</button>
          <span id="engAddMsg" :style="{ fontSize: '12px', color: engine.addMsgColor }">{{ engine.addMsg }}</span>
        </div>
        <div style="font-size: 11px; color: #94a3b8; margin-top: 7px; line-height: 1.6;">
          目标服务需提供 <code>/state</code> 接口，并允许跨域（响应头含 <code>Access-Control-Allow-Origin</code>）。
        </div>
      </div>

      <div style="display: flex; justify-content: flex-end; gap: 8px; padding: 16px 20px 18px;">
        <button id="engCancelBtn" style="padding: 7px 16px; border: 1px solid #d1d5db; background: #fff; border-radius: 6px; cursor: pointer; font-size: 13px;" @click="closeEngineModal">关闭</button>
        <button id="engApplyBtn" style="padding: 7px 16px; border: 0; border-radius: 6px; background: #2563eb; color: #fff; cursor: pointer; font-size: 13px; font-weight: 600;" @click="applyPickedEngine">切换到此引擎</button>
      </div>
    </div>
  </div>
</template>