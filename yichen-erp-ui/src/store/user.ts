import { defineStore } from 'pinia'
import { ref } from 'vue'
import request from '@/api/request'
import { useThemeStore } from '@/store/theme'

export const useUserStore = defineStore('user', () => {
  const token = ref(localStorage.getItem('token') || '')
  const userId = ref(localStorage.getItem('userId') || '')
  const realName = ref(localStorage.getItem('realName') || '')
  const permissionCodes = ref<string[]>(
    JSON.parse(localStorage.getItem('permissionCodes') || '[]')
  )

  function setLogin(data: { token: string; userId?: number | string; realName: string }) {
    token.value = data.token
    realName.value = data.realName
    userId.value = data.userId == null ? '' : String(data.userId)
    localStorage.setItem('token', data.token)
    localStorage.setItem('realName', data.realName)
    localStorage.setItem('userId', userId.value)
    // 登录后立即拉取权限码（动态菜单用）
    fetchMe()
  }

  async function fetchMe() {
    try {
      const me = await request.get('/v1/auth/me') as any
      permissionCodes.value = me.permissionCodes || []
      localStorage.setItem('permissionCodes', JSON.stringify(permissionCodes.value))
      if (me.userId != null) {
        userId.value = String(me.userId)
        localStorage.setItem('userId', userId.value)
      }
      // 账号级界面偏好优先于本机缓存，实现「换电脑跟着走」
      useThemeStore().applyAccount(me.prefs)
    } catch {
      // /me 失败时保留原值
    }
  }

  function hasPermission(code?: string) {
    if (!code) return true
    return permissionCodes.value.includes(code)
  }

  function logout() {
    token.value = ''
    userId.value = ''
    realName.value = ''
    permissionCodes.value = []
    localStorage.removeItem('token')
    localStorage.removeItem('userId')
    localStorage.removeItem('realName')
    localStorage.removeItem('permissionCodes')
  }

  return { token, userId, realName, permissionCodes, setLogin, fetchMe, hasPermission, logout }
})
