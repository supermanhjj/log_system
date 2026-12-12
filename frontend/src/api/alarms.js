// alarm-service（nginx 路由 /api/alarms/ → alarm-service:8000/）
//
// 告警中心全部数据均来自真实后端：
//  - 告警规则：PostgreSQL 持久化（CRUD + 启用开关）
//  - 告警事件：日志规则事件 + 平台自监测事件，统一由后端合并返回，前端按 eventType 分型展示
import axios from 'axios'
import { attachAuth, currentTenant } from './http'

const client = axios.create({ baseURL: '/api/alarms', timeout: 30000 })

// Token + 当前租户：告警规则/事件均为租户级资产，租户由后端从登录态强制解析
client.interceptors.request.use(attachAuth)

// 真实业务数据源（与日志采集端 SOURCES 对齐），供「关联数据源」下拉
export const REAL_SOURCES = [
  'order-service',
  'user-service',
  'payment-gateway',
  'inventory-svc',
  'api-gateway',
]

export const LEVELS = ['严重', '警告', '提示']
export const STATUS_OPTIONS = ['告警中', '已恢复', '维护中']
export const EVENT_TYPES = [
  { value: '', label: '全部类型' },
  { value: 'log_rule', label: '日志告警' },
  { value: 'platform_health', label: '平台告警' },
]
export function eventTypeLabel(type) {
  if (type === 'platform_health') return '平台告警'
  if (type === 'log_rule') return '日志告警'
  return '—'
}
export const NOTIFY_OPTIONS = [
  { value: 'sms', label: '短信' },
  { value: 'email', label: '邮件' },
  { value: 'webhook', label: 'Webhook' },
]

// 由规则结构化字段生成「判定条件」可读文案，避免后端拼接、保持前后端一致
export function conditionText(r) {
  const parts = []
  if (r.matchLogClass) parts.push(`类型:${r.matchLogClass}`)
  if (r.matchSourceType) parts.push(`来源:${r.matchSourceType}`)
  if (r.matchLevel) parts.push(`level:${r.matchLevel}`)
  if (r.matchStatusGte != null) parts.push(`status≥${r.matchStatusGte}`)
  if (r.keyword) parts.push(`包含"${r.keyword}"`)
  if (r.matchSource) parts.push(`source:${r.matchSource}`)
  const cond = parts.length ? parts.join(' 且 ') + '，' : '任意日志，'
  return `${cond}${r.windowMinutes} 分钟内 ≥ ${r.threshold} 条即触发`
}

export function notifyLabels(notify = []) {
  return notify.map((n) => (NOTIFY_OPTIONS.find((o) => o.value === n) || { label: n }).label).join(' + ')
}

// ------------------------------- 告警事件 -------------------------------
export async function listEvents(params = {}) {
  const { data } = await client.get('/events', { params })
  return data
}

export async function closeEvents(ids = [], reason = '', handler = '') {
  const { data } = await client.post('/events/close', { ids, reason, handler })
  return data
}

// 由后端「分析当前规则配置 + 索引真实字段」后生成的关联日志 PPL（自适应，前端不拼模板）
export async function getRelatedQuery(eventId, tenant = currentTenant()) {
  const { data } = await client.get(`/events/${encodeURIComponent(eventId)}/related-query`, {
    params: { tenant },
  })
  return data
}

export async function closeEvent(eventId, reason = '', handler = '') {
  const { data } = await client.post(`/events/${encodeURIComponent(eventId)}/close`, { reason, handler })
  return data
}

export async function maintainEvent(eventId, reason = '', handler = '') {
  const { data } = await client.post(`/events/${encodeURIComponent(eventId)}/maintain`, { reason, handler })
  return data
}

// ------------------------------- 告警规则 -------------------------------
export async function listRules(params = {}) {
  const { data } = await client.get('/rules', { params })
  return data
}

export async function getRule(id) {
  const { data } = await client.get(`/rules/${id}`)
  return data
}

export async function createRule(payload) {
  const { data } = await client.post('/rules', payload)
  return data
}

export async function updateRule(id, payload) {
  const { data } = await client.put(`/rules/${id}`, payload)
  return data
}

export async function deleteRule(id) {
  const { data } = await client.delete(`/rules/${id}`)
  return data
}

export async function toggleRule(id, enabled) {
  const { data } = await client.post(`/rules/${id}/toggle`, { enabled })
  return data
}

// ------------------------------- 规则模板 -------------------------------
// 模板是平台共享定义，不参与告警判定；租户拉取后才生成自己的 alarm_rules。
export async function listTemplates(params = {}) {
  const { data } = await client.get('/templates', { params })
  return data
}

export async function applyTemplate(id, tenant = currentTenant()) {
  const { data } = await client.post(`/templates/${id}/apply`, null, { params: { tenant } })
  return data
}
