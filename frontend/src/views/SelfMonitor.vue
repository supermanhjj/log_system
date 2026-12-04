<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { Refresh, Link } from '@element-plus/icons-vue'
import { useAppStore } from '../stores/app'
import { useAuthStore } from '../stores/auth'
import {
  getMonitorHealth,
  getMonitorTopology,
  listMonitorCollectors,
  runMonitorDiagnose,
} from '../api/monitor'

const app = useAppStore()
const auth = useAuthStore()
const health = ref(null)
const topology = ref(null)
const collectors = ref([])
const loading = ref(false)
const diagnosing = ref(false)
const diagnosis = ref(null)
const selectedHost = ref('')
const diagVisible = ref(false)
const diagTenant = ref('')
const topoEl = ref(null)
const topoBox = ref({ W: 1200, H: 520 })
let topoRO = null
const refreshInFlight = ref(false)
const selectedNodeId = ref(null)
let autoTimer = null
const AUTO_REFRESH_MS = 30000

const canDiagnose = computed(() => auth.has('monitor', 'diagnose'))
const tenantLabel = computed(() => app.tenants.find((t) => t.value === app.tenant)?.label || app.tenant)
const realTenants = computed(() => app.tenants.filter((t) => t.value !== 'all'))
const attentionItems = computed(() =>
  (health.value?.items || []).filter((it) => it.status === 'warn' || it.status === 'fail'),
)
const isMutedHealth = (it) => it.status === 'unknown' || it.status === 'skip'
const healthGroups = computed(() => {
  if (!health.value) return []
  const groups = {}
  health.value.items.forEach((it) => {
    ;(groups[it.group] = groups[it.group] || []).push(it)
  })
  // 置灰的可选/未启用组件统一排到每组末尾，保证正常组件先露头。
  // 只对 unknown/skip 分组；warn/fail 仍按接口顺序留在前面供关注。
  return Object.entries(groups).map(([name, items]) => ({
    name,
    items: [...items].sort((a, b) => Number(isMutedHealth(a)) - Number(isMutedHealth(b))),
  }))
})
const statusMeta = {
  ok: { text: '正常', color: '#1f9d55', bg: '#e8f7ee', type: 'success' },
  warn: { text: '警告', color: '#b7791f', bg: '#fdf5e6', type: 'warning' },
  fail: { text: '异常', color: '#c53030', bg: '#fdecec', type: 'danger' },
  unknown: { text: '未知', color: '#718096', bg: '#eef2f7', type: 'info' },
  skip: { text: '跳过', color: '#718096', bg: '#eef2f7', type: 'info' },
}
const tagType = (status) => statusMeta[status]?.type || 'info'
const groupStatus = (items) => {
  const rank = { fail: 3, warn: 2, unknown: 1, ok: 0 }
  return items.reduce((s, it) => (rank[it.status] > rank[s] ? it.status : s), 'ok')
}
const healthText = computed(() => {
  if (!health.value) return '加载中'
  const s = health.value.summary
  return `正常 ${s.ok}/${s.total} · 警告 ${s.warn} · 异常 ${s.fail}`
})

async function loadHealth(silent = false) {
  try {
    health.value = await getMonitorHealth()
  } catch (e) {
    if (!silent) ElMessage.error(`组件健康加载失败：${e.response?.data?.detail || e.message}`)
  }
}

async function loadTopology(silent = false) {
  try {
    topology.value = await getMonitorTopology(app.tenant)
  } catch (e) {
    if (!silent) ElMessage.error(`全链路状态加载失败：${e.response?.data?.detail || e.message}`)
  }
}

async function loadAll(opts = {}) {
  const silent = opts?.silent === true
  if (refreshInFlight.value) return
  refreshInFlight.value = true
  if (!silent) loading.value = true
  try {
    await Promise.all([loadHealth(silent), loadTopology(silent)])
  } finally {
    refreshInFlight.value = false
    if (!silent) loading.value = false
  }
}

function stopAutoRefresh() {
  if (autoTimer) {
    clearInterval(autoTimer)
    autoTimer = null
  }
}

function startAutoRefresh() {
  stopAutoRefresh()
  autoTimer = setInterval(() => {
    if (document.visibilityState === 'visible') loadAll({ silent: true })
  }, AUTO_REFRESH_MS)
}

function onVisibilityChange() {
  if (document.visibilityState === 'visible') loadAll({ silent: true })
}

async function loadDiagnoseCollectors() {
  if (!diagTenant.value) {
    collectors.value = []
    selectedHost.value = ''
    return
  }
  try {
    const data = await listMonitorCollectors(diagTenant.value)
    collectors.value = data.items || []
    if (!collectors.value.some((c) => c.hostname === selectedHost.value)) {
      selectedHost.value = collectors.value[0]?.hostname || ''
    }
  } catch {
    collectors.value = []
    selectedHost.value = ''
  }
}

async function runDiagnose() {
  if (!canDiagnose.value) return
  if (!diagTenant.value) {
    ElMessage.warning('请选择诊断租户')
    return
  }
  diagnosing.value = true
  try {
    diagnosis.value = await runMonitorDiagnose({
      tenant: diagTenant.value,
      hostname: selectedHost.value || null,
    })
    if (diagnosis.value.overall !== 'ok') {
      ElMessage.warning('诊断完成，存在需要处理的环节')
    }
  } catch (e) {
    ElMessage.error(`诊断失败：${e.response?.data?.detail || e.message}`)
  } finally {
    diagnosing.value = false
  }
}

async function openDiagnose() {
  if (!canDiagnose.value) {
    ElMessage.warning('当前角色无诊断权限')
    return
  }
  let target = app.tenant
  if (target === 'all') {
    try {
      const data = await listMonitorCollectors('all')
      target = (data.items || []).find((c) => c.tenant)?.tenant || realTenants.value[0]?.value || ''
    } catch {
      target = realTenants.value[0]?.value || ''
    }
  }
  diagTenant.value = target
  diagnosis.value = null
  diagVisible.value = true
  await loadDiagnoseCollectors()
  await runDiagnose()
}

function syncTopoBox() {
  const cw = topoEl.value?.clientWidth || 0
  const ch = topoEl.value?.clientHeight || 540
  if (!cw || !ch) return
  const H = 540
  topoBox.value = { W: Math.max(960, Math.round((H * cw) / ch)), H }
}

watch(diagTenant, async () => {
  diagnosis.value = null
  await loadDiagnoseCollectors()
})
watch(() => app.tenant, () => {
  selectedNodeId.value = null
  loadAll()
})
watch(topology, () => nextTick(syncTopoBox))
onMounted(async () => {
  await loadAll()
  await nextTick()
  syncTopoBox()
  if (topoEl.value) {
    topoRO = new ResizeObserver(syncTopoBox)
    topoRO.observe(topoEl.value)
  }
  startAutoRefresh()
  document.addEventListener('visibilitychange', onVisibilityChange)
})
onBeforeUnmount(() => {
  stopAutoRefresh()
  document.removeEventListener('visibilitychange', onVisibilityChange)
  topoRO?.disconnect()
  topoRO = null
})

// 拓扑不是固定模板：后端按实际部署返回节点，前端只负责把它们排成
// 「日志源 → 采集 → 接入 → 缓冲 → 计算 → 存储/索引 → 查询 → Web」。
// 租户不再作为串行节点，改为泳道；业务系统节点承担租户标签。
const topoStageDefs = [
  { key: 'source', title: '日志源', layers: ['source'] },
  { key: 'collector', title: '采集', layers: ['collector'] },
  { key: 'access', title: '接入 / 管控', layers: ['gateway', 'control'] },
  { key: 'buffer', title: '缓冲', layers: ['buffer'] },
  { key: 'compute', title: '计算', layers: ['compute'] },
  { key: 'storage', title: '存储 / 索引', layers: ['storage', 'index'] },
  { key: 'query', title: '查询 / 平台', layers: ['query', 'platform'] },
  { key: 'web', title: 'Web 展示', layers: ['web'] },
]
const topoColor = { ok: '#03857e', warn: '#d69e2e', fail: '#c53030', unknown: '#a0aec0' }
const topoQueryOrder = ['alarm', 'search', 'dashboard', 'system', 'auth', 'ai']
const topoAccessOrder = ['ingest', 'agent']
// 存储 / 索引竖排顺序：检索与索引相邻（同一类文本检索能力）→ 数据库 → 缓存
const topoStorageGroups = [
  ['es'],
  ['index'],
  ['pg', 'gauss', 'gaussdb', 'mysql', 'oracle', 'db', 'ch', 'clickhouse'],
  ['redis', 'cache'],
]
const topoStorageRank = (id) => {
  const s = String(id || '').toLowerCase()
  const i = topoStorageGroups.findIndex((keys) => keys.some((k) => s === k || s.startsWith(`${k}:`) || s.startsWith(`${k}-`) || s.startsWith(`${k}_`)))
  return i < 0 ? 99 : i
}

function topoBusinessLabel(label) {
  const raw = String(label || '').trim()
  if (!raw) return '业务系统'
  if (raw.endsWith('系统') && !raw.includes('业务')) return raw.replace(/系统$/, '业务系统')
  return raw
}

function topoNodeSub(n) {
  if (n.layer === 'source') return '业务系统 · 日志源'
  if (n.layer === 'collector') return n.meta?.version ? `v${n.meta.version}` : '采集器'
  if (n.layer === 'gateway') return '鉴权 · 租户绑定'
  if (n.layer === 'control') return '注册 · 心跳 · 配置下发'
  if (n.layer === 'buffer') return n.label === 'ActiveMQ' ? 'STOMP 61613' : '消息缓冲'
  if (n.layer === 'compute') return n.id === 'consumer' ? 'MQ 消费 → ES' : '解析 · 归一 · 富化'
  if (n.layer === 'storage') {
    if (n.id === 'es') return '明细存储'
    if (n.id === 'pg') return '租户 · 配置 · 元数据'
    if (n.id === 'redis') return '缓存 · 会话'
    return n.meta?.active === false ? '可选能力 · 未部署' : '存储'
  }
  if (n.layer === 'index') return '索引 · 按天滚动'
  if (n.layer === 'web') return '页面 · API 聚合'
  if (n.layer === 'query' || n.layer === 'platform') {
    return {
      alarm: '规则 · 事件',
      search: 'PQL · 上下文',
      dashboard: '总览 · 趋势',
      system: '租户 · 存储 · 配额',
      auth: '登录 · RBAC',
      ai: 'NL2PQL · 诊断',
    }[n.id] || n.category
  }
  return n.statusText || ''
}

function topoNodeRadius(n) {
  if (n.layer === 'source') return 25
  if (n.layer === 'web') return 24
  if (n.layer === 'storage' || n.layer === 'index') return 19
  if (n.layer === 'collector' || n.layer === 'gateway') return 18
  return 17
}

const topoLayout = computed(() => {
  if (!topology.value) return null
  const W = topoBox.value.W || 1200
  const H = 540
  const left = 76
  const right = W - 76
  const allNodes = topology.value.nodes || []
  const tenantNodes = allNodes.filter((n) => n.layer === 'tenant')
  const sourceNodes = tenantNodes.map((n) => {
    const code = n.meta?.tenant || String(n.id || '').split(':')[1] || ''
    return {
      ...n,
      id: `source:${code}`,
      sourceCode: code,
      layer: 'source',
      label: topoBusinessLabel(n.label),
      category: '业务系统',
      meta: { ...(n.meta || {}), tenant: code },
      chip: code ? `租户 ${code}` : '',
    }
  })
  if (!sourceNodes.length && app.tenant && app.tenant !== 'all') {
    sourceNodes.push({
      id: `source:${app.tenant}`,
      sourceCode: app.tenant,
      layer: 'source',
      label: topoBusinessLabel(tenantLabel.value),
      category: '业务系统',
      status: 'unknown',
      statusText: '未获取到租户状态',
      meta: { tenant: app.tenant },
      chip: `租户 ${app.tenant}`,
    })
  }

  // 未部署的组件（meta.active === false）只在「组件健康」里展示，
  // 不进入全链路图：链路只画当前真正参与部署的节点。
  const baseNodes = allNodes.filter((n) => n.layer !== 'tenant' && n.meta?.active !== false)
  const rawNodes = [...sourceNodes, ...baseNodes]
  const baseEdges = (topology.value.edges || []).filter((e) => {
    const s = String(e.source || '')
    const t = String(e.target || '')
    return !s.startsWith('tenant:') && !t.startsWith('tenant:') && !s.startsWith('source:') && !t.startsWith('source:')
  })
  const edgesRaw = [...baseEdges]

  // 业务系统到采集器：原来后端画的是「采集器 → 租户（归属）」，
  // 语义上应改为「业务系统 → 采集器（日志采集）」，租户只作为节点标签。
  sourceNodes.forEach((s) => {
    const code = s.sourceCode
    const collectors = baseNodes.filter((n) => n.layer === 'collector' && (n.meta?.tenant || '') === code)
    const metric = `近15分钟 ${s.meta?.recent15m ?? 0} 条`
    if (collectors.length) {
      collectors.forEach((c) => {
        edgesRaw.push({ source: s.id, target: c.id, label: '日志采集', status: s.status, metric })
      })
    } else if (baseNodes.some((n) => n.id === 'ingest')) {
      edgesRaw.push({ source: s.id, target: 'ingest', label: '日志采集', status: s.status, metric })
    }
  })

  const hasEdge = (id) => edgesRaw.some((e) => e.source === id || e.target === id)
  const groups = topoStageDefs
    .map((g) => ({
      ...g,
      items: rawNodes.filter((n) => g.layers.includes(n.layer)),
    }))
    .filter((g) => g.items.length)
  const span = Math.max(1, groups.length - 1)
  groups.forEach((g, idx) => {
    g.x = groups.length === 1 ? W / 2 : left + idx * ((right - left) / span)
    if (g.key === 'query') {
      g.items.sort((a, b) => {
        const ai = topoQueryOrder.indexOf(a.id)
        const bi = topoQueryOrder.indexOf(b.id)
        return (ai < 0 ? 99 : ai) - (bi < 0 ? 99 : bi)
      })
    } else if (g.key === 'access') {
      g.items.sort((a, b) => topoAccessOrder.indexOf(a.id) - topoAccessOrder.indexOf(b.id))
    } else if (g.key === 'storage') {
      g.items.sort((a, b) => topoStorageRank(a.id) - topoStorageRank(b.id))
    } else {
      g.items.sort((a, b) => String(a.label).localeCompare(String(b.label), 'zh-CN'))
    }
  })

  const nodes = []
  // 坐标按层内「实际部署的节点数」动态均分：停用/新增组件只改变数量，
  // 不再依赖写死的固定 y，避免未部署节点与在用节点挤在一起。
  const spreadY = (count, top, bottom) =>
    count <= 1
      ? [(top + bottom) / 2]
      : Array.from({ length: count }, (_, i) => top + ((bottom - top) * i) / (count - 1))
  groups.forEach((g) => {
    const optional = g.items.filter((n) => n.meta?.active === false && !hasEdge(n.id))
    const active = g.items.filter((n) => !optional.includes(n))
    // 存储 / 索引层与查询层一致：单列竖排，不再拆主副两列。
    const mainItems = g.key === 'access' ? active.filter((n) => n.layer === 'gateway') : active
    const controlItems = g.key === 'access' ? active.filter((n) => n.layer === 'control') : []
    // 去掉未部署节点后画布上下都空出来了，重新划分布区：
    // 118–462 为完整可用高度（节点半径 + 标签都在区间内），接入层上半给网关、下半给管控。
    // 只有查询层用更宽的纵向区间；其余层维持原有 114–430，避免标签越出泳道
    const TOP = g.key === 'query' ? 90 : 114
    const BOTTOM = g.key === 'query' ? 476 : 430
    const mainYs = spreadY(mainItems.length, TOP, g.key === 'access' ? 246 : BOTTOM)
    const controlYs = spreadY(controlItems.length, 300, BOTTOM)
    const optYs = spreadY(optional.length, TOP, TOP + 40)
    g.items.forEach((n) => {
      let x = g.x
      let y = 272
      const isOptional = optional.includes(n)
      if (isOptional) {
        y = optYs[optional.indexOf(n)]
      } else if (g.key === 'access') {
        if (n.layer === 'control') {
          y = controlYs[controlItems.indexOf(n)]
        } else {
          y = mainYs[mainItems.indexOf(n)]
        }
      } else {
        y = mainYs[active.indexOf(n)] ?? 272
      }

      // 查询层节点多，半径略收，标签改为右置，避免上下排布时压到下一个节点
      const r = topoNodeRadius(n) * (g.key === 'query' ? 0.7 : 1)
      const code = n.sourceCode || sourceNodes[0]?.sourceCode || (app.tenant !== 'all' ? app.tenant : '')
      const chip = n.layer === 'source'
        ? (n.chip || (code ? `租户 ${code}` : ''))
        : (n.layer === 'gateway' && code ? `tenant=${code}` : '')
      const subLabel = topoNodeSub(n)
      const color = isOptional ? topoColor.unknown : (topoColor[n.status] || topoColor.unknown)
      nodes.push({
        ...n, x, y, r, color, chip,
        chipWidth: chip ? Math.max(56, Math.round(chip.length * 6.8 + 18)) : 0,
        subLabel,
        labelY: g.key === 'query' ? 13 : 16,
        subY: chip ? r + 50 : (g.key === 'query' ? r + 24 : r + 30),
        isOptional,
        title: `${n.label} · ${statusMeta[n.status]?.text || n.statusText || n.status}${Object.entries(n.meta || {})
          .filter(([, v]) => v !== null && v !== undefined && v !== '')
          .map(([k, v]) => ` · ${k}: ${v}`).join('')}`,
      })
    })
  })

  const nodeMap = Object.fromEntries(nodes.map((n) => [n.id, n]))
  const edges = edgesRaw.map((e) => {
    const from = nodeMap[e.source]
    const to = nodeMap[e.target]
    if (!from || !to) return null
    const dx = to.x - from.x
    const dy = to.y - from.y
    const len = Math.hypot(dx, dy) || 1
    // 反向边（如 redis→agent）沿法线偏移，避免与正向边完全重叠。
    const back = to.x < from.x
    const ox = back ? (-dy / len) * 7 : 0
    const oy = back ? (dx / len) * 7 : 0
    const x1 = from.x + (dx / len) * (from.r + 2) + ox
    const y1 = from.y + (dy / len) * (from.r + 2) + oy
    const x2 = to.x - (dx / len) * (to.r + 4) + ox
    const y2 = to.y - (dy / len) * (to.r + 4) + oy
    return {
      ...e,
      key: `${e.source}->${e.target}`,
      forward: to.x >= from.x,
      flowDelay: `${((Math.min(from.x, to.x) / W) * 1.8).toFixed(2)}s`,
      x1, y1, x2, y2,
      d: `M ${x1} ${y1} C ${x1 + dx * .42} ${y1}, ${x2 - dx * .42} ${y2}, ${x2} ${y2}`,
      color: topoColor[e.status] || topoColor.unknown,
      title: `${from.label} → ${to.label} · ${e.label || ''}${e.metric ? ' · ' + e.metric : ''}`,
    }
  }).filter(Boolean)

  const tenantCode = sourceNodes[0]?.sourceCode || (app.tenant !== 'all' ? app.tenant : '')
  const lane = {
    x: left - 26,
    y: 64,
    w: right - left + 52,
    h: H - 92,
    label: app.tenant === 'all' ? '多租户视图' : `租户 ${tenantCode || tenantLabel.value} 泳道`,
    sub: '采集 → 查询全链路',
    tabWidth: 204,
  }
  const stagePath = groups.map((g) => g.title).join(' → ')
  return {
    W, H, nodes, edges, lane, stagePath,
    guides: groups.map((g) => ({ title: g.title, x: g.x })),
    boundaries: groups.slice(0, -1).map((g, i) => ({ x: (g.x + groups[i + 1].x) / 2 })),
  }
})

const selectedNode = computed(() =>
  topoLayout.value?.nodes.find((n) => n.id === selectedNodeId.value) || null,
)
const relatedNodeIds = computed(() => {
  const ids = new Set()
  if (!selectedNodeId.value) return ids
  ids.add(selectedNodeId.value)
  ;(topoLayout.value?.edges || []).forEach((e) => {
    if (e.source === selectedNodeId.value) ids.add(e.target)
    if (e.target === selectedNodeId.value) ids.add(e.source)
  })
  return ids
})
const relatedEdgeKeys = computed(() => {
  const keys = new Set()
  if (!selectedNodeId.value) return keys
  ;(topoLayout.value?.edges || []).forEach((e) => {
    if (e.source === selectedNodeId.value || e.target === selectedNodeId.value) {
      keys.add(e.key || `${e.source}->${e.target}`)
    }
  })
  return keys
})
const selectedNeighborCount = computed(() => Math.max(0, relatedNodeIds.value.size - 1))
</script>

<template>
  <div class="page" v-loading="loading">
    <div class="page-head">
      <div class="breadcrumb">
        <span>概览</span><span class="sep">/</span><span class="cur">自监测总览</span>
      </div>
      <div class="head-bar">
        <div>
          <h1 class="title">自监测总览</h1>
          <p class="desc">全链路状态与组件健康 · 当前：{{ tenantLabel }} · 更新于 {{ topology?.updatedAt || '—' }} · 每 30 秒自动刷新</p>
        </div>
        <div class="head-actions">
          <el-button :icon="Refresh" :loading="loading" @click="loadAll">刷新</el-button>
          <el-button type="primary" :icon="Link" :disabled="!canDiagnose" @click="openDiagnose">
            采集链路一键诊断
          </el-button>
        </div>
      </div>
    </div>

    <div class="stat-grid">
      <div class="stat-card">
        <div class="stat-label">组件健康</div>
        <div class="stat-value">
          <b class="stat-num" :class="{ 'is-warn': health?.summary?.warn }">{{ health?.summary?.ok || 0 }}/{{ health?.summary?.total || 0 }}</b>
          <span class="stat-unit">正常</span>
        </div>
        <div class="stat-foot">异常 {{ health?.summary?.fail || 0 }} · 警告 {{ health?.summary?.warn || 0 }}</div>
      </div>
      <div class="stat-card">
        <div class="stat-label">采集器在线</div>
        <div class="stat-value">
          <b class="stat-num">{{ topology?.summary?.online || 0 }}/{{ topology?.summary?.collectors || 0 }}</b>
          <span class="stat-unit">台</span>
        </div>
        <div class="stat-foot">离线 {{ topology?.summary?.offline || 0 }} 台</div>
      </div>
      <div class="stat-card">
        <div class="stat-label">近 15 分钟写入</div>
        <div class="stat-value">
          <b class="stat-num">{{ (topology?.summary?.recent15m || 0).toLocaleString() }}</b>
          <span class="stat-unit">条</span>
        </div>
        <div class="stat-foot">按 {{ tenantLabel }} 聚合</div>
      </div>
      <div class="stat-card">
        <div class="stat-label">链路节点</div>
        <div class="stat-value">
          <b class="stat-num">{{ topoLayout?.nodes?.length ?? topology?.summary?.nodes ?? 0 }}</b>
          <span class="stat-unit">个</span>
        </div>
        <div class="stat-foot">连接 {{ topoLayout?.edges?.length ?? topology?.summary?.edges ?? 0 }} 条</div>
      </div>
    </div>

    <el-card shadow="never" class="card">
      <template #header>
        <div class="card-head">
          <span class="card-title">全链路状态</span>
          <div class="card-meta">
            <span>采集器 <b>{{ topology?.summary.online || 0 }}/{{ topology?.summary.collectors || 0 }}</b></span>
            <span>租户 <b>{{ topology?.summary.tenants || 0 }}</b></span>
            <span>近 15 分钟 <b>{{ (topology?.summary.recent15m || 0).toLocaleString() }}</b> 条</span>
          </div>
        </div>
      </template>
      <div class="topo-head">
        <div class="legend">
          <span><i class="legend-dot ok" />正常</span>
          <span><i class="legend-dot warn" />警告</span>
          <span><i class="legend-dot fail" />异常</span>
          <span><i class="legend-dot unknown" />未知</span>
        </div>
        <span v-if="selectedNode" class="selected-hint">
          已选 <b>{{ selectedNode.label }}</b> · 关联 {{ selectedNeighborCount }} 个节点 · 点击空白取消
        </span>
        <span v-else class="hint">节点颜色代表健康状态，点击节点查看关联；连线颜色代表边界状态</span>
      </div>
      <div v-if="attentionItems.length" class="attention-strip">
        <span class="attention-label">需关注</span>
        <div class="attention-list">
          <span v-for="it in attentionItems" :key="it.id" class="attention-item">
            <i class="state-dot" :class="it.status" />
            <b>{{ it.name }}</b>
            <span>{{ it.reason || it.detail }}</span>
          </span>
        </div>
      </div>
      <div v-if="topoLayout" ref="topoEl" class="topo-scroll">
        <svg class="topo-svg" :viewBox="`0 0 ${topoLayout.W} ${topoLayout.H}`" preserveAspectRatio="xMidYMid meet" @click="selectedNodeId = null">
          <defs>
            <marker id="topo-arrow" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="5" markerHeight="5" orient="auto">
              <path d="M 0 0 L 10 5 L 0 10 z" fill="#7fcabc" opacity="0.9" />
            </marker>
          </defs>

          <rect v-if="topoLayout.lane" class="tenant-lane"
                :x="topoLayout.lane.x" :y="topoLayout.lane.y"
                :width="topoLayout.lane.w" :height="topoLayout.lane.h" rx="16" />
          <g v-if="topoLayout.lane" class="tenant-tab" :transform="`translate(${topoLayout.lane.x + 18}, ${topoLayout.lane.y})`">
            <rect x="0" y="-13" :width="topoLayout.lane.tabWidth" height="26" rx="13" />
            <text x="13" y="4" class="tenant-tab-text">
              {{ topoLayout.lane.label }} <tspan class="tenant-tab-sub">{{ topoLayout.lane.sub }}</tspan>
            </text>
          </g>

          <g class="topo-guides">
            <line v-for="(b, i) in topoLayout.boundaries" :key="`b-${i}`" :x1="b.x" :x2="b.x" y1="78" :y2="topoLayout.H - 28" />
            <text v-for="g in topoLayout.guides" :key="g.title" :x="g.x" y="38" text-anchor="middle">{{ g.title }}</text>
          </g>

          <g class="topo-edges">
            <path v-for="(e, i) in topoLayout.edges" :key="`${e.source}-${e.target}-${i}`"
                  :d="e.d" :stroke="e.color" marker-end="url(#topo-arrow)" class="edge"
                  :class="{ 'is-focus': selectedNodeId && relatedEdgeKeys.has(e.key), 'is-muted': selectedNodeId && !relatedEdgeKeys.has(e.key) }">
              <title>{{ e.title }}</title>
            </path>
            <path v-for="(e, i) in topoLayout.edges" v-show="e.forward && (!selectedNodeId || relatedEdgeKeys.has(e.key))"
                  :key="`flow-${e.source}-${e.target}-${i}`" :d="e.d"
                  pathLength="100" class="flow-line"
                  :style="{ '--flow-delay': e.flowDelay, '--flow-color': e.color }" />
          </g>

          <g class="topo-nodes">
            <g v-for="n in topoLayout.nodes" :key="n.id" :transform="`translate(${n.x}, ${n.y})`" class="node"
               :class="{ 'is-active': selectedNodeId === n.id, 'is-related': selectedNodeId && selectedNodeId !== n.id && relatedNodeIds.has(n.id), 'is-dimmed': selectedNodeId && !relatedNodeIds.has(n.id), 'is-optional': n.isOptional, 'is-source': n.layer === 'source' }"
               @click.stop="selectedNodeId = selectedNodeId === n.id ? null : n.id">
              <circle v-if="selectedNodeId === n.id" class="node-halo" :r="n.r + 7" fill="none" stroke="#03857E" stroke-width="2" />
              <circle class="node-ring" :r="n.r + 5" fill="none" :stroke="n.color" stroke-width="5" />
              <circle :r="n.r" :fill="n.color" :stroke-dasharray="n.layer === 'source' ? '4 4' : null" />
              <text :y="n.r + n.labelY" text-anchor="middle" class="node-label">{{ n.label }}</text>
              <g v-if="n.chip" class="node-chip" :transform="`translate(0, ${n.r + 30})`">
                <rect :x="-n.chipWidth / 2" y="-9" :width="n.chipWidth" height="18" rx="9" />
                <text y="4" text-anchor="middle" class="node-chip-text">{{ n.chip }}</text>
              </g>
              <text v-if="n.subLabel" :y="n.subY" text-anchor="middle" class="node-sub">{{ n.subLabel }}</text>
              <title>{{ n.title }}</title>
            </g>
          </g>
        </svg>
      </div>
      <el-empty v-else description="拓扑数据加载中" :image-size="60" />
      <div class="chart-foot">
        <span>链路：{{ topoLayout?.stagePath || '—' }} · 按当前实际部署自动生成</span>
        <span>{{ app.tenant === 'all' ? '多租户视图' : `租户 ${app.tenant}` }}</span>
      </div>
    </el-card>

    <el-card shadow="never" class="card">
      <template #header>
        <div class="card-head">
          <span class="card-title">组件健康总览</span>
          <div class="card-meta">
            <span v-if="health" class="status-tag" :class="`status-tag--${health.status}`">
              <i class="dot" />{{ statusMeta[health.status]?.text || health.status }}
            </span>
            <span class="hint">{{ healthText }}</span>
          </div>
        </div>
      </template>
      <div v-if="healthGroups.length" class="health-grid">
        <div v-for="g in healthGroups" :key="g.name" class="health-group">
          <div class="group-head">
            <span class="status-dot" :class="groupStatus(g.items)" />
            <b>{{ g.name }}</b>
            <span class="group-count">{{ g.items.filter((i) => i.status === 'ok').length }}/{{ g.items.length }}</span>
          </div>
          <div class="health-rows">
            <div v-for="it in g.items" :key="it.id" class="health-item">
              <div class="health-main">
                <div class="health-name">
                  <span class="state-dot" :class="it.status" />{{ it.name }}
                </div>
                <div class="health-detail">{{ it.id === 'ingest' && it.status === 'ok' ? 'ok' : it.detail }}</div>
                <div v-if="it.status !== 'ok' && it.reason" class="health-reason">原因：{{ it.reason }}</div>
              </div>
              <div class="health-right">
                <el-tag size="small" effect="light" :type="tagType(it.status)">{{ it.statusText }}</el-tag>
                <span v-if="it.latencyMs" class="latency">{{ it.latencyMs }} ms</span>
              </div>
            </div>
          </div>
        </div>
      </div>
      <el-empty v-else description="暂无组件健康数据" :image-size="60" />
      <div class="chart-foot">
        <span>组件探活为进程/端口级，不等价于业务功能自检</span>
        <span>{{ health?.updatedAt || '—' }}</span>
      </div>
    </el-card>
  </div>

  <el-dialog v-model="diagVisible" title="采集链路一键诊断" width="780px" top="7vh" destroy-on-close>
    <div class="diag-toolbar">
      <div class="diag-field">
        <label>诊断租户</label>
        <el-select v-model="diagTenant" style="width: 170px">
          <el-option v-for="t in realTenants" :key="t.value" :label="t.label" :value="t.value" />
        </el-select>
      </div>
      <div class="diag-field">
        <label>诊断采集器</label>
        <el-select v-model="selectedHost" clearable placeholder="自动选择首台采集器" style="width: 220px" :disabled="!collectors.length">
          <el-option v-for="c in collectors" :key="c.hostname" :label="`${c.hostname}（${c.tenant}）`" :value="c.hostname" />
        </el-select>
      </div>
      <el-button type="primary" :icon="Link" :loading="diagnosing" @click="runDiagnose">重新诊断</el-button>
    </div>

    <div v-if="diagnosing" class="diag-running">
      <span class="pulse" /> 正在按真实链路逐段探测，请稍候…
    </div>
    <div v-else-if="diagnosis" class="diag-result">
      <div class="diag-summary" :class="diagnosis.overall">
        <div class="overall">
          <span class="state-dot" :class="diagnosis.overall" />
          <b>{{ statusMeta[diagnosis.overall]?.text || diagnosis.overall }}</b>
          <span class="muted">耗时 {{ diagnosis.durationMs }} ms · {{ diagnosis.hostname || '未指定采集器' }}</span>
        </div>
        <div class="chips">
          <span class="chip ok">正常 {{ diagnosis.summary.ok }}</span>
          <span class="chip warn">警告 {{ diagnosis.summary.warn }}</span>
          <span class="chip fail">异常 {{ diagnosis.summary.fail }}</span>
        </div>
      </div>
      <div class="steps">
        <div v-for="(c, i) in diagnosis.checks" :key="c.key" class="step" :class="c.status">
          <div class="step-index">{{ i + 1 }}</div>
          <div class="step-body">
            <div class="step-title">
              <b>{{ c.title }}</b>
              <el-tag size="small" effect="light" :type="tagType(c.status)">{{ c.statusText }}</el-tag>
            </div>
            <div class="step-detail">{{ c.detail }}</div>
            <div v-if="c.status !== 'ok' && c.action" class="step-action">处理建议：{{ c.action }}</div>
          </div>
        </div>
      </div>
    </div>
    <el-empty v-else description="尚未执行诊断" :image-size="60" />

    <template #footer>
      <el-button @click="diagVisible = false">关闭</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.page { display: flex; flex-direction: column; gap: 12px; width: calc(100vw - 282px); max-width: 100%; min-width: 0; }
.page-head { background: #fff; border: 1px solid var(--color-border-1); border-radius: 4px; padding: 14px 18px; }
.breadcrumb { font-size: 12px; color: var(--color-text-3); }
.breadcrumb .sep { margin: 0 6px; }
.breadcrumb .cur { color: var(--color-text-2); }
.head-bar { display: flex; justify-content: space-between; align-items: flex-end; gap: 16px; margin-top: 8px; }
.title { font-size: 18px; font-weight: 600; color: var(--color-text-1); margin: 0; }
.desc { font-size: 13px; color: var(--color-text-3); margin: 4px 0 0; }
.head-actions { display: flex; gap: 8px; }
.stat-grid { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 12px; }
.stat-card { background: #fff; border: 1px solid var(--color-border-1); border-radius: 4px; padding: 14px 18px; min-width: 0; }
.stat-label { font-size: 13px; color: var(--color-text-3); }
.stat-value { display: flex; align-items: baseline; gap: 6px; margin-top: 8px; }
.stat-num { font-size: 26px; line-height: 1.1; font-weight: 600; color: #1F3A56; font-variant-numeric: tabular-nums; }
.stat-num.is-warn { color: #C9861A; }
.stat-unit { font-size: 13px; color: var(--color-text-3); }
.stat-foot { margin-top: 6px; font-size: 12px; color: var(--color-text-3); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.card { overflow: visible; }
.card :deep(.el-card__header) { padding: 12px 16px; border-bottom: 1px solid var(--color-border-1); }
.card :deep(.el-card__body) { padding: 12px 16px 14px; }
.card-head { display: flex; justify-content: space-between; align-items: center; gap: 12px; }
.card-title { font-size: 14px; font-weight: 600; color: var(--color-text-1); }
.card-meta { display: flex; align-items: center; gap: 14px; font-size: 12px; color: var(--color-text-3); flex-wrap: wrap; }
.card-meta b { color: var(--color-text-1); font-variant-numeric: tabular-nums; }
.hint { font-size: 12px; color: var(--color-text-3); }
.selected-hint { font-size: 12px; color: #0B5E63; background: #EAF7F5; border: 1px solid #CDE9E5; border-radius: 10px; padding: 2px 8px; }
.selected-hint b { font-weight: 600; }
.topo-head { display: flex; align-items: center; justify-content: space-between; gap: 12px; margin-bottom: 8px; flex-wrap: wrap; }
.attention-strip { display: flex; align-items: flex-start; gap: 10px; padding: 8px 10px; margin-bottom: 8px; background: #FFFBF2; border: 1px solid #F1DDBA; border-radius: 4px; font-size: 12px; }
.attention-label { flex: 0 0 auto; color: #8A5A12; font-weight: 600; }
.attention-list { display: flex; flex-wrap: wrap; gap: 6px 20px; min-width: 0; }
.attention-item { display: inline-flex; align-items: center; gap: 5px; color: #7A5A1E; line-height: 1.5; }
.attention-item b { color: #65470F; font-weight: 600; }
.legend { display: flex; gap: 14px; font-size: 12px; color: var(--color-text-2); }
.legend span { display: flex; align-items: center; gap: 5px; }
.legend-dot { width: 8px; height: 8px; border-radius: 50%; display: inline-block; }
.legend-dot.ok { background: #1f9d55; }
.legend-dot.warn { background: #d69e2e; }
.legend-dot.fail { background: #c53030; }
.legend-dot.unknown { background: #a0aec0; }
.topo-scroll { width: 100%; background: #FBFDFD; border: 1px solid var(--color-border-1); border-radius: 8px; overflow: hidden; }
.topo-svg { display: block; width: 100%; height: 540px; }
.tenant-lane { fill: rgba(3, 133, 126, .035); stroke: rgba(3, 133, 126, .30); stroke-width: 1; stroke-dasharray: 6 5; }
.tenant-tab rect { fill: #fff; stroke: rgba(3, 133, 126, .34); stroke-width: 1; filter: drop-shadow(0 2px 4px rgba(3, 133, 126, .08)); }
.tenant-tab-text { fill: #08766f; font-size: 10px; font-weight: 700; }
.tenant-tab-sub { fill: #7a8a9a; font-size: 9px; font-weight: 500; }
.topo-guides line { stroke: #D9E1E8; stroke-width: 1; stroke-dasharray: 4 5; }
.topo-guides text { fill: #8493A3; font-size: 10px; letter-spacing: .04em; }
.edge { fill: none; stroke-width: 1.8; opacity: .68; transition: opacity .18s ease, stroke-width .18s ease; }
.edge:hover { opacity: 1; stroke-width: 3; }
.edge.is-focus { opacity: 1; stroke-width: 2.6; }
.edge.is-muted { opacity: .07; stroke-width: 1; }
.flow-line {
  fill: none;
  stroke: rgba(255, 255, 255, .98);
  stroke-width: 2.6;
  stroke-dasharray: 10 90;
  stroke-dashoffset: 0;
  stroke-linecap: round;
  opacity: 0;
  pointer-events: none;
  animation: flowDash 6s linear infinite;
  animation-delay: var(--flow-delay);
  filter: drop-shadow(0 0 3px var(--flow-color));
}
@keyframes flowDash {
  0% { stroke-dashoffset: 0; opacity: 0; }
  8% { opacity: .95; }
  46% { stroke-dashoffset: -100; opacity: .95; }
  54%, 100% { stroke-dashoffset: -100; opacity: 0; }
}
.node { cursor: pointer; transition: opacity .18s ease; }
.node > circle:not(.node-ring):not(.node-halo) {
  stroke: #fff;
  stroke-width: 2.5;
  filter: drop-shadow(0 3px 4px rgba(15, 42, 74, .18));
  transition: stroke .18s ease, stroke-width .18s ease, filter .18s ease;
}
.node .node-ring { opacity: .10; filter: none; pointer-events: none; }
.node:hover > circle:not(.node-ring):not(.node-halo) { stroke: #0B3B66; stroke-width: 3; }
.node-label { fill: #263442; font-size: 10px; font-weight: 600; pointer-events: none; transition: fill .18s ease, font-weight .18s ease; }
.node-sub { fill: #8A98A8; font-size: 9px; pointer-events: none; }
.node-chip rect { fill: #EEFAF8; stroke: #CCE9E4; stroke-width: 1; }
.node-chip-text { fill: #0A7D74; font-size: 8.5px; font-weight: 700; pointer-events: none; }
.node.is-optional { opacity: .72; }
.node.is-optional .node-label { fill: #8B98A6; font-weight: 500; }
.node.is-optional .node-ring { opacity: .06; }
.node.is-source .node-label { fill: #145A56; font-weight: 700; }
.node.is-dimmed { opacity: .2; }
.node.is-related { opacity: 1; }
.node.is-related > circle:not(.node-ring):not(.node-halo) { stroke: #0B5E63; filter: drop-shadow(0 0 7px rgba(3, 133, 126, .4)); }
.node.is-active { opacity: 1; }
.node.is-active > circle:not(.node-ring):not(.node-halo) { stroke: #03857E; stroke-width: 3; filter: drop-shadow(0 0 10px rgba(3, 133, 126, .6)); }
.node.is-active .node-label { fill: #0B3B66; font-weight: 700; }
.node .node-halo { stroke: #03857E; stroke-width: 2; filter: none; animation: haloPulse 1.6s ease-in-out infinite; }
@keyframes haloPulse {
  0%, 100% { opacity: .3; }
  50% { opacity: 1; }
}
.chart-foot { display: flex; justify-content: space-between; gap: 12px; flex-wrap: wrap; margin-top: 8px; font-size: 12px; color: var(--color-text-3); }
.status-tag { display: inline-flex; align-items: center; gap: 5px; font-size: 12px; padding: 2px 8px; border-radius: 10px; }
.status-tag .dot { width: 6px; height: 6px; border-radius: 50%; display: inline-block; }
.status-tag--ok { background: #E8F7EE; color: #1F7A49; }
.status-tag--ok .dot { background: #1F7A49; }
.status-tag--warn { background: #FDF5E6; color: #95651B; }
.status-tag--warn .dot { background: #95651B; }
.status-tag--fail { background: #FDECEC; color: #A52A2A; }
.status-tag--fail .dot { background: #A52A2A; }
.health-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(300px, 1fr)); gap: 12px; }
.health-group { border: 1px solid var(--color-border-1); border-radius: 4px; overflow: hidden; background: #fff; }
.group-head { display: flex; align-items: center; gap: 8px; padding: 9px 12px; background: #F7F9FB; border-bottom: 1px solid var(--color-border-1); font-size: 13px; color: var(--color-text-1); }
.group-head b { font-weight: 600; }
.group-count { margin-left: auto; font-size: 12px; color: var(--color-text-3); font-variant-numeric: tabular-nums; }
.status-dot { width: 8px; height: 8px; border-radius: 50%; background: #a0aec0; }
.status-dot.ok { background: #1f9d55; }
.status-dot.warn { background: #d69e2e; }
.status-dot.fail { background: #c53030; }
.status-dot.unknown { background: #a0aec0; }
.health-rows { padding: 2px 0; }
.health-item { display: flex; align-items: flex-start; gap: 10px; padding: 8px 12px; border-bottom: 1px dashed var(--color-border-1); }
.health-item:last-child { border-bottom: 0; }
.health-main { flex: 1; min-width: 0; }
.health-name { display: flex; align-items: center; gap: 6px; font-size: 13px; font-weight: 500; color: var(--color-text-1); }
.state-dot { flex: 0 0 auto; width: 6px; height: 6px; border-radius: 50%; background: #a0aec0; }
.state-dot.ok { background: #1f9d55; }
.state-dot.warn { background: #d69e2e; }
.state-dot.fail { background: #c53030; }
.state-dot.unknown, .state-dot.skip { background: #a0aec0; }
.health-detail { margin-top: 3px; font-size: 12px; color: var(--color-text-3); line-height: 1.45; word-break: break-all; }
.health-reason { margin-top: 4px; padding: 3px 7px; border-left: 2px solid #D69E2E; background: #FFFBF2; border-radius: 0 2px 2px 0; font-size: 12px; line-height: 1.5; color: #8A5A12; word-break: break-all; }
.health-right { display: flex; flex-direction: column; align-items: flex-end; gap: 3px; flex: 0 0 auto; }
.latency { font-size: 11px; color: var(--color-text-3); font-variant-numeric: tabular-nums; }
.diag-toolbar { display: flex; align-items: flex-end; gap: 14px; padding-bottom: 12px; border-bottom: 1px solid var(--color-border-1); margin-bottom: 12px; flex-wrap: wrap; }
.diag-field { display: flex; flex-direction: column; gap: 6px; }
.diag-field label { font-size: 12px; color: var(--color-text-3); }
.diag-running { display: flex; align-items: center; gap: 8px; padding: 30px 6px; color: #53718e; font-size: 13px; }
.pulse { width: 9px; height: 9px; border-radius: 50%; background: #2c7bb6; animation: pulse 1.2s infinite; }
@keyframes pulse { 0%, 100% { opacity: .35; transform: scale(.85); } 50% { opacity: 1; transform: scale(1.15); } }
.diag-summary { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding: 12px 14px; border-radius: 4px; border: 1px solid var(--color-border-1); background: #F7F9FB; }
.diag-summary.warn { border-color: #F3DFB9; background: #FFFAF0; }
.diag-summary.fail { border-color: #F3C7C7; background: #FFF6F6; }
.overall { display: flex; align-items: center; gap: 8px; }
.overall .state-dot { width: 9px; height: 9px; }
.muted { color: var(--color-text-3); font-size: 12px; }
.chips { display: flex; gap: 8px; }
.chip { font-size: 12px; padding: 3px 9px; border-radius: 12px; }
.chip.ok { color: #1f7a49; background: #e8f7ee; }
.chip.warn { color: #95651b; background: #fdf5e6; }
.chip.fail { color: #a52a2a; background: #fdecec; }
.steps { margin-top: 12px; display: flex; flex-direction: column; gap: 8px; max-height: 55vh; overflow-y: auto; }
.step { display: flex; gap: 10px; padding: 10px 12px; border: 1px solid var(--color-border-1); border-left: 3px solid #1f9d55; border-radius: 4px; background: #fff; }
.step.warn { border-left-color: #d69e2e; }
.step.fail { border-left-color: #c53030; }
.step.skip { border-left-color: #a0aec0; }
.step-index { width: 20px; height: 20px; border-radius: 50%; background: #EEF4F9; color: #6F8499; font-size: 11px; display: flex; align-items: center; justify-content: center; flex: 0 0 auto; }
.step-body { flex: 1; min-width: 0; }
.step-title { display: flex; align-items: center; gap: 8px; }
.step-detail { margin-top: 4px; font-size: 12px; color: var(--color-text-2); line-height: 1.6; word-break: break-all; }
.step-action { margin-top: 4px; font-size: 12px; color: #94651c; }
@media (prefers-reduced-motion: reduce) {
  .flow-line { animation: none; opacity: 0; }
  .node .node-halo { animation: none; opacity: .8; }
}
@media (max-width: 1100px) {
  .page-head { padding: 12px 14px; }
  .head-bar { align-items: flex-start; }
  .card-meta { gap: 8px; }
  .stat-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .topo-svg { height: 420px; }
}
</style>
