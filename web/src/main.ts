import { createApp } from 'vue'
import App from './App.vue'
import './styles/tokens.css'
import './styles/base.css'
import { MasonDose } from './core/MasonDose'
import { doseDebug } from './stores/dose'
import { planDebug } from './stores/plan'
import { mapModalDebug } from './stores/mapModal'

// 迁移期让剂量块进产物并挂到全局（正式页切换在 V3-4；届时 DoseMathTest 从新产物截取 /*! MASON_DOSE_BEGIN ... */ 块）
;(globalThis as unknown as { MasonDose?: typeof MasonDose; __doseDebug?: typeof doseDebug }).MasonDose = MasonDose
// 调试出口：headless 验证时读采样与分叉点（只读，等价旧页 window.__doseDebug）
;(window as unknown as { __doseDebug?: typeof doseDebug }).__doseDebug = doseDebug
// 平面图快照（只读：楼层列表/当前层/缩放/楼层信息条）
;(window as unknown as { __planDebug?: typeof planDebug }).__planDebug = planDebug
// 地图弹窗快照（只读：开关/地图列表/模块/对照与矩阵状态/编辑器绘制模式）
;(window as unknown as { __mapModalDebug?: typeof mapModalDebug }).__mapModalDebug = mapModalDebug

createApp(App).mount('#app')