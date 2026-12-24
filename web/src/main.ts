import { createApp } from 'vue'
import App from './App.vue'
import './styles/tokens.css'
import './styles/base.css'
import { MasonDose } from './core/doseProbe'

// 迁移期让剂量块进产物（正式页切换在 V3-4；届时 DoseMathTest 从新产物截取 /*! MASON_DOSE_BEGIN ... */ 块）
;(globalThis as unknown as { MasonDose?: typeof MasonDose }).MasonDose = MasonDose

createApp(App).mount('#app')