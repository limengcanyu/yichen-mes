import { defineStore } from 'pinia'
import { ref } from 'vue'
import { getMe } from '@/api/auth'

export const useUserStore = defineStore('user', () => {
  const token = ref(localStorage.getItem('token') || '')
  const realName = ref(localStorage.getItem('realName') || '')
  const permissionCodes = ref<string[]>(
    JSON.parse(localStorage.getItem('permissionCodes') || '[]')
  )

  function setLogin(data: { token: string; realName: string }) {
    token.value = data.token
    realName.value = data.realName
    localStorage.setItem('token', data.token)
    localStorage.setItem('realName', data.realName)
    return fetchMe()
  }

  async function fetchMe() {
    try {
      const me = await getMe() as any
      permissionCodes.value = me.permissionCodes || []
      localStorage.setItem('permissionCodes', JSON.stringify(permissionCodes.value))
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
    realName.value = ''
    permissionCodes.value = []
    localStorage.removeItem('token')
    localStorage.removeItem('realName')
    localStorage.removeItem('permissionCodes')
  }

  return { token, realName, permissionCodes, setLogin, fetchMe, hasPermission, logout }
})
