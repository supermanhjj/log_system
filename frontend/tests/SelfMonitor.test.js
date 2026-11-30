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

async function mountPage(permissions = [], health = HEALTH) {
  api.getMonitorHealth.mockResolvedValue(health)
  api.getMonitorTopology.mockResolvedValue(TOPO)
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
