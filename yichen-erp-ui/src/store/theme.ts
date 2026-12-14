import { defineStore } from 'pinia'
import { ref } from 'vue'

export interface ThemeOption {
  id: string
  name: string
  color: string      // 色卡展示用的主色
  dark?: boolean     // 是否暗色主题
}

/** 预置主题清单（与 tokens.css 的 [data-theme] 一一对应） */
export const THEME_OPTIONS: ThemeOption[] = [
  { id: 'forest', name: '沉稳墨绿', color: '#2d7d5a' },
  { id: 'indigo', name: '专业靛蓝', color: '#4f63d2' },
  { id: 'teal',   name: '青碧科技', color: '#0e9f83' },
  { id: 'amber',  name: '暖橙活力', color: '#e07b1a' },
  { id: 'violet', name: '紫罗兰',   color: '#7c5cd6' },
  { id: 'wine',   name: '酒红',     color: '#b84558' },
  { id: 'cyan',   name: '靛青',     color: '#1589ab' },
  { id: 'dark',   name: '暗黑',     color: '#1c231e', dark: true }
]

const STORAGE_KEY = 'erp-theme'
const DEFAULT_THEME = 'forest'

export const useThemeStore = defineStore('theme', () => {
  const current = ref(localStorage.getItem(STORAGE_KEY) || DEFAULT_THEME)

  /** 应用主题：写入 html[data-theme] 并持久化 */
  function apply(id: string) {
    const valid = THEME_OPTIONS.some(t => t.id === id)
    const themeId = valid ? id : DEFAULT_THEME
    current.value = themeId
    document.documentElement.setAttribute('data-theme', themeId)
    localStorage.setItem(STORAGE_KEY, themeId)
  }

  /** 启动时恢复已保存的主题（无需 user 登录） */
  function init() {
    apply(current.value)
  }

  return { current, apply, init, options: THEME_OPTIONS }
})
