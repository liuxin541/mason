import { createApp } from 'vue'
import App from './App.vue'
import './styles/tokens.css'
import './styles/base.css'
import { MasonDose } from './core/MasonDose'
import { doseDebug } from './stores/dose'

// 迁移期让剂量块进产物并挂到全局（正式页切换在 V3-4；届时 DoseMathTest 从新产物截取 /*! MASON_DOSE_BEGIN ... */ 块）
;(globalThis as unknown as { MasonDose?: typeof MasonDose; __doseDebug?: typeof doseDebug }).MasonDose = MasonDose
// 调试出口：headless 验证时读采样与分叉点（只读，等价旧页 window.__doseDebug）
;(window as unknown as { __doseDebug?: typeof doseDebug }).__doseDebug = doseDebug

createApp(App).mount('#app')