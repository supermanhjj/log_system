import axios from 'axios'
import { attachAuth, currentTenant } from './http'
import { TOKEN_KEY } from './auth'

// search-service（nginx 路由 /api/search/ → search-service:8000/）
const client = axios.create({ baseURL: '/api/search', timeout: 20000 })

// Token + 当前租户：租户由服务端从登录态强制解析，越权由后端 403（前端只传意图）
client.interceptors.request.use(attachAuth)

export async function searchQuery(payload) {
  const { data } = await client.post('/query', payload)
  return data
}

// 关闭游标对应的 PIT：页面卸载时用 keepalive，避免路由切换/关页后请求被中断。
export function closeSearchCursor(cursor, tenant) {
  if (!cursor) return Promise.resolve()
  const token = localStorage.getItem(TOKEN_KEY) || ''
  return fetch('/api/search/cursor/close', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
    body: JSON.stringify({ cursor, tenant: tenant || currentTenant() }),
    keepalive: true,
  }).catch(() => {})
}

export async function searchHistogram(payload) {
  const { data } = await client.post('/histogram', payload)
  return data
}

export async function searchPql(payload) {
  const { data } = await client.post('/pql', payload)
  return data
}

export async function searchContext(payload) {
  const { data } = await client.post('/context', payload)
  return data
}

// ---- 异步日志导出任务 ----
export async function searchExportOptions() {
  const { data } = await client.get('/export-tasks/options')
  return data
}

export async function createSearchExport(payload) {
  const { data } = await client.post('/export-tasks', payload)
  return data
}

export async function listSearchExports(params) {
  const { data } = await client.get('/export-tasks', { params })
  return data
}

export async function getSearchExport(taskId) {
  const { data } = await client.get(`/export-tasks/${encodeURIComponent(taskId)}`)
  return data
}

export async function cancelSearchExport(taskId) {
  const { data } = await client.post(`/export-tasks/${encodeURIComponent(taskId)}/cancel`)
  return data
}

export async function downloadSearchExport(taskId) {
  return client.get(`/export-tasks/${encodeURIComponent(taskId)}/download`, {
    responseType: 'blob',
    timeout: 120000,
  })
}
