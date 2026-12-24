<script setup lang="ts">
import { computed, nextTick, ref } from 'vue'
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
import {
  comp,
  applyComponents,
  applyHot,
  hotKeys,
  onAgentsChanged,
  optionBool,
  optionLayers,
  optionStr,
  setOptionBool,
  setOptionStr,
  specsForModule,
  toggleOptionLayer,
  type AgentOptionSpec,
  type CompOptionItem
} from '@/stores/components'

const addName = ref('')
const addUrl = ref('')
const urlInput = ref<HTMLInputElement | null>(null)
const addTesting = ref(false)

// 供模板显示（模板内直接调用）
void openEngineModal

/** 构件清单可操作：已载入且引擎支持 /components */
const compReady = computed(() => comp.loaded && !!comp.state && !!comp.state.ok)
const compOpts = computed(() => (comp.state && comp.state.ok && comp.state.options) || {})
const compCur = computed(() => (comp.state && comp.state.current) || {})
const compFacilities = computed(() => compCur.value.facilities || [])
const compSpecs = computed(() => {
  // 依赖 comp.agents 切换：specsForModule() 读响应式 comp.agents / comp.state
  void comp.agents
  return specsForModule()
})
const hotList = computed(() => {
  void comp.state
  return hotKeys().map((k) => k.split('.').pop() + '=' + (comp.state!.agentOptionsHot || {})[k])
})

/** 下拉选项文案：label 优先，否则 id + 版本 + 依赖；带 description 时以 · 连接（同旧页 engCompSelect） */
function optText(o: CompOptionItem): string {
  const ver = o.version ? ' @' + o.version : ''
  const req = o.requires && o.requires.length ? '（依赖 ' + o.requires.join(', ') + '）' : ''
  return (o.label || o.id + ver + req) + (o.description ? ' · ' + o.description : '')
}

/** 模块选项的范围/单位内联提示（旧页 subParts：min–max · unit） */
function optSub(o: AgentOptionSpec): string {
  const parts: string[] = []
  if (o.min != null && o.min !== '' && o.max != null && o.max !== '') parts.push(o.min + '–' + o.max)
  if (o.unit) parts.push(o.unit)
  return parts.join(' · ')
}

function onBool(key: string, ev: Event): void {
  setOptionBool(key, (ev.target as HTMLInputElement).checked)
}

function onStr(key: string, ev: Event): void {
  setOptionStr(key, (ev.target as HTMLInputElement | HTMLSelectElement).value)
}

function onLayer(key: string, value: string, ev: Event): void {
  toggleOptionLayer(key, value, (ev.target as HTMLInputElement).checked)
}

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
          <!-- 载入中 -->
          <span v-if="!comp.loaded" style="color: #94a3b8;">载入中…</span>
          <!-- 引擎不支持 / 连不上 -->
          <div
            v-else-if="comp.state && !comp.state.ok"
            style="color: #92400e; background: #fffbeb; border: 1px solid #fde68a; border-radius: 6px; padding: 8px 10px; line-height: 1.6;"
          >
            {{ comp.state.error || '该引擎不支持构件清单' }}
          </div>
          <template v-else-if="comp.state">
            <!-- 智能体 / 火焰 / 烟气 下拉 -->
            <label
              v-if="compOpts.agents && compOpts.agents.length"
              style="display: flex; align-items: center; gap: 8px; margin-bottom: 6px;"
            >
              <span style="width: 56px; flex: none; color: #374151;">智能体</span>
              <select
                id="engCompAgents"
                v-model="comp.agents"
                style="flex: 1; min-width: 0; padding: 4px 6px; border: 1px solid #cbd5e1; border-radius: 5px; font-size: 12px; background: #fff;"
                @change="onAgentsChanged()"
              >
                <option v-for="o in compOpts.agents" :key="o.id" :value="o.id">{{ optText(o) }}</option>
              </select>
            </label>

            <!-- 智能体模块的可调参数（/components.options.agentOptions，由模块 optionSpecs 自述，前端不硬编码参数名） -->
            <div
              v-if="compSpecs.length"
              id="engAgentOpts"
              style="margin: 5px 0 0; border: 1px solid #e2e8f0; border-radius: 8px; overflow: hidden;"
            >
              <div
                style="display: flex; align-items: center; justify-content: space-between; gap: 8px; padding: 7px 10px; background: linear-gradient(#f8fafc, #f1f5f9); border-bottom: 1px solid #e2e8f0;"
              >
                <span style="color: #334155; font-weight: 600;">模型选项</span>
                <span style="color: #94a3b8; font-size: 11px;">改完点「应用构件」重建生效</span>
              </div>
              <template v-for="(o, i) in compSpecs" :key="o.key">
                <!-- boolean：勾选 -->
                <label
                  v-if="o.type === 'boolean'"
                  :title="o.help || undefined"
                  :style="{
                    display: 'flex',
                    alignItems: 'center',
                    justifyContent: 'space-between',
                    gap: '10px',
                    padding: '7px 10px',
                    background: '#fff',
                    cursor: 'pointer',
                    borderTop: i ? '1px solid #f1f5f9' : 'none'
                  }"
                >
                  <span style="color: #334155; line-height: 1.35;">{{ o.label
                    }}<span
                      v-if="o.hot"
                      title="运行中可改，点「立即生效」不用重建"
                      style="margin-left: 6px; font-size: 10px; color: #0f766e; background: #f0fdfa; border: 1px solid #99f6e4; border-radius: 3px; padding: 0 3px; vertical-align: 1px;"
                      >热</span
                    ></span
                  >
                  <input
                    type="checkbox"
                    :data-agentopt="o.key"
                    data-agentopt-type="boolean"
                    :aria-label="o.label"
                    :checked="optionBool(o)"
                    style="width: 16px; height: 16px; flex: none; accent-color: #0d9488; cursor: pointer;"
                    @change="onBool(o.key, $event)"
                  />
                </label>

                <!-- layer：多选零件组合，一个 key 一组复选框，勾几个就是几个 -->
                <div
                  v-else-if="o.type === 'layer'"
                  :title="o.help || undefined"
                  :style="{
                    padding: '7px 10px',
                    background: '#fff',
                    borderTop: i ? '1px solid #f1f5f9' : 'none'
                  }"
                >
                  <div style="color: #334155; margin-bottom: 5px;">
                    {{ o.label
                    }}<span
                      v-if="o.hot"
                      title="运行中可改，点「立即生效」不用重建"
                      style="margin-left: 6px; font-size: 10px; color: #0f766e; background: #f0fdfa; border: 1px solid #99f6e4; border-radius: 3px; padding: 0 3px; vertical-align: 1px;"
                      >热</span
                    >
                  </div>
                  <div style="display: flex; flex-wrap: wrap;">
                    <label
                      v-for="(v, k) in o.values || []"
                      :key="v"
                      style="display: inline-flex; align-items: center; gap: 4px; margin: 0 12px 3px 0; font-size: 12px; color: #334155; cursor: pointer;"
                    >
                      <input
                        type="checkbox"
                        :data-agentopt="o.key"
                        data-agentopt-type="layer"
                        :value="v"
                        :aria-label="(o.valueLabels && o.valueLabels[k]) || v"
                        :checked="optionLayers(o).indexOf(v) >= 0"
                        style="width: 14px; height: 14px; accent-color: #0d9488; cursor: pointer;"
                        @change="onLayer(o.key, v, $event)"
                      />{{ (o.valueLabels && o.valueLabels[k]) || v }}</label
                    >
                  </div>
                </div>

                <!-- enum：下拉；int / float：数字输入（min/max 约束） -->
                <div
                  v-else
                  :title="o.help || undefined"
                  :style="{
                    display: 'flex',
                    alignItems: 'center',
                    justifyContent: 'space-between',
                    gap: '10px',
                    padding: '6px 10px',
                    background: '#fff',
                    borderTop: i ? '1px solid #f1f5f9' : 'none'
                  }"
                >
                  <div style="min-width: 0; color: #334155; line-height: 1.35;">
                    {{ o.label
                    }}<span
                      v-if="optSub(o)"
                      style="color: #94a3b8; font-size: 11px; font-weight: 400; margin-left: 6px;"
                      >{{ optSub(o) }}</span
                    ><span
                      v-if="o.hot"
                      title="运行中可改，点「立即生效」不用重建"
                      style="margin-left: 6px; font-size: 10px; color: #0f766e; background: #f0fdfa; border: 1px solid #99f6e4; border-radius: 3px; padding: 0 3px; vertical-align: 1px;"
                      >热</span
                    >
                  </div>
                  <div style="flex: none; display: flex; align-items: center; gap: 5px;">
                    <select
                      v-if="o.type === 'enum'"
                      :data-agentopt="o.key"
                      data-agentopt-type="enum"
                      :aria-label="o.label"
                      :value="optionStr(o)"
                      style="padding: 2px 6px; border: 1px solid #cbd5e1; border-radius: 6px; background: #fff; font-size: 12px; color: #0f172a;"
                      @change="onStr(o.key, $event)"
                    >
                      <option v-for="v in o.values || []" :key="v" :value="v">{{ v }}</option>
                    </select>
                    <input
                      v-else
                      type="number"
                      :step="o.type === 'int' ? '1' : 'any'"
                      :min="o.min != null && o.min !== '' ? o.min : undefined"
                      :max="o.max != null && o.max !== '' ? o.max : undefined"
                      :data-agentopt="o.key"
                      :data-agentopt-type="o.type"
                      :aria-label="o.label"
                      :value="optionStr(o)"
                      style="width: 76px; padding: 2px 6px; border: 1px solid #cbd5e1; border-radius: 6px; text-align: right; font-size: 12px; font-variant-numeric: tabular-nums;"
                      @input="onStr(o.key, $event)"
                    />
                  </div>
                </div>
              </template>
            </div>

            <!-- 运行期覆盖（未重建） -->
            <div v-if="hotList.length" style="margin: 4px 0 0; font-size: 11px; color: #0f766e;">
              运行期覆盖（未重建）：{{ hotList.join(' · ') }}
            </div>

            <label
              v-if="compOpts.fire && compOpts.fire.length"
              style="display: flex; align-items: center; gap: 8px; margin-top: 6px; margin-bottom: 6px;"
            >
              <span style="width: 56px; flex: none; color: #374151;">火焰</span>
              <select
                id="engCompFire"
                v-model="comp.fire"
                style="flex: 1; min-width: 0; padding: 4px 6px; border: 1px solid #cbd5e1; border-radius: 5px; font-size: 12px; background: #fff;"
              >
                <option v-for="o in compOpts.fire" :key="o.id" :value="o.id">{{ optText(o) }}</option>
              </select>
            </label>
            <label
              v-if="compOpts.smoke && compOpts.smoke.length"
              style="display: flex; align-items: center; gap: 8px; margin-bottom: 6px;"
            >
              <span style="width: 56px; flex: none; color: #374151;">烟气</span>
              <select
                id="engCompSmoke"
                v-model="comp.smoke"
                style="flex: 1; min-width: 0; padding: 4px 6px; border: 1px solid #cbd5e1; border-radius: 5px; font-size: 12px; background: #fff;"
              >
                <option v-for="o in compOpts.smoke" :key="o.id" :value="o.id">{{ optText(o) }}</option>
              </select>
            </label>

            <!-- 阶段 2/3：环境构件与 fire/smoke/agents 并列；渲染器是纯前端视图，选择保存在浏览器 -->
            <div
              v-if="compOpts.environment && compOpts.environment.length"
              style="margin-top: 10px; padding-top: 9px; border-top: 1px dashed #e2e8f0;"
            >
              <div style="color: #0f766e; font-weight: 600; margin-bottom: 6px;">
                环境构件<span style="color: #94a3b8; font-size: 11px; font-weight: 400;"> · 只读视图，切换不清零仿真</span>
              </div>
              <label style="display: flex; align-items: center; gap: 8px; margin-bottom: 6px;">
                <span style="width: 56px; flex: none; color: #374151;">环境</span>
                <select
                  id="engCompEnv"
                  v-model="comp.env"
                  style="flex: 1; min-width: 0; padding: 4px 6px; border: 1px solid #cbd5e1; border-radius: 5px; font-size: 12px; background: #fff;"
                >
                  <option v-for="o in compOpts.environment" :key="o.id" :value="o.id">{{ optText(o) }}</option>
                </select>
              </label>
              <label style="display: flex; align-items: center; gap: 8px; margin-bottom: 6px;">
                <span style="width: 56px; flex: none; color: #374151;">渲染器</span>
                <select
                  id="engCompEnvRenderer"
                  v-model="comp.envRenderer"
                  style="flex: 1; min-width: 0; padding: 4px 6px; border: 1px solid #cbd5e1; border-radius: 5px; font-size: 12px; background: #fff;"
                >
                  <option v-for="o in compOpts.environmentRenderers || []" :key="o.id" :value="o.id">
                    {{ optText(o) }}
                  </option>
                </select>
              </label>
              <div
                id="engEnvInfo"
                style="margin: 2px 0 0 64px; font-size: 11px; color: #64748b; line-height: 1.6;"
              >
                当前环境 {{ compCur.environment || '自动' }} · 渲染器 {{ comp.envRenderer
                }}<br /><span style="color: #94a3b8;">{{ comp.state.selection || '' }}</span>
              </div>
            </div>

            <!-- 设施：只读展示。一个设施需要位置/量级/触发时刻，真正的实例来自场景 JSON -->
            <div v-if="compOpts.facilities" style="margin-top: 8px;">
              <div style="color: #374151; margin-bottom: 4px;">
                设施 <span style="color: #94a3b8; font-size: 11px;">（只读：由场景 JSON 定义）</span>
              </div>
              <div style="line-height: 1.9;">
                <template v-if="compFacilities.length">
                  <label
                    v-for="f in compFacilities"
                    :key="f.type + ':' + f.facilityId"
                    style="display: inline-flex; align-items: center; gap: 4px; margin: 0 10px 4px 0; color: #94a3b8;"
                  >
                    <input type="checkbox" checked disabled style="accent-color: #94a3b8;" />{{ f.type }} ·
                    {{ f.facilityId }}</label
                  >
                </template>
                <span v-else style="color: #94a3b8;">本场景未配置设施</span>
              </div>
            </div>

            <div style="margin-top: 8px; font-size: 11px; color: #94a3b8; line-height: 1.6;">
              烟火/智能体切换会重建仿真、状态清零；环境构件只换视图，事务失败（MOD-001/ENV-001）会保留原配置。
            </div>
          </template>
        </div>
        <div style="display: flex; align-items: flex-start; gap: 10px; margin-top: 10px; flex-wrap: wrap;">
          <button
            id="engCompApply"
            :disabled="!compReady"
            :style="{
              padding: '6px 14px',
              border: 0,
              borderRadius: '6px',
              background: '#0f766e',
              color: '#fff',
              cursor: compReady ? 'pointer' : 'default',
              fontSize: '12px',
              fontWeight: 500,
              opacity: compReady ? 1 : 0.45
            }"
            @click="applyComponents()"
          >
            应用构件设置
          </button>
          <button
            id="engCompHot"
            :disabled="!compReady"
            aria-label="⚡ 立即生效（不清零）"
            title="只把标「热」的参数推给运行中的模块：不重建、不清零，下一步立即生效"
            :style="{
              padding: '6px 12px',
              border: '1px solid #99f6e4',
              borderRadius: '6px',
              background: '#f0fdfa',
              color: '#0f766e',
              cursor: compReady ? 'pointer' : 'default',
              fontSize: '12px',
              opacity: compReady ? 1 : 0.45
            }"
            @click="applyHot()"
          >
            ⚡ 立即生效（不清零）
          </button>
          <span
            id="engCompMsg"
            :style="{ flex: 1, minWidth: 0, fontSize: '12px', color: comp.msgColor, lineHeight: 1.5 }"
            >{{ comp.msg }}</span
          >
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