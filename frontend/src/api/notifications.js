// 站内通知：顶栏铃铛的未读数、列表与已读
// 全部走 alarm-service，用户身份由后端从 JWT 解析，前端不传 user_id
import axios from 'axios'
import { attachAuth } from './http'

const client = axios.create({ baseURL: '/api/alarms', timeout: 15000 })
client.interceptors.request.use(attachAuth)

export async function listNotifications({ unread = false, limit = 20 } = {}) {
  const { data } = await client.get('/notifications', { params: { unread, limit } })
  return data
}

export async function unreadCount() {
  const { data } = await client.get('/notifications/unread-count')
  return Number(data?.unread || 0)
}

export async function markRead(ids) {
  const { data } = await client.post('/notifications/read', { ids })
  return data
}

export async function markAllRead() {
  const { data } = await client.post('/notifications/read-all')
  return data
}
