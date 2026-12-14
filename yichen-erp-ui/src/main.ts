import { createApp } from 'vue'
import { createPinia } from 'pinia'
import ElementPlus from 'element-plus'
import 'element-plus/dist/index.css'
import './styles/tokens.css'
import './styles/theme.css'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import App from './App.vue'
import router from './router'
import { useThemeStore } from './store/theme'
import TableSkeleton from './components/TableSkeleton.vue'

const app = createApp(App)
app.use(createPinia())
app.use(router)
app.use(ElementPlus, { locale: zhCn })
// 纯展示型叶子组件，全局注册省掉 17 个列表页的重复 import
app.component('TableSkeleton', TableSkeleton)
// 挂载前恢复用户主题，避免首屏闪烁
useThemeStore().init()
app.mount('#app')
