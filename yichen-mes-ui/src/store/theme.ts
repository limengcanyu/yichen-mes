import { defineStore } from 'pinia'
import { ref } from 'vue'

export interface ThemeOption {
  id: string
  name: string
  color: string
  dark?: boolean
}

export interface PrefOption {
  id: string
  name: string
  desc: string
}

/** 预置主题清单（与 styles/tokens.css 的 [data-theme] 一一对应） */
export const THEME_OPTIONS: ThemeOption[] = [
  { id: 'forest', name: '沉稳墨绿', color: '#2d7d5a' },
  { id: 'indigo', name: '专业靛蓝', color: '#4f63d2' },
  { id: 'teal', name: '青碧科技', color: '#0e9f83' },
  { id: 'amber', name: '暖橙活力', color: '#e07b1a' },
  { id: 'violet', name: '紫罗兰', color: '#7c5cd6' },
  { id: 'wine', name: '酒红', color: '#b84558' },
  { id: 'cyan', name: '靛青', color: '#1589ab' },
  { id: 'dark', name: '暗黑', color: '#1c231e', dark: true }
]

/** 密度：影响表格行高、卡片内边距、筛选条间距（tokens.css 的 --d-* 令牌） */
export const DENSITY_OPTIONS: PrefOption[] = [
  { id: 'compact', name: '紧凑', desc: '一屏多看几行' },
  { id: 'standard', name: '标准', desc: '默认节奏' },
  { id: 'loose', name: '宽松', desc: '留白优先' }
]

/** 圆角：只缩放 --radius-* 刻度，不改结构 */
export const RADIUS_OPTIONS: PrefOption[] = [
  { id: 'sharp', name: '硬朗', desc: '小圆角' },
  { id: 'standard', name: '标准', desc: '默认' },
  { id: 'round', name: '圆润', desc: '大圆角' }
]

const THEME_KEY = 'mes-theme'
const DENSITY_KEY = 'mes-density'
const RADIUS_KEY = 'mes-radius'

const DEFAULT_THEME = 'forest'
const DEFAULT_DENSITY = 'standard'
const DEFAULT_RADIUS = 'standard'

/**
 * MES 偏好仅保存在本机浏览器（MES 暂无账号偏好接口）。
 * 与 ERP 的 erp-* key 隔离，两套系统在同一台机器上互不影响。
 */
export const useThemeStore = defineStore('mes-theme', () => {
  const current = ref(localStorage.getItem(THEME_KEY) || DEFAULT_THEME)
  const density = ref(localStorage.getItem(DENSITY_KEY) || DEFAULT_DENSITY)
  const radius = ref(localStorage.getItem(RADIUS_KEY) || DEFAULT_RADIUS)

  const pick = (opts: { id: string }[], id: string, fallback: string) =>
    opts.some(o => o.id === id) ? id : fallback

  function apply(id: string) {
    current.value = pick(THEME_OPTIONS, id, DEFAULT_THEME)
    document.documentElement.setAttribute('data-theme', current.value)
    localStorage.setItem(THEME_KEY, current.value)
  }

  function applyDensity(id: string) {
    density.value = pick(DENSITY_OPTIONS, id, DEFAULT_DENSITY)
    document.documentElement.setAttribute('data-density', density.value)
    localStorage.setItem(DENSITY_KEY, density.value)
  }

  function applyRadius(id: string) {
    radius.value = pick(RADIUS_OPTIONS, id, DEFAULT_RADIUS)
    document.documentElement.setAttribute('data-radius', radius.value)
    localStorage.setItem(RADIUS_KEY, radius.value)
  }

  function reset() {
    apply(DEFAULT_THEME)
    applyDensity(DEFAULT_DENSITY)
    applyRadius(DEFAULT_RADIUS)
  }

  /** 启动时恢复已保存的偏好（无需登录） */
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
