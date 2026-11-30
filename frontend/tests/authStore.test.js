// 登录态 store 契约：权限判定、会话落盘、记住账号。
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'

vi.mock('../src/api/auth', () => ({
  TOKEN_KEY: 'ruilog_token',
  ACCOUNT_KEY: 'ruilog_account',
  login: vi.fn(),
  logout: vi.fn(),
  me: vi.fn(),
  changePassword: vi.fn(),
}))

import { useAuthStore } from '../src/stores/auth'

const ADMIN = { name: '管理员', roleKey: 'platform_admin', tenant: 'log-system', tenantName: '平台' }

describe('auth store', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    localStorage.clear()
  })

  it('has/hasAny 只认已下发的权限点', () => {
    const s = useAuthStore()
    s.permissions = ['monitor:view', 'search:view']
    expect(s.has('monitor', 'view')).toBe(true)
    expect(s.has('monitor')).toBe(true)
    expect(s.has('monitor', 'diagnose')).toBe(false)
    expect(s.hasAny('monitor', ['diagnose', 'view'])).toBe(true)
    expect(s.hasAny('alarms', ['update'])).toBe(false)
  })

  it('setSession 写入 token 到 localStorage 并解锁 isLoggedIn', () => {
    const s = useAuthStore()
    expect(s.isLoggedIn).toBe(false)
    s.setSession({ token: 'tk-1', user: ADMIN, permissions: ['monitor:view'] })
    expect(localStorage.getItem('ruilog_token')).toBe('tk-1')
    expect(s.isLoggedIn).toBe(true)
    expect(s.isPlatformAdmin).toBe(true)
    expect(s.displayName).toBe('管理员')
  })

  it('普通租户角色不算平台管理员', () => {
    const s = useAuthStore()
    s.setSession({ token: 'tk-2', user: { name: '值班', roleKey: 'ops_duty', tenant: 'i6000' }, permissions: [] })
    expect(s.isPlatformAdmin).toBe(false)
    expect(s.tenant).toBe('i6000')
  })

  it('setSession 没有 token 时不得污染上次的登录态', () => {
    const s = useAuthStore()
    s.setSession({ token: 'tk-3', user: ADMIN })
    localStorage.setItem('ruilog_token', 'tk-3')
    s.setSession({ token: '', user: null })
    expect(s.token).toBe('')
    expect(s.user).toBe(null)
  })

  it('登录成功后按「记住账号」写入或清除账号缓存', async () => {
    const { login } = await import('../src/api/auth')
    login.mockResolvedValue({ token: 'tk-4', user: ADMIN, permissions: [] })
    const s = useAuthStore()

    await s.login({ account: 'admin', password: 'Admin@123', remember: true })
    expect(localStorage.getItem('ruilog_account')).toBe('admin')

    await s.login({ account: 'admin', password: 'Admin@123', remember: false })
    expect(localStorage.getItem('ruilog_account')).toBe(null)
  })

  it('登录失败不落盘、不改变登录态', async () => {
    const { login } = await import('../src/api/auth')
    login.mockRejectedValue(new Error('401'))
    const s = useAuthStore()
    await expect(s.login({ account: 'admin', password: 'bad' })).rejects.toThrow('401')
    expect(s.isLoggedIn).toBe(false)
    expect(localStorage.getItem('ruilog_token')).toBe(null)
  })
})
