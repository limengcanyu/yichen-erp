import { defineStore } from 'pinia'
import { ref } from 'vue'

export interface ThemeOption {
  id: string
  name: string
  color: string      // 色卡展示用的主色
  dark?: boolean     // 是否暗色主题
}

export interface PrefOption {
  id: string
  name: string
  desc: string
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

/** 密度：影响表格行高、卡片内边距、筛选条间距（tokens.css 的 --d-* 令牌） */
export const DENSITY_OPTIONS: PrefOption[] = [
  { id: 'compact',  name: '紧凑', desc: '一屏多看四行' },
  { id: 'standard', name: '标准', desc: '默认节奏' },
  { id: 'loose',    name: '宽松', desc: '留白优先' }
]

/** 圆角：只缩放 --radius-* 刻度，不改结构 */
export const RADIUS_OPTIONS: PrefOption[] = [
  { id: 'sharp',    name: '硬朗', desc: '小圆角' },
  { id: 'standard', name: '标准', desc: '默认' },
  { id: 'round',    name: '圆润', desc: '大圆角' }
]

const THEME_KEY = 'erp-theme'
const DENSITY_KEY = 'erp-density'
const RADIUS_KEY = 'erp-radius'

const DEFAULT_THEME = 'forest'
const DEFAULT_DENSITY = 'standard'
const DEFAULT_RADIUS = 'standard'

export const useThemeStore = defineStore('theme', () => {
  const current = ref(localStorage.getItem(THEME_KEY) || DEFAULT_THEME)
  const density = ref(localStorage.getItem(DENSITY_KEY) || DEFAULT_DENSITY)
  const radius = ref(localStorage.getItem(RADIUS_KEY) || DEFAULT_RADIUS)

  const pick = (opts: { id: string }[], id: string, fallback: string) =>
    opts.some(o => o.id === id) ? id : fallback

  /** 应用主题：写入 html[data-theme] 并持久化 */
  function apply(id: string) {
    current.value = pick(THEME_OPTIONS, id, DEFAULT_THEME)
    document.documentElement.setAttribute('data-theme', current.value)
    localStorage.setItem(THEME_KEY, current.value)
  }

  /** 应用密度：写入 html[data-density]，standard 时移除属性以走 :root 默认 */
  function applyDensity(id: string) {
    density.value = pick(DENSITY_OPTIONS, id, DEFAULT_DENSITY)
    document.documentElement.setAttribute('data-density', density.value)
    localStorage.setItem(DENSITY_KEY, density.value)
  }

  /** 应用圆角：写入 html[data-radius] */
  function applyRadius(id: string) {
    radius.value = pick(RADIUS_OPTIONS, id, DEFAULT_RADIUS)
    document.documentElement.setAttribute('data-radius', radius.value)
    localStorage.setItem(RADIUS_KEY, radius.value)
  }

  /** 恢复默认：配色回到墨绿，密度与圆角回到标准 */
  function reset() {
    apply(DEFAULT_THEME)
    applyDensity(DEFAULT_DENSITY)
    applyRadius(DEFAULT_RADIUS)
  }

  /** 启动时恢复已保存的偏好（无需 user 登录） */
  function init() {
    apply(current.value)
    applyDensity(density.value)
    applyRadius(radius.value)
  }

  return {
    current, density, radius,
    apply, applyDensity, applyRadius, reset, init,
    options: THEME_OPTIONS,
    densityOptions: DENSITY_OPTIONS,
    radiusOptions: RADIUS_OPTIONS
  }
})
