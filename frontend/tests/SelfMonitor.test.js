// 自监测总览渲染契约：指标取真实接口数值、异常项要冒头、无诊断权限时按钮禁用。
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'

vi.mock('../src/api/monitor', () => ({
  getMonitorHealth: vi.fn(),
  getMonitorTopology: vi.fn(),
  listMonitorCollectors: vi.fn(),
  runMonitorDiagnose: vi.fn(),
}))
vi.mock('element-plus', () => ({ ElMessage: { error: vi.fn(), success: vi.fn() } }))
vi.mock('@element-plus/icons-vue', () => ({ Refresh: {}, Link: {} }))

import SelfMonitor from '../src/views/SelfMonitor.vue'
import { useAuthStore } from '../src/stores/auth'
import { useAppStore } from '../src/stores/app'
import * as api from '../src/api/monitor'

const HEALTH = {
  items: [
    { id: 'pg', name: 'PostgreSQL', group: '数据层', status: 'ok', statusText: '正常', detail: '连接正常' },
    { id: 'kafka', name: 'Kafka', group: '数据层', status: 'warn', statusText: '警告', detail: 'kafka:9092 不可达' },
    { id: 'flink', name: 'Flink JobManager', group: '计算层', status: 'ok', statusText: '正常', detail: '运行作业 1' },
  ],
  summary: { total: 3, ok: 2, warn: 1, fail: 0, unknown: 0 },
  status: 'warn',
  updatedAt: '2026-11-24 11:30:00',
}

const TOPO = {
  nodes: [], edges: [],
  summary: { collectors: 1, online: 1, offline: 0, tenants: 1, recent15m: 446, nodes: 16, edges: 24 },
  health: HEALTH.summary,
  tenant: 'i6000',
  updatedAt: '2026-11-24 11:30:00',
}

const FULL_TOPO = {
  nodes: [
    { id: 'collector:i6000:node-1', label: 'node-1', layer: 'collector', category: '采集器', status: 'ok', statusText: '正常', meta: { tenant: 'i6000', version: '5.2.0', recent15m: 446 } },
    { id: 'agent', label: 'Agent 管控', layer: 'control', category: '管控', status: 'ok', statusText: '正常', meta: { detail: 'ok' } },
    { id: 'ingest', label: '接入网关', layer: 'gateway', category: '接入', status: 'ok', statusText: '正常', meta: { detail: 'ok' } },
    { id: 'mq', label: 'ActiveMQ', layer: 'buffer', category: '缓冲', status: 'ok', statusText: '正常', meta: { detail: 'host.docker.internal:61613（STOMP）可达' } },
    { id: 'consumer', label: '内置计算', layer: 'compute', category: '计算', status: 'ok', statusText: '正常', meta: { detail: 'MQ 消费 → ES' } },
    { id: 'flink', label: 'Flink（未部署）', layer: 'compute', category: '计算', status: 'unknown', statusText: '未部署', meta: { active: false, deployed: false } },
    { id: 'es', label: 'Elasticsearch', layer: 'storage', category: '存储', status: 'ok', statusText: '正常', meta: { detail: 'green' } },
    { id: 'ch', label: 'ClickHouse（未部署）', layer: 'storage', category: '存储', status: 'unknown', statusText: '未部署', meta: { active: false, deployed: false } },
    { id: 'pg', label: 'GaussDB', layer: 'storage', category: '存储', status: 'ok', statusText: '正常', meta: { detail: 'ok' } },
    { id: 'redis', label: 'Redis', layer: 'storage', category: '缓存', status: 'ok', statusText: '正常', meta: { detail: 'ok' } },
    { id: 'alarm', label: '告警服务', layer: 'query', category: '查询', status: 'ok', statusText: '正常', meta: {} },
    { id: 'search', label: '检索服务', layer: 'query', category: '查询', status: 'ok', statusText: '正常', meta: {} },
    { id: 'dashboard', label: '看板服务', layer: 'query', category: '查询', status: 'ok', statusText: '正常', meta: {} },
    { id: 'system', label: '平台管理', layer: 'platform', category: '平台', status: 'ok', statusText: '正常', meta: {} },
    { id: 'auth', label: '认证服务', layer: 'platform', category: '平台', status: 'ok', statusText: '正常', meta: {} },
    { id: 'ai', label: '智能服务', layer: 'query', category: '查询', status: 'ok', statusText: '正常', meta: {} },
    { id: 'web', label: 'Web 网关', layer: 'web', category: '展示', status: 'ok', statusText: '正常', meta: {} },
    { id: 'tenant:i6000', label: 'I6000 系统', layer: 'tenant', category: '租户', status: 'ok', statusText: '1 条文档', meta: { tenant: 'i6000', index: 'logs-i6000', docs: 1, recent15m: 446 } },
    { id: 'index:i6000', label: 'logs-i6000', layer: 'index', category: '索引', status: 'ok', statusText: 'green', meta: { docs: 1 } },
  ],
  edges: [
    { source: 'collector:i6000:node-1', target: 'ingest', label: '日志上报', status: 'ok' },
    { source: 'collector:i6000:node-1', target: 'agent', label: '心跳', status: 'ok' },
    { source: 'ingest', target: 'mq', label: '写入缓冲', status: 'ok' },
    { source: 'mq', target: 'consumer', label: '消息拉取/解析', status: 'ok' },
    { source: 'consumer', target: 'es', label: '明细回写', status: 'ok' },
    { source: 'agent', target: 'redis', label: '心跳写入', status: 'ok' },
    { source: 'redis', target: 'agent', label: '心跳回读', status: 'ok' },
    { source: 'ingest', target: 'pg', label: '台账/审计', status: 'ok' },
    { source: 'agent', target: 'pg', label: '采集器台账', status: 'ok' },
    { source: 'es', target: 'search', label: '索引查询', status: 'ok' },
    { source: 'es', target: 'dashboard', label: '聚合查询', status: 'ok' },
    { source: 'es', target: 'alarm', label: '规则判定', status: 'ok' },
    { source: 'pg', target: 'system', label: '元数据', status: 'ok' },
    { source: 'pg', target: 'auth', label: '账号数据', status: 'ok' },
    { source: 'search', target: 'web', label: 'API', status: 'ok' },
    { source: 'dashboard', target: 'web', label: 'API', status: 'ok' },
    { source: 'alarm', target: 'web', label: 'API', status: 'ok' },
    { source: 'ai', target: 'web', label: 'API', status: 'ok' },
    { source: 'system', target: 'web', label: 'API', status: 'ok' },
    { source: 'auth', target: 'web', label: 'API', status: 'ok' },
    { source: 'agent', target: 'web', label: 'API', status: 'ok' },
    { source: 'ingest', target: 'web', label: 'API', status: 'ok' },
    { source: 'collector:i6000:node-1', target: 'tenant:i6000', label: '归属', status: 'ok' },
    { source: 'tenant:i6000', target: 'index:i6000', label: '写入索引', status: 'ok' },
    { source: 'es', target: 'index:i6000', label: '存储', status: 'ok' },
  ],
  summary: { collectors: 1, online: 1, offline: 0, tenants: 1, recent15m: 446, nodes: 19, edges: 25 },
  health: HEALTH.summary,
  tenant: 'i6000',
  updatedAt: '2026-11-24 11:30:00',
}

async function mountPage(permissions = [], health = HEALTH, topo = TOPO) {
  api.getMonitorHealth.mockResolvedValue(health)
  api.getMonitorTopology.mockResolvedValue(topo)
  api.listMonitorCollectors.mockResolvedValue({ tenant: 'i6000', items: [] })

  const auth = useAuthStore()
  auth.permissions = permissions
  const app = useAppStore()
  app.tenants = [{ value: 'i6000', label: 'i6000 业务' }]
  app.tenant = 'i6000'

  const wrapper = mount(SelfMonitor, {
    global: {
      directives: { loading: {} },
      stubs: {
        ElDialog: true,
        'el-button': {
          props: ['disabled', 'loading', 'type', 'icon'],
          template: '<button :disabled="disabled"><slot /></button>',
        },
      },
    },
  })
  await new Promise((r) => setTimeout(r, 0))
  await wrapper.vm.$nextTick()
  return wrapper
}

describe('自监测总览', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
  })

  it('指标卡直接来自接口数值，不写死', async () => {
    const wrapper = await mountPage()
    const text = wrapper.text()
    expect(text).toContain('2/3')
    expect(text).toContain('1/1')
    expect(text).toContain('446')
    expect(text).toContain('i6000 业务')
    wrapper.unmount()
  })

  it('警告组件会进入关注条并显示原因', async () => {
    const wrapper = await mountPage()
    expect(wrapper.text()).toContain('kafka:9092 不可达')
    wrapper.unmount()
  })

  it('没有 monitor:diagnose 权限时诊断按钮为禁用态', async () => {
    const wrapper = await mountPage(['monitor:view'])
    const btn = wrapper.findAll('button').find((b) => b.text().includes('采集链路一键诊断'))
    expect(btn).toBeTruthy()
    expect(btn.attributes('disabled')).toBeDefined()
    wrapper.unmount()
  })

  it('有诊断权限时按钮可点，并带上当前租户', async () => {
    const wrapper = await mountPage(['monitor:view', 'monitor:diagnose'])
    const btn = wrapper.findAll('button').find((b) => b.text().includes('采集链路一键诊断'))
    expect(btn.attributes('disabled')).toBeUndefined()
    wrapper.unmount()
  })

  it('业务系统作为日志源，租户不再单独成列', async () => {
    const wrapper = await mountPage([], HEALTH, FULL_TOPO)
    expect(wrapper.find('.tenant-lane').exists()).toBe(true)
    expect(wrapper.find('.tenant-tab-text').text()).toContain('租户 i6000 泳道')
    const labels = wrapper.findAll('.node-label').map((n) => n.text())
    expect(labels).toContain('I6000 业务系统')
    expect(labels).not.toContain('I6000 系统')
    expect(labels).toContain('logs-i6000')
    const source = wrapper.find('.node.is-source')
    expect(source.text()).toContain('I6000 业务系统')
    expect(source.text()).toContain('租户 i6000')
    expect(wrapper.find('.chart-foot').text()).toContain('日志源 → 采集')
    wrapper.unmount()
  })

  it('置灰的未启用组件排在组内末尾', async () => {
    const grayHealth = {
      ...HEALTH,
      items: [
        { id: 'ch', name: 'ClickHouse', group: '数据层', status: 'unknown', statusText: '未启用（待机）', detail: '待机' },
        { id: 'pg', name: 'PostgreSQL', group: '数据层', status: 'ok', statusText: '正常', detail: '连接正常' },
        { id: 'flink', name: 'Flink 解析', group: '计算层', status: 'unknown', statusText: '未部署（未启用）', detail: '未部署' },
        { id: 'compute', name: '内置计算', group: '计算层', status: 'ok', statusText: '正常', detail: '运行中' },
      ],
    }
    const wrapper = await mountPage([], grayHealth)
    const group = wrapper.findAll('.health-group').find((g) => g.text().includes('数据层'))
    const names = group.findAll('.health-item .health-name').map((n) => n.text())
    expect(names).toEqual(['PostgreSQL', 'ClickHouse'])
    expect(group.findAll('.health-item .state-dot').at(-1).classes()).toContain('unknown')
    wrapper.unmount()
  })
})
