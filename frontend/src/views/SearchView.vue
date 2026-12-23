<script setup>
import { ref, computed, onMounted, onBeforeUnmount, watch, nextTick } from 'vue'
import { useRoute } from 'vue-router'
import * as echarts from 'echarts'
import { ElMessage } from 'element-plus'
import { Search, RefreshLeft, Download, DocumentCopy, MagicStick } from '@element-plus/icons-vue'
import { useAppStore } from '../stores/app'
import {
  searchQuery, searchHistogram, searchPql, searchContext, closeSearchCursor,
  searchExportOptions, createSearchExport, listSearchExports,
  getSearchExport, cancelSearchExport, downloadSearchExport,
} from '../api/search'
import { nl2ppl } from '../api/ai'

const app = useAppStore()
const route = useRoute()

const QUICK = [
  { key: '1h', label: '近 1 小时', ms: 3600e3, interval: '1m' },
  { key: '1d', label: '近 1 天', ms: 86400e3, interval: '1h' },
  { key: '1w', label: '近 1 周', ms: 7 * 86400e3, interval: '1d' },
  { key: '1m', label: '近 1 月', ms: 30 * 86400e3, interval: '1d' },
  { key: '1y', label: '近 1 年', ms: 365 * 86400e3, interval: '1M' },
]
const quickKey = ref('1d')
// 自定义时间范围：开始/结束各一个独立日期时间选择器
const customStart = ref(null)
const customEnd = ref(null)
const customRange = computed(() => (customStart.value && customEnd.value ? [customStart.value, customEnd.value] : null))
const usingCustom = computed(() => quickKey.value === 'custom' && !!customRange.value)
const customRangeLabel = computed(() => {
  if (!usingCustom.value) return ''
  const f = (d) => {
    const dt = new Date(d)
    const p = (n) => String(n).padStart(2, '0')
    return `${dt.getFullYear()}-${p(dt.getMonth() + 1)}-${p(dt.getDate())} ${p(dt.getHours())}:${p(dt.getMinutes())}:${p(dt.getSeconds())}`
  }
  return `${f(customRange.value[0])} ~ ${f(customRange.value[1])}`
})

function quickDef() {
  return QUICK.find((x) => x.key === quickKey.value) || QUICK[1]
}
// 自定义区间按跨度自动选直方图粒度
function computeIntervalForSpan(ms) {
  const H = 3600e3, D = 86400e3
  if (ms <= 2 * H) return '5m'
  if (ms <= 12 * H) return '15m'
  if (ms <= 2 * D) return '1h'
  if (ms <= 7 * D) return '6h'
  return '1d'
}
const effectiveInterval = computed(() => {
  if (usingCustom.value) {
    const span = new Date(customRange.value[1]).getTime() - new Date(customRange.value[0]).getTime()
    return computeIntervalForSpan(span)
  }
  return quickDef().interval || '1h'
})
// x 轴时间格式：time=HH:MM，date=MM-DD，year=YYYY-MM
const timeFormatKey = computed(() => {
  if (usingCustom.value) {
    const span = new Date(customRange.value[1]).getTime() - new Date(customRange.value[0]).getTime()
    const D = 86400e3
    if (span > 60 * D) return 'year'
    if (span > 2 * D) return 'date'
    return 'time'
  }
  const k = quickKey.value
  if (k === '1y') return 'year'
  if (k === '1w' || k === '1m') return 'date'
  return 'time'
})

const splText = ref('')
const loading = ref(false)
const page = ref(1)
const jumpPage = ref('1')
const pageSize = ref(20)
watch(page, (p) => { jumpPage.value = String(p) })
// 结果表格可视高度：默认约 10 条（多行内容也能看全几行），随窗口高低自适应
const tableHeight = ref(700)
function calcTableHeight() {
  // 目标：默认一屏约 10 条。内容列按 2 行收敛、主机列单行省略后单条约 60px，
  // 故 640 起步；窗口更高时顺势加高，最多 880，避免把分页条顶出屏幕。
  tableHeight.value = Math.min(880, Math.max(640, window.innerHeight - 240))
}
function onPageSizeChange() { page.value = 1; jumpPage.value = '1'; doSearch() }

const tableData = ref([])
const total = ref(0)
const totalRelation = ref('eq')
const took = ref(0)
const selectedRows = ref([])
const hasNext = ref(false)
// 游标分页：page -> cursor 令牌；首次查询固定时间范围/过滤条件后，翻页只换游标。
let cursorTokens = {}
let latestCursor = ''
let latestCursorTenant = ''
let unmounted = false
let activeQuery = null

const totalDisplay = computed(() => {
  const n = Number(total.value || 0).toLocaleString('zh-CN')
  return totalRelation.value === 'gte' ? `≥ ${n}` : n
})
const totalPages = computed(() => {
  if (totalRelation.value !== 'eq') return null
  return Math.max(1, Math.ceil(Number(total.value || 0) / Number(pageSize.value || 20)))
})

const histogramBuckets = ref([])
const chartEl = ref(null)
let chart = null
const zoomRange = ref(null)

const FIELDS = [
  { key: 'time', label: '时间', fixed: true },
  { key: 'log_class', label: '日志类型' },
  { key: 'source_type', label: '来源类型' },
  { key: 'level', label: '级别' },
  { key: 'source', label: '来源' },
  { key: 'host', label: '主机' },
  { key: 'app', label: '应用' },
  { key: 'traceId', label: 'traceId' },
  { key: 'status', label: '状态' },
  { key: 'tenant', label: '租户' },
  { key: 'message', label: '内容', fixed: true },
  { key: 'raw', label: '原始日志' },
]
const visibleFields = ref(['time', 'log_class', 'level', 'source', 'host', 'message'])

// 日志类型枚举 → 中文/配色。log_class 是 v2.1 多类型采集的筛选主轴，
// 值域由 ingest-service log_schema.LOG_CLASSES 统一收敛，前端只做展示映射。
const LOG_CLASS_META = {
  system: { label: '系统', type: 'info' },
  middleware: { label: '中间件', type: 'warning' },
  database: { label: '数据库', type: 'danger' },
  business: { label: '业务', type: 'success' },
  network: { label: '网络', type: 'info' },
  container: { label: '容器', type: 'info' },
}
const logClassLabel = (c) => (LOG_CLASS_META[c]?.label || c || '-')
const logClassTag = (c) => LOG_CLASS_META[c]?.type || 'info'
// 没有 log_class 的历史数据（v2.0 及以前只有业务日志）按业务日志展示，避免出现空标签
const logClassOf = (r) => r.log_class || (r.source ? 'business' : '')
const isVisible = (k) => visibleFields.value.includes(k)
const toggleField = (k) => {
  const f = FIELDS.find((x) => x.key === k)
  if (!f || f.fixed) return
  const i = visibleFields.value.indexOf(k)
  if (i >= 0) visibleFields.value.splice(i, 1)
  else visibleFields.value.push(k)
}
const fieldCoverage = (k) => {
  if (!tableData.value.length) return 0
  return tableData.value.filter((r) => r[k] !== undefined && r[k] !== null && r[k] !== '').length
}

const drawerVisible = ref(false)
const currentRow = ref(null)

// 上下文日志（原始日志上/下各 N 条）
const ctxBefore = ref([])
const ctxAfter = ref([])
const ctxLoading = ref(false)
// 上下文日志统一成可读单行：缺失的 source/host 不显示 null 占位。
function composeLogLine(r) {
  if (!r) return ''
  const prefix = [r.time, r.level, r.source, r.host ? `[${r.host}]` : ''].filter(Boolean).join(' ')
  return [prefix, r.message].filter(Boolean).join(' ')
}
const rawLog = computed(() => {
  const r = currentRow.value
  if (!r) return ''
  // 原封不动展示采集到的原文：K8s 容器日志在 log（CRI 原文，含多行堆栈），
  // 传统 syslog/app_log 在 raw。两者都没有才退化为正文/合成行。
  return r.log || r.raw || r.message || composeLogLine(r)
})
// 上下文条目同样取采集原文
function ctxLine(c) {
  // 结构化日志优先展示摘要（含路径/状态/耗时/发起方），原始行只在没有摘要时兜底
  return c.summary || c.log || c.raw || composeLogLine(c)
}

// PQL（管道语法）结果
const pqlResult = ref(null)
const pqlCols = ref([])
const pqlRows = ref([])
// PPL 结果列名 → 中文：脚本侧返回的是字段名（tenant / level / count()），表格里按业务语义展示。
// tenant 是平台虚拟维度（租户），值已由检索网关换回租户中文名，所以这里只需改列头。
const PPL_COL_LABELS = {
  tenant: '租户', tenant_id: '租户', level: '级别', source: '来源', host: '主机',
  status: '状态', traceId: 'traceId', message: '内容', raw: '原始日志', log: '日志原文',
  log_class: '日志类型', source_type: '来源类型', app: '应用', instance: '实例',
  facility: '设施', severity: '严重度', ingested_at: '入库时间', collector_id: '采集器',
  '@timestamp': '时间', 'count()': '条数', 'count(*)': '条数',
}
const pplColLabel = (c) => PPL_COL_LABELS[c] || c
// 长文本字段不截断：直接在单元格内换行展示，不再依赖悬浮提示。
const PPL_LONG_COLS = new Set(['message', 'raw', 'log', 'content', 'body', 'msg', 'error', 'exception', 'stack'])
function isPplLongCol(c) {
  return PPL_LONG_COLS.has(String(c || '').toLowerCase())
}
function pplColMinWidth(c) {
  if (isPplLongCol(c)) return 320
  if (c === '@timestamp') return 180
  if (c === 'traceId') return 150
  if (String(c).startsWith('count')) return 80
  return 110
}
const pqlLoading = ref(false)

// PPL 结果的空列治理：某列在当前结果集里没有任何值时，表格与详情都不展示。
// 数据并没有丢——「复制整行 JSON」仍然包含全部字段，便于排查字段缺失。
function hasValue(v) {
  if (v === null || v === undefined || v === '') return false
  if (Array.isArray(v)) return v.length > 0
  if (typeof v === 'object') return Object.keys(v).length > 0
  return true
}
const pplVisibleCols = computed(() => {
  if (!pqlRows.value.length) return pqlCols.value
  return pqlCols.value.filter((c) => pqlRows.value.some((r) => hasValue(r[c])))
})
const pplHiddenCount = computed(() => pqlCols.value.length - pplVisibleCols.value.length)

// 是否为 PPL 模式：输入含管道符 | 即由服务端把 PPL 翻译成 DSL 再查 Elasticsearch
const isPql = computed(() => /\|/.test(splText.value))

const CHIPS = [
  'log_class:system',
  'log_class:database',
  'level:ERROR',
  'status>=500',
  "source=logs-i6000 | stats count() by log_class, level",
]

function intervalMs(iv) {
  const m = { m: 60000, h: 3600000, d: 86400000, M: 30 * 86400000 }
  const u = iv.slice(-1)
  const n = parseInt(iv.slice(0, -1) || '1', 10)
  return (m[u] || m.h) * n
}

function buildTimeRange() {
  if (zoomRange.value) return zoomRange.value
  if (usingCustom.value) {
    const [from, to] = customRange.value
    return { from: new Date(from).toISOString(), to: new Date(to).toISOString() }
  }
  const q = quickDef()
  const to = new Date()
  const from = new Date(to.getTime() - q.ms)
  return { from: from.toISOString(), to: to.toISOString() }
}

function parseSpl(raw) {
  const text = (raw || '').trim()
  const filters = {}
  if (!text) return { filters }
  let m
  // 日志类型 / 来源类型 / 应用：多类型采集后按分类收窄的主入口
  if ((m = text.match(/\b(log_class|logClass|日志类型)\s*[:=]\s*([\w\-]+)/i))) filters.logClass = m[2].toLowerCase()
  if ((m = text.match(/\b(source_type|sourceType|来源类型)\s*[:=]\s*([\w\-]+)/i))) filters.sourceType = m[2].toLowerCase()
  if ((m = text.match(/\bapp\s*[:=]\s*([\w.\-]+)/i))) filters.app = m[1]
  if ((m = text.match(/\blevel\s*:\s*(DEBUG|INFO|WARN|ERROR|FATAL)/i))) filters.level = m[1].toUpperCase()
  if ((m = text.match(/\bsource\s*:\s*([\w.\-]+)/i))) filters.source = m[1]
  if ((m = text.match(/\bhost\s*:\s*([\w.\-]+)/i))) filters.host = m[1]
  if ((m = text.match(/\btraceId\s*:\s*([\w]+)/i))) filters.traceId = m[1]
  if ((m = text.match(/\bstatus\s*(>=|<=|>|<|=)\s*(\d+)/i))) {
    const op = m[1]
    const v = parseInt(m[2], 10)
    if (op === '>=') filters.statusGte = v
    else if (op === '<=') filters.statusLte = v
    else if (op === '>') filters.statusGte = v + 1
    else if (op === '<') filters.statusLte = v - 1
    else filters.status = v
  }
  let kw = text
    .replace(/\b(log_class|logClass|日志类型|source_type|sourceType|来源类型|app)\s*[:=]\s*[\w.\-]+/gi, ' ')
    .replace(/\b(level|source|host|traceId|status)\s*[:><=]+\s*[\w.\-]+/gi, ' ')
    .replace(/\b(AND|OR)\b/gi, ' ')
    .replace(/\s+/g, ' ')
    .trim()
  if (kw) filters.keyword = kw
  return { filters }
}

function buildQueryConditions() {
  return {
    tenant: app.tenant,
    timeRange: buildTimeRange(),
    filters: parseSpl(splText.value).filters,
  }
}

async function runQuery(options = {}) {
  const fresh = !!options.fresh
  const prevCursor = fresh ? (cursorTokens[page.value] || '') : ''
  const query = fresh ? buildQueryConditions() : (activeQuery || buildQueryConditions())
  if (fresh) {
    activeQuery = query
    page.value = 1
    jumpPage.value = '1'
    cursorTokens = {}
    latestCursor = ''
    latestCursorTenant = ''
    hasNext.value = false
  }
  const targetPage = fresh ? 1 : Number(options.page || page.value)
  const payload = {
    ...query,
    page: targetPage,
    pageSize: pageSize.value,
    cursorMode: true,
  }
  if (options.cursor) payload.cursor = options.cursor
  if (fresh && prevCursor) payload.closeCursor = prevCursor
  loading.value = true
  try {
    const [q, h] = await Promise.all([
      searchQuery(payload),
      fresh ? searchHistogram({ ...query, interval: effectiveInterval.value }) : Promise.resolve(null),
    ])
    tableData.value = q.hits || []
    total.value = Number(q.total || 0)
    totalRelation.value = q.totalRelation || 'eq'
    took.value = q.took_ms
    page.value = Number(q.page || targetPage)
    hasNext.value = !!q.hasNext
    if (q.cursor) {
      cursorTokens[page.value] = q.cursor
      latestCursor = q.cursor
      latestCursorTenant = q.tenant || app.tenant
    }
    if (q.nextCursor) cursorTokens[page.value + 1] = q.nextCursor
    else delete cursorTokens[page.value + 1]
    if (unmounted) {
      closeSearchCursor(q.cursor || q.nextCursor, q.tenant || app.tenant)
      return true
    }
    if (h) histogramBuckets.value = h.buckets
    return true
  } catch (e) {
    if (e.response?.status === 410) {
      cursorTokens = {}
      latestCursor = ''
      latestCursorTenant = ''
      hasNext.value = false
      ElMessage.warning(e.response?.data?.detail || '分页游标已过期，请重新点击查询')
    } else {
      ElMessage.error('检索失败：' + (e.response?.data?.detail || e.message))
    }
    return false
  } finally {
    loading.value = false
  }
}

async function gotoPage(target) {
  if (loading.value) return
  const prev = page.value
  // 优先用目标页令牌（O(1) 翻页）；跨页跳转后中间页没有令牌时，
  // 用当前页令牌 + 目标页码让服务端在同一 PIT 上 seek。
  const cursor = cursorTokens[target] || cursorTokens[prev]
  if (!cursor) {
    ElMessage.warning('分页游标已失效，请重新点击查询')
    return
  }
  page.value = target
  const ok = await runQuery({ cursor, page: target })
  if (!ok) page.value = prev
}

async function goPrevPage() {
  if (page.value <= 1 || loading.value) return
  await gotoPage(page.value - 1)
}

async function goNextPage() {
  if (!hasNext.value || loading.value) return
  await gotoPage(page.value + 1)
}

async function jumpToPage() {
  if (loading.value) return
  const raw = String(jumpPage.value ?? '').trim()
  if (!/^\d+$/.test(raw)) {
    ElMessage.warning('请输入正确的页码')
    jumpPage.value = String(page.value)
    return
  }
  const target = Number(raw)
  if (!Number.isSafeInteger(target) || target < 1 || target > 2147483647) {
    ElMessage.warning('请输入正确的页码')
    jumpPage.value = String(page.value)
    return
  }
  if (totalPages.value && target > totalPages.value) {
    ElMessage.warning(`页码超出范围，当前共 ${totalPages.value} 页`)
    jumpPage.value = String(page.value)
    return
  }
  if (target === page.value) {
    jumpPage.value = String(page.value)
    return
  }
  await gotoPage(target)
}

async function runPql() {
  pqlLoading.value = true
  pqlResult.value = null
  try {
    // PPL 与关键字检索共用页面时间范围：否则 stats 会扫全量，统计结果与直方图对不上
    const res = await searchPql({
      pql: splText.value,
      tenant: app.tenant,
      timeRange: buildTimeRange(),
    })
    pqlResult.value = res
    pqlCols.value = (res.schema || []).map((s) => s.name)
    pqlRows.value = (res.datarows || []).map((r) => {
      const o = {}
      ;(res.schema || []).forEach((s, i) => {
        o[s.name] = r[i]
      })
      return o
    })
  } catch (e) {
    ElMessage.error('PQL 执行失败：' + (e.response?.data?.detail || e.message))
  } finally {
    pqlLoading.value = false
  }
}

async function doSearch() {
  if (isPql.value) await runPql()
  else await runQuery({ fresh: true })
}

// ---- PPL 结果单行详情 ----
// PPL 返回的是 schema + datarows 的扁平结构，字段集合由查询语句决定（可能是原始日志行，
// 也可能是 stats 聚合结果），所以详情按当前结果的列动态渲染，不套死日志字段模型。
const pplDetailVisible = ref(false)
const pplDetailRow = ref(null)
const pplRawLog = computed(() => {
  const r = pplDetailRow.value
  if (!r) return ''
  return r.log || r.raw || ''
})
// 原始日志缺失时（部分业务日志只有解析后的 message）退回正文，详情不留空
const pplBodyText = computed(() => pplRawLog.value || pplDetailRow.value?.message || '')

function fmtLocalTime(d) {
  const p = (n, w = 2) => String(n).padStart(w, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} `
    + `${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}.${p(d.getMilliseconds(), 3)}`
}
// Elasticsearch 的 @timestamp 是 UTC 文本（形如 2026-11-22 07:33:07.451，不带时区）。
// 直接 new Date() 会按浏览器本地时区解释，导致比原始日志少 8 小时；这里统一按 UTC 解析。
function parsePplTimestamp(v) {
  if (typeof v === 'number') return v
  if (v === null || v === undefined || v === '') return null
  let s = String(v).trim()
  if (/^\d{4}-\d{2}-\d{2}[ T]\d{2}:\d{2}:\d{2}(\.\d+)?$/.test(s)) {
    s = s.replace(' ', 'T') + 'Z'
  }
  const ms = Date.parse(s)
  return Number.isNaN(ms) ? null : ms
}
function fmtPplValue(key, v) {
  if (v === null || v === undefined || v === '') return '—'
  if (key === '@timestamp') {
    const ms = parsePplTimestamp(v)
    if (ms !== null) return `${fmtLocalTime(new Date(ms))}（本地）`
  }
  if (typeof v === 'object') return JSON.stringify(v)
  return String(v)
}
// 表格单元格：@timestamp 统一按本地时区展示；Elasticsearch 返回的是 UTC 文本，
// 直接渲染会比时间选择器少 8 小时，看起来像超出了检索范围。
function fmtPplCell(key, v) {
  if (v === null || v === undefined || v === '') return '—'
  if (key === '@timestamp') {
    const ms = parsePplTimestamp(v)
    if (ms !== null) return fmtLocalTime(new Date(ms))
  }
  if (typeof v === 'object') return JSON.stringify(v)
  return String(v)
}
const pplDetailEntries = computed(() => {
  const r = pplDetailRow.value
  if (!r) return []
  return pplVisibleCols.value.map((k) => ({ key: k, label: pplColLabel(k), value: fmtPplValue(k, r[k]) }))
})

function openPplDetail(row) {
  if (!row) return
  // PPL 行只有 @timestamp，没有普通检索行里的 ts；转成 UTC ISO 后复用同一套上下文接口。
  const ms = parsePplTimestamp(row.ts ?? row['@timestamp'] ?? row.time)
  const anchor = {
    ...row,
    ts: ms === null ? null : new Date(ms).toISOString(),
    time: row.time || (ms === null ? row['@timestamp'] : fmtLocalTime(new Date(ms))),
  }
  currentRow.value = anchor
  pplDetailRow.value = anchor
  pplDetailVisible.value = true
  loadContext(anchor)
}
async function copyPplRow() {
  const row = pplDetailRow.value
  if (!row) return
  const payload = {}
  pqlCols.value.forEach((k) => { payload[k] = row[k] })
  try {
    await navigator.clipboard.writeText(JSON.stringify(payload, null, 2))
    ElMessage.success('已复制整行 JSON')
  } catch {
    ElMessage.warning('复制失败，请手动选择字段')
  }
}
async function copyPplRaw() {
  if (!pplBodyText.value) return
  try {
    await navigator.clipboard.writeText(pplBodyText.value)
    ElMessage.success('已复制原文')
  } catch {
    ElMessage.warning('复制失败，请手动选择原文')
  }
}

function onChip(text) {
  splText.value = text
  doSearch()
}

function resetAll() {
  splText.value = ''
  zoomRange.value = null
  pqlResult.value = null
  page.value = 1
  doSearch()
}

// ---- 智能检索弹窗：自然语言 → PPL ----
const aiDialogVisible = ref(false)
const nlQuestion = ref('')
const nlPpl = ref('')
const nlLoading = ref(false)
const nlResult = ref(null)
const nlError = ref(null)

const AI_MAX_LEN = 500
const AI_EXAMPLES = ['查询最近 10 分钟的错误日志', '按级别统计最近 1 小时']
// 显示层按管道符拆行（贴近原型的多行排版）；复制与执行仍用原始 nlPpl
const aiPplParts = computed(() => (nlPpl.value ? nlPpl.value.split(/\s+\|\s+/) : []))
const aiPplDisplay = computed(() => aiPplParts.value.join('\n| '))
const aiPipeCount = computed(() => aiPplParts.value.length)

// 本次生成实际采用的租户：租户由请求上下文决定，不写进 PPL，所以必须显式告诉用户
const nlTenantLabel = computed(() => {
  const code = nlResult.value?.tenant
  if (!code) return ''
  if (code === 'all' || code === '*') return '全部租户'
  const hit = (app.tenants || []).find((t) => t.value === code)
  return hit ? hit.label : code
})

function openAiDialog() {
  aiDialogVisible.value = true
}

function closeAiDialog() {
  aiDialogVisible.value = false
}

async function generateNl() {
  const q = nlQuestion.value.trim()
  if (!q) return ElMessage.warning('请输入要检索的自然语言')
  nlLoading.value = true
  nlError.value = null
  nlResult.value = null
  nlPpl.value = ''
  try {
    // 不指定 provider_id：后端自动取默认/首个已启用模型，检索页无需再配一遍
    const r = await nl2ppl({ question: q, tenant: app.tenant || 'i6000' })
    nlResult.value = r
    if (!r.ok) {
      nlError.value = {
        title: `生成失败（${r.stage}）：${r.error}`,
        detail: [r.detail, r.hint].filter(Boolean).join(' · '),
      }
      return
    }
    nlPpl.value = r.ppl
  } catch (e) {
    nlError.value = { title: '转换失败', detail: e.response?.data?.detail || e.message }
  } finally {
    nlLoading.value = false
  }
}

async function copyNlPpl() {
  if (!nlPpl.value) return
  try { await navigator.clipboard.writeText(nlPpl.value); ElMessage.success('PPL 已复制') }
  catch { ElMessage.warning('复制失败，请手动选中语句') }
}

function fillAndRun() {
  if (!nlPpl.value) return
  splText.value = nlPpl.value
  const tr = nlResult.value?.timeRange
  if (tr) {
    customStart.value = new Date(tr.from)
    customEnd.value = new Date(tr.to)
    quickKey.value = 'custom'
  }
  zoomRange.value = null
  page.value = 1
  aiDialogVisible.value = false
  nextTick(() => doSearch())
}

function onChartClick(params) {
  const b = histogramBuckets.value[params?.dataIndex]
  if (!b) return
  const toMs = new Date(b.time).getTime() + intervalMs(effectiveInterval.value)
  zoomRange.value = { from: b.time, to: new Date(toMs).toISOString() }
  page.value = 1
  doSearch()
}
function onQuickChange() {
  if (quickKey.value !== 'custom') {
    customStart.value = null
    customEnd.value = null
  }
  page.value = 1
  doSearch()
}
function onCustomChange() {
  if (customStart.value && customEnd.value) {
    quickKey.value = 'custom'
  } else {
    quickKey.value = '1d'
  }
  page.value = 1
  doSearch()
}
function clearCustomRange() {
  customStart.value = null
  customEnd.value = null
  quickKey.value = '1d'
  page.value = 1
  doSearch()
}
function resetZoom() {
  if (!zoomRange.value) return
  zoomRange.value = null
  doSearch()
}

function levelTagType(level) {
  if (level === 'ERROR' || level === 'FATAL') return 'danger'
  if (level === 'WARN') return 'warning'
  if (level === 'INFO' || level === 'DEBUG') return 'success'
  return 'info'
}

function openDetail(row) {
  currentRow.value = row
  drawerVisible.value = true
  loadContext(row)
  // 若"更多上下文"框正开着，随锚点切换同步重载
  if (moreVisible.value) openMore()
}
async function loadContext(row) {
  ctxBefore.value = []
  ctxAfter.value = []
  if (!row || !row.ts) return
  ctxLoading.value = true
  try {
    const req = {
      tenant: app.tenant,
      time: row.ts,
      before: 2,
      after: 2,
    }
    // 与「更多上下文日志」保持同一口径：默认跨来源，勾选「仅同来源」时按 source 过滤
    if (moreSameSource.value && row.source) req.source = row.source
    const res = await searchContext(req)
    ctxBefore.value = res.before || []
    ctxAfter.value = res.after || []
  } catch (e) {
    ElMessage.error('上下文加载失败：' + (e.response?.data?.detail || e.message))
  } finally {
    ctxLoading.value = false
  }
}
// 点击上下文中的某条日志，切换为当前详情并重新加载其上下文
function openContext(row) {
  openDetail(row)
}

// ---- 更多上下文日志框：锚点高亮 + 滚动到边缘按需追加 ----
// /context 以锚点时间为界取前 before / 后 after 条，扩大条数即可幂等地"加载更多"，
// 无需游标，也不会出现同毫秒日志的重复或遗漏。
const MORE_PAGE = 20
const MORE_MAX = 200
const moreVisible = ref(false)
const moreBody = ref(null)
const moreLines = ref([]) // 时间正序：[更早 ...] → 锚点 → [更晚 ...]
const moreLoading = ref(false)
const moreBeforeCount = ref(MORE_PAGE)
const moreAfterCount = ref(MORE_PAGE)
const moreBeforeEnd = ref(false)
const moreAfterEnd = ref(false)
// 默认按同来源展示：跨来源里混着其它服务的日志，和详情抽屉的口径容易对不上
const moreSameSource = ref(true)

function moreLine(c) {
  return c.log || c.raw || composeLogLine(c)
}

async function fetchMoreLines() {
  const row = currentRow.value
  if (!row || !row.ts) return
  const req = {
    tenant: app.tenant,
    time: row.ts,
    before: moreBeforeCount.value,
    after: moreAfterCount.value,
  }
  if (moreSameSource.value && row.source) req.source = row.source
  const res = await searchContext(req)
  const before = res.before || []
  const after = res.after || []
  // 返回不足请求条数 → 该方向已无更多日志
  moreBeforeEnd.value = before.length < moreBeforeCount.value || moreBeforeCount.value >= MORE_MAX
  moreAfterEnd.value = after.length < moreAfterCount.value || moreAfterCount.value >= MORE_MAX
  moreLines.value = [
    ...before.map((c) => ({ ...c, _anchor: false })),
    { ...row, raw: rawLog.value, _anchor: true },
    ...after.map((c) => ({ ...c, _anchor: false })),
  ]
}

function scrollToAnchor() {
  const el = moreBody.value
  const a = el?.querySelector('.more-line--anchor')
  if (!el || !a) return
  const top = a.getBoundingClientRect().top - el.getBoundingClientRect().top + el.scrollTop
  el.scrollTop = top - el.clientHeight / 2 + a.clientHeight / 2
}

async function openMore() {
  if (!currentRow.value?.ts) return
  moreBeforeCount.value = MORE_PAGE
  moreAfterCount.value = MORE_PAGE
  moreBeforeEnd.value = false
  moreAfterEnd.value = false
  moreLines.value = []
  moreVisible.value = true
  moreLoading.value = true
  try {
    await Promise.all([fetchMoreLines(), loadContext(currentRow.value)])
    await nextTick()
    scrollToAnchor()
  } catch (e) {
    ElMessage.error('更多上下文加载失败：' + (e.response?.data?.detail || e.message))
  } finally {
    moreLoading.value = false
  }
}

// 向上滚到顶 / 向下滚到底各追加一页；before 段插在顶部，需补偿新增高度才能停住不跳
async function loadMore(dir) {
  if (moreLoading.value) return
  if (dir === 'before' && (moreBeforeEnd.value || moreBeforeCount.value >= MORE_MAX)) return
  if (dir === 'after' && (moreAfterEnd.value || moreAfterCount.value >= MORE_MAX)) return
  const el = moreBody.value
  if (!el) return
  const oldH = el.scrollHeight
  const oldTop = el.scrollTop
  moreLoading.value = true
  if (dir === 'before') moreBeforeCount.value += MORE_PAGE
  else moreAfterCount.value += MORE_PAGE
  try {
    await fetchMoreLines()
    await nextTick()
    el.scrollTop = dir === 'before' ? oldTop + (el.scrollHeight - oldH) : oldTop
  } catch (e) {
    ElMessage.error('加载更多失败：' + (e.response?.data?.detail || e.message))
  } finally {
    moreLoading.value = false
  }
}

function onMoreScroll(e) {
  const el = e.target
  if (moreLoading.value) return
  if (el.scrollTop <= 8) loadMore('before')
  else if (el.scrollTop + el.clientHeight >= el.scrollHeight - 8) loadMore('after')
}

async function onSameSourceChange() {
  moreBeforeCount.value = MORE_PAGE
  moreAfterCount.value = MORE_PAGE
  moreBeforeEnd.value = false
  moreAfterEnd.value = false
  moreLoading.value = true
  try {
    await fetchMoreLines()
    await nextTick()
    scrollToAnchor()
  } catch (e) {
    ElMessage.error('切换失败：' + (e.response?.data?.detail || e.message))
  } finally {
    moreLoading.value = false
  }
}

async function copyTraceId() {
  try {
    await navigator.clipboard.writeText(currentRow.value?.traceId || '')
    ElMessage.success('已复制 traceId')
  } catch {
    ElMessage.error('复制失败')
  }
}

function onSelectionChange(rows) {
  selectedRows.value = rows
}
function exportSelected() {
  if (!selectedRows.value.length) {
    ElMessage.warning('请先勾选日志')
    return
  }
  const header = ['time', 'log_class', 'source_type', 'level', 'source', 'host', 'app', 'traceId', 'status', 'message']
  const lines = selectedRows.value.map((r) => header.map((h) => `"${(r[h] ?? '').toString().replace(/"/g, '""')}"`).join(','))
  const csv = [header.join(','), ...lines].join('\n')
  const blob = new Blob(['\ufeff' + csv], { type: 'text/csv;charset=utf-8' })
  const a = document.createElement('a')
  a.href = URL.createObjectURL(blob)
  a.download = 'logs-export.csv'
  a.click()
  URL.revokeObjectURL(a.href)
  ElMessage.success(`已导出 ${selectedRows.value.length} 条`)
}
function copyStatement() {
  const stmt = splText.value || '（无检索条件）'
  navigator.clipboard?.writeText(stmt)
  ElMessage.success('已复制检索语句')
}
// ---- 异步日志导出 ----
const exportDialogVisible = ref(false)
const exportTask = ref(null)
const exportConfirm = ref(null)
const exportTasks = ref([])
const exportOptions = ref({ maxRows: 50000, ttlHours: 24, maxActivePerTenant: 2, maxActivePerUser: 1 })
const exportCreating = ref(false)
const exportListLoading = ref(false)
const exportError = ref('')
let exportPoll = null

const EXPORT_STATUS = {
  pending: { label: '排队中', type: 'info' },
  running: { label: '导出中', type: 'warning' },
  succeeded: { label: '已完成', type: 'success' },
  failed: { label: '失败', type: 'danger' },
  cancelled: { label: '已取消', type: 'info' },
  expired: { label: '已过期', type: 'info' },
}
const exportStatusLabel = (s) => EXPORT_STATUS[s]?.label || s || '-'
const exportStatusType = (s) => EXPORT_STATUS[s]?.type || 'info'
const exportTaskIsActive = (t) => !!t && ['pending', 'running'].includes(t.status)
const exportPercent = computed(() => {
  const t = exportTask.value
  if (!t) return 0
  if (t.status === 'succeeded') return 100
  if (t.status === 'failed' || t.status === 'cancelled' || t.status === 'expired') return 100
  return t.total > 0 ? Math.min(99, Math.round((Number(t.processed || 0) / Number(t.total)) * 100)) : 0
})
const formatExportTime = (ms) => (ms ? new Date(ms).toLocaleString('zh-CN', { hour12: false }) : '—')
const formatBytes = (n) => {
  const v = Number(n || 0)
  if (v < 1024) return `${v} B`
  if (v < 1024 * 1024) return `${(v / 1024).toFixed(1)} KB`
  return `${(v / 1024 / 1024).toFixed(2)} MB`
}

function stopExportPolling() {
  if (exportPoll) {
    clearInterval(exportPoll)
    exportPoll = null
  }
}

async function errorText(e) {
  const data = e?.response?.data
  if (data instanceof Blob) {
    try {
      const text = await data.text()
      try {
        return JSON.parse(text)?.detail || text || '操作失败'
      } catch {
        return text || '操作失败'
      }
    } catch {
      return e?.message || '操作失败'
    }
  }
  return data?.detail || e?.message || '操作失败'
}

function upsertExportTask(task) {
  if (!task?.taskId) return
  const i = exportTasks.value.findIndex((x) => x.taskId === task.taskId)
  if (i >= 0) exportTasks.value.splice(i, 1, task)
  else exportTasks.value.unshift(task)
}

function applyExportOptions(res) {
  if (!res) return
  exportOptions.value = {
    maxRows: Number(res.maxRows || exportOptions.value.maxRows),
    ttlHours: Number(res.ttlHours || exportOptions.value.ttlHours),
    maxActivePerTenant: Number(res.maxActivePerTenant || exportOptions.value.maxActivePerTenant),
    maxActivePerUser: Number(res.maxActivePerUser || exportOptions.value.maxActivePerUser),
  }
}

function startExportPolling(taskId) {
  stopExportPolling()
  if (!taskId) return
  exportPoll = setInterval(async () => {
    if (!exportDialogVisible.value) {
      stopExportPolling()
      return
    }
    try {
      const task = await getSearchExport(taskId)
      exportTask.value = task
      upsertExportTask(task)
      if (!exportTaskIsActive(task)) {
        stopExportPolling()
        loadExportTasks(false)
      }
    } catch (e) {
      stopExportPolling()
      exportError.value = await errorText(e)
    }
  }, 1500)
}

async function loadExportTasks(showLoading = true) {
  if (showLoading) exportListLoading.value = true
  try {
    const res = await listSearchExports({ tenant: app.tenant, limit: 10 })
    exportTasks.value = res.items || []
    applyExportOptions(res)
  } catch (e) {
    if (!exportError.value) exportError.value = await errorText(e)
  } finally {
    exportListLoading.value = false
  }
}

function formatExportRangePoint(value) {
  const t = typeof value === 'number' ? value : Date.parse(value)
  return Number.isFinite(t) ? new Date(t).toLocaleString('zh-CN', { hour12: false }) : '—'
}

function describeExportFilters(filters) {
  const f = filters || {}
  const rows = []
  const add = (label, value) => {
    if (value !== undefined && value !== null && String(value).trim() !== '') {
      rows.push({ label, value: String(value) })
    }
  }
  add('关键词', f.keyword)
  add('日志类型', f.logClass)
  add('来源类型', f.sourceType)
  add('级别', f.level)
  add('来源', f.source)
  add('主机', f.host)
  add('应用', f.app)
  add('traceId', f.traceId)
  if (f.status !== undefined && f.status !== null) add('状态', `= ${f.status}`)
  if (f.statusGte !== undefined && f.statusGte !== null) add('状态', `>= ${f.statusGte}`)
  if (f.statusLte !== undefined && f.statusLte !== null) add('状态', `<= ${f.statusLte}`)
  return rows
}

function onExport() {
  if (isPql.value) {
    ElMessage.warning('PPL 分析模式暂不支持导出结果，请切回日志检索模式')
    return
  }
  if (!Number(total.value || 0)) {
    ElMessage.warning('当前筛选条件未命中日志')
    return
  }
  const timeRange = buildTimeRange()
  const parsed = parseSpl(splText.value)
  stopExportPolling()
  exportTask.value = null
  exportError.value = ''
  exportConfirm.value = {
    tenant: app.tenant,
    timeRange,
    filters: parsed.filters,
    spl: (splText.value || '').trim(),
    fromText: formatExportRangePoint(timeRange.from),
    toText: formatExportRangePoint(timeRange.to),
    filterRows: describeExportFilters(parsed.filters),
    totalText: totalDisplay.value,
  }
  exportDialogVisible.value = true
  loadExportTasks()
}

async function confirmExport() {
  const req = exportConfirm.value
  if (!req || exportCreating.value) return
  exportCreating.value = true
  exportError.value = ''
  try {
    const task = await createSearchExport({
      tenant: req.tenant,
      timeRange: req.timeRange,
      filters: req.filters,
    })
    exportConfirm.value = null
    exportTask.value = task
    upsertExportTask(task)
    startExportPolling(task.taskId)
  } catch (e) {
    exportError.value = await errorText(e)
    const active = exportTasks.value.find((t) => exportTaskIsActive(t))
    if (active) {
      exportConfirm.value = null
      exportTask.value = active
      startExportPolling(active.taskId)
    }
  } finally {
    exportCreating.value = false
  }
}

async function cancelExport(task) {
  if (!task?.taskId) return
  try {
    const next = await cancelSearchExport(task.taskId)
    upsertExportTask(next)
    if (exportTask.value?.taskId === next.taskId) {
      exportTask.value = next
      stopExportPolling()
    }
    ElMessage.success('已取消导出任务')
  } catch (e) {
    ElMessage.error('取消失败：' + await errorText(e))
  }
}

async function downloadExport(task) {
  if (!task?.taskId || task.status !== 'succeeded') {
    ElMessage.warning('导出尚未完成')
    return
  }
  try {
    const res = await downloadSearchExport(task.taskId)
    const blob = new Blob([res.data], { type: 'text/csv;charset=utf-8' })
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = task.fileName || `ruilog-logs-${task.taskId}.csv`
    document.body.appendChild(a)
    a.click()
    a.remove()
    URL.revokeObjectURL(url)
    ElMessage.success('已开始下载')
  } catch (e) {
    ElMessage.error('下载失败：' + await errorText(e))
  }
}

function renderChart() {
  if (!chart) return
  const buckets = histogramBuckets.value
  // x 轴标签按时间范围自适应：时/天→HH:MM，周/月→MM-DD，年→YYYY-MM
  const fmt = (t) => {
    if (timeFormatKey.value === 'year') return (t || '').slice(0, 7)
    if (timeFormatKey.value === 'date') return (t || '').slice(5, 10)
    return (t || '').slice(11, 16)
  }
  chart.setOption({
    grid: { left: 44, right: 16, top: 16, bottom: 28 },
    tooltip: { trigger: 'axis', axisPointer: { type: 'shadow' } },
    xAxis: {
      type: 'category',
      data: buckets.map((b) => fmt(b.time)),
      axisLabel: { color: '#999', fontSize: 11, interval: 'auto' },
      axisLine: { lineStyle: { color: '#BFBFBF' } },
    },
    yAxis: {
      type: 'value',
      axisLabel: { color: '#999', fontSize: 11 },
      splitLine: { lineStyle: { color: '#E7ECF2' } },
    },
    series: [
      {
        type: 'bar',
        data: buckets.map((b) => b.count),
        itemStyle: { color: '#03857E', borderRadius: [2, 2, 0, 0] },
        barMaxWidth: 18,
      },
    ],
  })
}
function resizeChart() {
  chart && chart.resize()
}

watch(histogramBuckets, () => renderChart())
watch(isPql, (now) => {
  // 从 PQL 模式退回检索模式时，卡片由 display:none 转回显示，容器尺寸可能未更新，resize 兜底
  if (!now) nextTick(resizeChart)
})
watch(
  () => app.tenant,
  () => {
    page.value = 1
    doSearch()
  },
)

// 从告警事件「查看关联日志」跳转而来：回填 PPL 语句与时间范围并自动检索。
// PPL 由后端按「规则配置 + 索引真实字段」自适应生成，note 为其分析/降级说明。
const relatedNote = ref('')
function applyIncomingQuery() {
  const rq = route.query
  if (!rq.ppl) {
    relatedNote.value = ''
    return false
  }
  splText.value = String(rq.ppl)
  relatedNote.value = rq.note ? String(rq.note) : ''
  if (rq.from || rq.to) {
    customStart.value = rq.from ? new Date(Number(rq.from)) : null
    customEnd.value = rq.to ? new Date(Number(rq.to)) : null
    quickKey.value = 'custom'
  }
  return true
}

onMounted(async () => {
  // 先尝试应用告警事件传入的关联查询，再初始化图表并检索
  applyIncomingQuery()
  await nextTick()
  chart = echarts.init(chartEl.value)
  chart.on('click', onChartClick)
  calcTableHeight()
  window.addEventListener('resize', resizeChart)
  window.addEventListener('resize', calcTableHeight)
  searchExportOptions().then(applyExportOptions).catch(() => {})
  doSearch()
})
onBeforeUnmount(() => {
  unmounted = true
  if (latestCursor) {
    closeSearchCursor(latestCursor, latestCursorTenant || app.tenant)
    latestCursor = ''
    latestCursorTenant = ''
  }
  stopExportPolling()
  window.removeEventListener('resize', resizeChart)
  window.removeEventListener('resize', calcTableHeight)
  chart && chart.dispose()
})

// 已在检索页时再次从告警事件跳转（query.ppl 变化）也能自动回填并检索
watch(
  () => route.query.ppl,
  () => {
    if (applyIncomingQuery()) doSearch()
  },
)
</script>

<template>
  <div class="page">
    <!-- 页头 -->
    <div class="page-head">
      <div class="breadcrumb">
        <span>日志分析</span><span class="sep">/</span><span class="cur">日志检索</span>
      </div>
      <div class="head-bar">
        <div>
          <h1 class="title">日志检索</h1>
          <p class="desc">支持 PPL 管道语法与关键字检索，命中后可按字段下钻</p>
        </div>
        <div class="head-actions">
          <span class="time-label">时间范围</span>
          <el-date-picker
            v-model="customStart"
            type="datetime"
            placeholder="开始时间"
            format="YYYY-MM-DD HH:mm:ss"
            size="default"
            class="custom-dt"
            @change="onCustomChange"
          />
          <span class="range-sep">至</span>
          <el-date-picker
            v-model="customEnd"
            type="datetime"
            placeholder="结束时间"
            format="YYYY-MM-DD HH:mm:ss"
            size="default"
            class="custom-dt"
            @change="onCustomChange"
          />
          <el-button v-if="usingCustom" text size="small" @click="clearCustomRange">清除</el-button>
          <el-button :icon="Download" :loading="exportCreating" @click="onExport">导出结果</el-button>
        </div>
      </div>
    </div>

    <!-- 检索栏 -->
    <div class="query-card">
      <div class="query-row">
        <el-select v-model="quickKey" size="default" style="width: 130px" @change="onQuickChange">
          <el-option v-for="q in QUICK" :key="q.key" :label="q.label" :value="q.key" />
          <el-option label="自定义" value="custom" />
        </el-select>
        <el-input
          v-model="splText"
          size="default"
          class="spl-input"
          placeholder="输入 PPL 或关键字，例如 source=logs-i6000 | where level='ERROR'"
          @keyup.enter="doSearch"
        >
          <template #prepend><span class="mono">检索</span></template>
        </el-input>
        <el-button type="primary" :icon="Search" :loading="loading || pqlLoading" @click="doSearch">查询</el-button>
        <el-button type="primary" plain :icon="MagicStick" @click="openAiDialog">智能检索</el-button>
        <el-button :icon="RefreshLeft" @click="resetAll">重置</el-button>
      </div>
      <div class="chips-row">
        <span class="chips-label">常用语法</span>
        <el-button v-for="c in CHIPS" :key="c" text size="small" class="chip" @click="onChip(c)">{{ c }}</el-button>
        <span class="hint">含 <code>|</code> 走 PPL 管道分析，否则按关键字/过滤检索；按 Enter 执行</span>
      </div>
    </div>

    <!-- 直方图（仅关键字/过滤检索模式；用 v-show 保持 ECharts 实例存活，避免 PQL 模式切回后空白） -->
    <el-card v-show="!isPql" shadow="never" class="hist-card">
      <template #header>
        <div class="card-head">
          <span class="card-title">日志分布直方图</span>
          <span class="hint">
            命中 {{ totalDisplay }} 条 · 耗时 {{ took }} ms<template v-if="usingCustom"> · 自定义区间（{{ customRangeLabel }}）</template> · 点击柱体缩小到该时段<template v-if="zoomRange"> ·
            <a class="lnk" @click="resetZoom">重置时段</a></template>
          </span>
        </div>
      </template>
      <div ref="chartEl" class="chart"></div>
    </el-card>

    <!-- 主区：字段侧栏 + 结果 -->
    <div class="main-layout">
      <aside v-if="!isPql" class="fields">
        <div class="fields-head">
          <span class="fields-title">字段</span>
          <span class="hint">已选 {{ visibleFields.length }} / {{ FIELDS.length }}</span>
        </div>
        <div class="fields-body">
          <div class="fields-group">已选字段</div>
          <div v-for="f in FIELDS.filter((x) => x.fixed || isVisible(x.key))" :key="f.key" class="field-item">
            <el-checkbox :model-value="isVisible(f.key)" :disabled="f.fixed" @change="toggleField(f.key)">{{ f.label }}</el-checkbox>
            <span class="field-count">{{ fieldCoverage(f.key) }}</span>
          </div>
          <template v-if="FIELDS.some((x) => !x.fixed && !isVisible(x.key))">
            <div class="fields-group">可选字段</div>
            <div v-for="f in FIELDS.filter((x) => !x.fixed && !isVisible(x.key))" :key="f.key" class="field-item">
              <el-checkbox :model-value="isVisible(f.key)" :disabled="f.fixed" @change="toggleField(f.key)">{{ f.label }}</el-checkbox>
              <span class="field-count">{{ fieldCoverage(f.key) }}</span>
            </div>
          </template>
        </div>
      </aside>

      <div class="results">
        <!-- PQL 管道分析模式 -->
        <template v-if="isPql">
          <div v-if="relatedNote" class="related-note">
            <span class="related-note-label">关联检索</span>
            <span>{{ relatedNote }}</span>
          </div>
          <div class="batch-bar">
            <span><el-tag size="small" type="warning" effect="plain">PQL 分析模式</el-tag> 管道语法结果</span>
            <span v-if="pplHiddenCount" class="hint">已隐藏 {{ pplHiddenCount }} 个空列</span>
          </div>
          <el-table
            v-if="pqlResult"
            :data="pqlRows"
            size="small"
            stripe
            :max-height="tableHeight"
            v-loading="pqlLoading"
            style="cursor: pointer"
            @row-click="openPplDetail"
          >
            <el-table-column
              v-for="c in pplVisibleCols"
              :key="c"
              :prop="c"
              :label="pplColLabel(c)"
              :min-width="pplColMinWidth(c)"
              :show-overflow-tooltip="!isPplLongCol(c)"
            >
              <template #default="{ row }">
                <span v-if="isPplLongCol(c)" class="ppl-wrap-cell">{{ fmtPplValue(c, row[c]) }}</span>
                <span v-else>{{ fmtPplCell(c, row[c]) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="72" fixed="right">
              <template #default="{ row }">
                <el-button link type="primary" size="small" @click.stop="openPplDetail(row)">详情</el-button>
              </template>
            </el-table-column>
          </el-table>
          <el-empty v-else description="输入含 | 的 PPL 语句后执行，例如 source=logs-i6000 | stats count() by level" />
        </template>

        <!-- 关键字/过滤检索模式 -->
        <template v-else>
          <div class="batch-bar" v-if="selectedRows.length">
            <span>已选 <strong>{{ selectedRows.length }}</strong> 项</span>
            <span class="batch-actions">
              <el-button text size="small" :icon="Download" @click="exportSelected">导出所选</el-button>
              <el-button text size="small" :icon="DocumentCopy" @click="copyStatement">复制语句</el-button>
            </span>
          </div>

          <el-table
            :data="tableData"
            v-loading="loading"
            :height="tableHeight"
            class="log-table"
            stripe
            @row-click="openDetail"
            @selection-change="onSelectionChange"
            style="cursor: pointer"
          >
            <el-table-column type="selection" width="44" />
            <el-table-column v-if="isVisible('time')" prop="time" label="时间" width="180" />
            <el-table-column v-if="isVisible('log_class')" label="类型" width="88">
              <template #default="{ row }">
                <el-tag :type="logClassTag(logClassOf(row))" size="small" effect="plain">
                  {{ logClassLabel(logClassOf(row)) }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column v-if="isVisible('source_type')" prop="source_type" label="来源类型" width="130" />
            <el-table-column v-if="isVisible('level')" label="级别" width="92">
              <template #default="{ row }">
                <el-tag :type="levelTagType(row.level)" size="small" effect="light">{{ row.level }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column v-if="isVisible('source')" label="来源" width="170">
              <template #default="{ row }">
                <span :title="row.source || ''">{{ row.sourceName || row.source || '—' }}</span>
              </template>
            </el-table-column>
            <el-table-column v-if="isVisible('host')" prop="host" label="主机" width="168" show-overflow-tooltip />
            <el-table-column v-if="isVisible('app')" prop="app" label="应用" width="120" />
            <el-table-column v-if="isVisible('traceId')" prop="traceId" label="traceId" width="170" />
            <el-table-column v-if="isVisible('status')" prop="status" label="状态" width="80" />
            <el-table-column v-if="isVisible('tenant')" prop="tenant" label="租户" width="100" />
            <el-table-column v-if="isVisible('message')" label="内容" min-width="280">
              <template #default="{ row }">
                <span class="message-cell">{{ row.summary || row.message || row.raw || '—' }}</span>
              </template>
            </el-table-column>
            <el-table-column v-if="isVisible('raw')" label="原始日志" min-width="320">
              <template #default="{ row }">
                <span class="raw-cell">{{ row.log || row.raw || row.message }}</span>
              </template>
            </el-table-column>
          </el-table>

          <div class="pager">
            <div class="pager-total">
              <span class="total">共 {{ totalDisplay }} 条</span>
            </div>
            <div class="pager-right">
              <div class="page-size">
                <span>每页</span>
                <el-select v-model="pageSize" size="small" @change="onPageSizeChange">
                  <el-option v-for="s in [20, 50, 100]" :key="s" :label="s" :value="s" />
                </el-select>
                <span>条</span>
              </div>
              <div class="cursor-pager">
                <el-button size="small" :disabled="page <= 1 || loading" @click="goPrevPage">上一页</el-button>
                <span class="page-indicator">
                  第 {{ page }} 页<template v-if="totalPages"> / 共 {{ totalPages }} 页</template>
                </span>
                <el-button size="small" type="primary" plain :disabled="!hasNext || loading" @click="goNextPage">下一页</el-button>
                <div class="jump-pager">
                  <span>跳至</span>
                  <el-input v-model="jumpPage" size="small" class="jump-input" placeholder="页码" @keyup.enter="jumpToPage" />
                  <span>页</span>
                  <el-button size="small" :disabled="loading" @click="jumpToPage">跳转</el-button>
                </div>
              </div>
            </div>
          </div>
        </template>
      </div>
    </div>

    <!-- 详情抽屉 -->
    <el-drawer v-model="drawerVisible" title="日志详情" size="480px">
      <el-descriptions v-if="currentRow" :column="1" border>
        <el-descriptions-item label="时间">{{ currentRow.time }}</el-descriptions-item>
        <el-descriptions-item label="日志类型">
          <el-tag :type="logClassTag(logClassOf(currentRow))" size="small" effect="plain">
            {{ logClassLabel(logClassOf(currentRow)) }}
          </el-tag>
          <span v-if="currentRow.source_type" class="mono" style="margin-left: 8px">{{ currentRow.source_type }}</span>
        </el-descriptions-item>
        <el-descriptions-item label="级别">
          <el-tag :type="levelTagType(currentRow.level)" size="small" effect="light">{{ currentRow.level }}</el-tag>
          <span v-if="currentRow.facility || currentRow.severity" class="hint" style="margin-left: 8px">
            {{ currentRow.facility || '-' }}.{{ currentRow.severity ?? '-' }}
          </span>
        </el-descriptions-item>
        <el-descriptions-item label="来源">{{ currentRow.sourceName || currentRow.source }}</el-descriptions-item>
        <el-descriptions-item label="主机">{{ currentRow.host }}</el-descriptions-item>
        <el-descriptions-item v-if="currentRow.app || currentRow.instance" label="应用 / 实例">
          {{ currentRow.app || '-' }}<span v-if="currentRow.instance"> / {{ currentRow.instance }}</span>
        </el-descriptions-item>
        <el-descriptions-item label="traceId">{{ currentRow.traceId }}</el-descriptions-item>
        <el-descriptions-item label="状态">{{ currentRow.status }}</el-descriptions-item>
        <el-descriptions-item label="租户">{{ currentRow.tenant }}</el-descriptions-item>
        <el-descriptions-item v-if="currentRow.attrs && Object.keys(currentRow.attrs).length" label="扩展属性">
          <div class="attrs-list">
            <div v-for="(v, k) in currentRow.attrs" :key="k" class="attrs-item">
              <span class="attrs-key">{{ k }}</span><span class="attrs-val">{{ v }}</span>
            </div>
          </div>
        </el-descriptions-item>
        <el-descriptions-item label="概要" :span="2">{{ currentRow.summary || currentRow.message }}</el-descriptions-item>
        <el-descriptions-item label="事件">{{ currentRow.message }}</el-descriptions-item>
      </el-descriptions>

      <!-- 上下文：前 2 条（原始日志上方） -->
      <div class="ctx-section">
        <div class="ctx-title-row">
          <div class="ctx-title">上下文日志（前 2 条 · {{ moreSameSource ? '同来源' : '全部来源' }}）</div>
          <el-button link type="primary" size="small" @click="openMore">更多 ›</el-button>
        </div>
        <div v-if="ctxLoading" class="ctx-loading">加载中…</div>
        <template v-else>
          <div v-if="!ctxBefore.length" class="ctx-empty">无更早日志</div>
          <div
            v-for="(c, i) in ctxBefore"
            :key="'b' + i"
            class="ctx-line"
            @click="openContext(c)"
          >{{ ctxLine(c) }}</div>
        </template>
      </div>

      <!-- 原始日志（当前日志，高亮显示，与「更多上下文」框一致） -->
      <div class="raw-section">
        <div class="raw-title">原始日志</div>
        <pre class="raw-block"><span class="more-anchor-tag">当前日志</span>{{ rawLog }}</pre>
      </div>

      <!-- 上下文：后 2 条（原始日志下方） -->
      <div class="ctx-section">
        <div class="ctx-title">上下文日志（后 2 条 · {{ moreSameSource ? '同来源' : '全部来源' }}）</div>
        <div v-if="ctxLoading" class="ctx-loading">加载中…</div>
        <template v-else>
          <div v-if="!ctxAfter.length" class="ctx-empty">无更晚日志</div>
          <div
            v-for="(c, i) in ctxAfter"
            :key="'a' + i"
            class="ctx-line"
            @click="openContext(c)"
          >{{ ctxLine(c) }}</div>
        </template>
      </div>

      <template #footer>
        <el-button @click="drawerVisible = false">关闭</el-button>
        <el-button type="primary" @click="copyTraceId">复制 traceId</el-button>
      </template>
    </el-drawer>

    <!-- PPL 结果详情：字段随查询结果动态渲染，兼容原始日志行与 stats 聚合行 -->
    <el-drawer v-model="pplDetailVisible" title="PPL 结果详情" size="520px">
      <template v-if="pplDetailRow">
        <div class="ppl-detail-hint">
          来自当前 PPL 结果集：{{ pplVisibleCols.length }} 个字段<template v-if="pplHiddenCount">（已隐藏 {{ pplHiddenCount }} 个全空列）</template>；「复制整行 JSON」仍包含全部 {{ pqlCols.length }} 个字段。
        </div>
        <el-descriptions :column="1" border>
          <el-descriptions-item v-for="e in pplDetailEntries" :key="e.key" :label="e.label">
            <span class="ppl-detail-val">{{ e.value }}</span>
          </el-descriptions-item>
        </el-descriptions>

        <!-- 上下文：前 2 条（仅日志行有 @timestamp 时展示） -->
        <div v-if="pplDetailRow.ts" class="ctx-section">
          <div class="ctx-title-row">
            <div class="ctx-title">上下文日志（前 2 条 · {{ moreSameSource ? '同来源' : '全部来源' }}）</div>
            <el-button link type="primary" size="small" @click="openMore">更多 ›</el-button>
          </div>
          <div v-if="ctxLoading" class="ctx-loading">加载中…</div>
          <template v-else>
            <div v-if="!ctxBefore.length" class="ctx-empty">无更早日志</div>
            <div
              v-for="(c, i) in ctxBefore"
              :key="'pplb' + i"
              class="ctx-line"
              @click="openPplDetail(c)"
            >{{ ctxLine(c) }}</div>
          </template>
        </div>

        <div class="raw-section">
          <div class="raw-title">{{ pplRawLog ? '原始日志' : '日志内容' }}</div>
          <pre v-if="pplBodyText" class="raw-block"><span class="more-anchor-tag">当前日志</span>{{ pplBodyText }}</pre>
          <div v-else class="ctx-empty">该行是统计/聚合结果，没有原始日志正文；上方字段就是完整结果。</div>
        </div>

        <!-- 上下文：后 2 条 -->
        <div v-if="pplDetailRow.ts" class="ctx-section">
          <div class="ctx-title">上下文日志（后 2 条 · {{ moreSameSource ? '同来源' : '全部来源' }}）</div>
          <div v-if="ctxLoading" class="ctx-loading">加载中…</div>
          <template v-else>
            <div v-if="!ctxAfter.length" class="ctx-empty">无更晚日志</div>
            <div
              v-for="(c, i) in ctxAfter"
              :key="'ppla' + i"
              class="ctx-line"
              @click="openPplDetail(c)"
            >{{ ctxLine(c) }}</div>
          </template>
        </div>
      </template>
      <template #footer>
        <el-button @click="pplDetailVisible = false">关闭</el-button>
        <el-button v-if="pplBodyText" @click="copyPplRaw">复制原文</el-button>
        <el-button type="primary" @click="copyPplRow">复制整行 JSON</el-button>
      </template>
    </el-drawer>

    <!-- 更多上下文日志框：当前日志高亮，向上/向下滚动按需加载更多 -->
    <el-dialog
      v-model="moreVisible"
      title="更多上下文日志"
      width="900px"
      :append-to-body="true"
      :close-on-click-modal="false"
      @opened="scrollToAnchor"
    >
      <div class="more-toolbar">
        <el-checkbox v-if="currentRow && currentRow.source" v-model="moreSameSource" @change="onSameSourceChange">
          仅同来源（{{ currentRow.sourceName || currentRow.source }}）
        </el-checkbox>
        <div class="more-toolbar-right">
          <span class="more-tip">高亮行为当前日志 · 向上/向下滚动加载更多</span>
          <el-button size="small" @click="scrollToAnchor">回到当前日志</el-button>
        </div>
      </div>
      <div ref="moreBody" class="more-body" @scroll="onMoreScroll">
        <div v-if="moreBeforeEnd" class="more-edge">
          — {{ moreBeforeCount >= MORE_MAX ? '已到加载上限' : '已到最早日志' }} —
        </div>
        <div v-else class="more-edge">{{ moreLoading ? '加载中…' : '继续向上滚动，加载更早日志' }}</div>
        <div
          v-for="(c, i) in moreLines"
          :key="(c.ts || i) + '-' + i"
          :class="['more-line', { 'more-line--anchor': c._anchor }]"
        >
          <span v-if="c._anchor" class="more-anchor-tag">当前日志</span><span class="more-line-text">{{ moreLine(c) }}</span>
        </div>
        <div v-if="moreAfterEnd" class="more-edge">
          — {{ moreAfterCount >= MORE_MAX ? '已到加载上限' : '已到最新日志' }} —
        </div>
        <div v-else class="more-edge">{{ moreLoading ? '加载中…' : '继续向下滚动，加载更晚日志' }}</div>
      </div>
    </el-dialog>

    <!-- 异步导出：与当前筛选条件一致，不受页面 10000 条在线窗口限制 -->
    <el-dialog v-model="exportDialogVisible" title="导出日志" width="680px"
      align-center :close-on-click-modal="false" @closed="stopExportPolling">
      <div class="export-tip">
        导出当前筛选条件下的全部命中，CSV 格式，最多 {{ Number(exportOptions.maxRows).toLocaleString('zh-CN') }} 条，文件保留 {{ exportOptions.ttlHours }} 小时。
      </div>
      <el-alert v-if="exportError" type="warning" :closable="false" show-icon
        :title="exportError" class="export-alert" />
      <div v-if="exportConfirm" class="export-confirm">
        <div class="export-current-head">
          <span class="export-current-title">确认导出条件</span>
        </div>
        <dl class="export-confirm-list">
          <div><dt>日志空间</dt><dd>{{ exportConfirm.tenant }}</dd></div>
          <div><dt>时间范围</dt><dd>{{ exportConfirm.fromText }} ~ {{ exportConfirm.toText }}</dd></div>
          <div><dt>当前命中</dt><dd>{{ exportConfirm.totalText }} 条</dd></div>
          <div><dt>检索语句</dt><dd><code>{{ exportConfirm.spl || '（无检索条件）' }}</code></dd></div>
          <div>
            <dt>筛选条件</dt>
            <dd>
              <span v-if="!exportConfirm.filterRows.length">无额外筛选条件</span>
              <span v-else class="export-confirm-tags">
                <el-tag v-for="(f, i) in exportConfirm.filterRows" :key="i" size="small" effect="plain">{{ f.label }}：{{ f.value }}</el-tag>
              </span>
            </dd>
          </div>
        </dl>
        <div class="export-confirm-note">
          将按以上条件导出全部命中日志，CSV 格式，最多 {{ Number(exportOptions.maxRows).toLocaleString('zh-CN') }} 条，文件保留 {{ exportOptions.ttlHours }} 小时。
        </div>
      </div>
      <div v-if="exportTask" class="export-current">
        <div class="export-current-head">
          <span class="export-current-title">当前任务</span>
          <el-tag :type="exportStatusType(exportTask.status)" size="small" effect="plain">
            {{ exportStatusLabel(exportTask.status) }}
          </el-tag>
        </div>
        <el-progress
          :percentage="exportPercent"
          :indeterminate="exportTaskIsActive(exportTask) && !(exportTask.total > 0)"
          :status="exportTask.status === 'succeeded' ? 'success' : exportTask.status === 'failed' ? 'exception' : undefined"
          :stroke-width="8"
        />
        <div class="export-current-meta">
          已导出 {{ exportTask.processed || 0 }} 条<template v-if="exportTask.fileSize"> · {{ formatBytes(exportTask.fileSize) }}</template>
          <template v-if="exportTask.status === 'pending'"> · 等待执行</template>
        </div>
        <div v-if="exportTask.error" class="export-error">{{ exportTask.error }}</div>
        <div v-if="exportTask.note" class="export-note">{{ exportTask.note }}</div>
        <div class="export-current-actions">
          <el-button v-if="exportTask.status === 'succeeded'" type="primary" size="small"
            :icon="Download" @click="downloadExport(exportTask)">下载 CSV</el-button>
          <el-button v-if="exportTaskIsActive(exportTask)" size="small"
            @click="cancelExport(exportTask)">取消任务</el-button>
        </div>
      </div>
      <div class="export-history-head">
        <span>最近导出</span>
        <el-button text size="small" :loading="exportListLoading" @click="loadExportTasks()">刷新</el-button>
      </div>
      <el-table :data="exportTasks" size="small" max-height="220" v-loading="exportListLoading" empty-text="暂无导出任务">
        <el-table-column label="创建时间" min-width="150">
          <template #default="{ row }">{{ formatExportTime(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column label="状态" width="86">
          <template #default="{ row }">
            <el-tag :type="exportStatusType(row.status)" size="small" effect="plain">{{ exportStatusLabel(row.status) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="条数" width="90">
          <template #default="{ row }">{{ row.processed || 0 }}</template>
        </el-table-column>
        <el-table-column label="操作" width="120">
          <template #default="{ row }">
            <el-button v-if="row.status === 'succeeded'" link type="primary" size="small"
              @click="downloadExport(row)">下载</el-button>
            <el-button v-if="exportTaskIsActive(row)" link type="danger" size="small"
              @click="cancelExport(row)">取消</el-button>
          </template>
        </el-table-column>
      </el-table>
      <template #footer>
        <el-button @click="exportDialogVisible = false">{{ exportConfirm ? '取消' : '关闭' }}</el-button>
        <el-button v-if="exportConfirm" type="primary" :loading="exportCreating" @click="confirmExport">导出</el-button>
      </template>
    </el-dialog>

    <!-- 智能检索：自然语言 → PPL -->
    <el-dialog v-model="aiDialogVisible" title="智能检索 · ChatPPL" width="920px"
      align-center :close-on-click-modal="false" class="ai-dialog">
      <div class="ai-body">
        <div class="ai-pane">
          <div class="ai-pane-head">
            <span class="ai-pane-title">自然语言</span>
            <span class="ai-pane-hint">最多 {{ AI_MAX_LEN }} 字</span>
          </div>
          <el-input v-model="nlQuestion" type="textarea" resize="none" class="ai-textarea"
            :maxlength="AI_MAX_LEN" show-word-limit placeholder="请输入要检索的自然语言"
            @keydown.ctrl.enter="generateNl" />
          <div class="ai-examples">
            <span class="ai-examples-label">示例</span>
            <button v-for="ex in AI_EXAMPLES" :key="ex" type="button" class="ai-example"
              @click="nlQuestion = ex">{{ ex }}</button>
          </div>
        </div>

        <div class="ai-mid">
          <span class="ai-arrow">→</span>
          <el-button type="primary" :loading="nlLoading" @click="generateNl">生成</el-button>
        </div>

        <div class="ai-pane">
          <div class="ai-pane-head">
            <span class="ai-pane-title">PPL 检索语句</span>
            <span class="ai-pane-hint">只读 · 由模型生成</span>
          </div>
          <div class="ai-ppl-box">
            <pre v-if="nlPpl">{{ aiPplDisplay }}</pre>
            <span v-else class="ai-placeholder">转换后的 PPL 语法将显示在这里</span>
          </div>
          <div v-if="nlResult?.ok" class="ai-meta">
            {{ nlResult.model?.name }} · {{ nlResult.model?.modelName }} ·
            {{ (nlResult.elapsedMs / 1000).toFixed(2) }} s · 注入 {{ nlResult.injectedRuleCount }} 条规则 · 租户范围 {{ nlTenantLabel }}
          </div>
          <div v-if="nlResult?.tenantDimension" class="ai-meta">
            全部租户范围：租户维度可用，按租户统计写 <code>stats count() by tenant, level</code>，指定租户写 <code>where tenant = '总部生产'</code>
          </div>
        </div>
      </div>

      <div v-if="nlError" class="ai-alert">
        <el-alert type="error" :closable="false" show-icon :title="nlError.title"
          :description="nlError.detail" />
      </div>
      <div v-else-if="nlResult?.ok" class="ai-verify">
        <div class="ai-verify-ok">
          <span class="ai-check">✓</span>语法校验通过 · {{ aiPipeCount }} 段管道命令<span
            v-if="nlResult.timeRange"> · 时间范围「{{ nlResult.timeRange.label }}」已换算，执行时生效</span>
        </div>
        <div v-for="w in (nlResult.warnings || [])" :key="w" class="ai-warn">⚠ {{ w }}</div>
      </div>

      <template #footer>
        <div class="ai-footer">
          <span class="ai-footer-note">生成结果仅作辅助，执行前请核对字段与条件</span>
          <div class="ai-footer-btns">
            <button type="button" class="ai-btn" @click="closeAiDialog">取消</button>
            <button type="button" class="ai-btn" :disabled="!nlPpl" @click="copyNlPpl">
              <DocumentCopy />复制 PPL
            </button>
            <button type="button" class="ai-btn ai-btn-primary" :disabled="!nlPpl"
              @click="fillAndRun">填入检索框执行</button>
          </div>
        </div>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.page { display: flex; flex-direction: column; gap: 12px; }

.page-head { background: #fff; border: 1px solid var(--color-border-1); border-radius: 4px; padding: 14px 18px; }
.breadcrumb { font-size: 12px; color: var(--color-text-3); }
.breadcrumb .sep { margin: 0 6px; }
.breadcrumb .cur { color: var(--color-text-2); }
.head-bar { display: flex; justify-content: space-between; align-items: flex-end; margin-top: 8px; }
.title { font-size: 18px; font-weight: 600; color: var(--color-text-1); margin: 0; }
.desc { font-size: 13px; color: var(--color-text-3); margin: 4px 0 0; }
.head-actions { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; justify-content: flex-end; }
.time-label { font-size: 13px; color: var(--color-text-2); white-space: nowrap; }
.custom-dt { width: 200px; }
.range-sep { color: var(--color-text-3); font-size: 13px; padding: 0 2px; }

/* 详情抽屉：上下文 + 原始日志 */
.ctx-section { margin-top: 16px; }
.ctx-title-row { display: flex; align-items: center; justify-content: space-between; margin-bottom: 8px; }
.ctx-title { font-size: 13px; font-weight: 600; color: var(--color-text-1); margin-bottom: 8px; }
.ctx-title-row .ctx-title { margin-bottom: 0; }
.ctx-loading, .ctx-empty { font-size: 12px; color: var(--color-text-3); padding: 6px 0; }
.ctx-line { font-family: 'SFMono-Regular', Consolas, 'Liberation Mono', Menlo, monospace; font-size: 12px; line-height: 1.6; color: var(--color-text-1); background: #f5f7fa; border: 1px solid var(--color-border-1); border-radius: 4px; padding: 8px 10px; margin-bottom: 6px; cursor: pointer; white-space: pre-wrap; word-break: break-all; transition: background .15s; }
.ctx-line:hover { background: var(--el-color-primary-light-9); border-color: var(--el-color-primary-light-7); }
/* 列表里的内容列：直接换行展示，不截断、不靠悬浮提示 */
.message-cell { display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; white-space: pre-wrap; word-break: break-word; line-height: 1.5; font-size: 12px; color: var(--color-text-2); }
.log-table :deep(.el-table__cell) { padding: 6px 0; }
.log-table :deep(.el-table__cell .cell) { line-height: 1.5; }
.ppl-wrap-cell { display: block; white-space: pre-wrap; word-break: break-word; line-height: 1.5; font-family: 'SFMono-Regular', Consolas, 'Liberation Mono', Menlo, monospace; font-size: 12px; }
/* 列表里的原始日志列：保留换行，最多展示 4 行，完整内容进详情抽屉看 */
.raw-cell { display: -webkit-box; -webkit-line-clamp: 4; -webkit-box-orient: vertical; overflow: hidden; white-space: pre-wrap; font-family: 'SFMono-Regular', Consolas, 'Liberation Mono', Menlo, monospace; font-size: 12px; line-height: 1.5; }
.raw-section { margin-top: 16px; }
.raw-title { font-size: 13px; font-weight: 600; color: var(--color-text-1); margin-bottom: 8px; }
.raw-block { background: #E6FCF8; border: 1px solid #03857E; border-radius: 4px; box-shadow: inset 3px 0 0 #03857E; padding: 12px 12px 12px 15px; font-family: 'SFMono-Regular', Consolas, 'Liberation Mono', Menlo, monospace; font-size: 12px; line-height: 1.6; color: #1f2d3d; white-space: pre-wrap; word-break: break-all; margin: 0; }
.ppl-detail-hint { font-size: 12px; color: var(--color-text-3); margin-bottom: 12px; line-height: 1.6; }
.ppl-detail-val { font-family: 'SFMono-Regular', Consolas, 'Liberation Mono', Menlo, monospace; font-size: 12px; line-height: 1.6; white-space: pre-wrap; word-break: break-all; }

/* 更多上下文日志框 */
.more-toolbar { display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap; margin-bottom: 10px; }
.more-toolbar-right { display: flex; align-items: center; gap: 10px; }
.more-tip { font-size: 12px; color: var(--color-text-3); }
.more-body { height: 58vh; overflow-y: auto; background: #fafbfc; border: 1px solid var(--color-border-1); border-radius: 4px; padding: 8px; }
.more-edge { text-align: center; font-size: 12px; color: var(--color-text-3); padding: 8px 0; }
.more-line { position: relative; font-family: 'SFMono-Regular', Consolas, 'Liberation Mono', Menlo, monospace; font-size: 12px; line-height: 1.65; color: var(--color-text-1); white-space: pre-wrap; word-break: break-all; background: #fff; border: 1px solid var(--color-border-1); border-radius: 4px; padding: 7px 10px; margin-bottom: 6px; }
.more-line--anchor { background: #E6FCF8; border-color: #03857E; box-shadow: inset 3px 0 0 #03857E; padding-left: 14px; }
.more-anchor-tag { display: inline-block; font-size: 11px; color: #fff; background: #03857E; border-radius: 3px; padding: 0 6px; margin-right: 8px; }

.query-card { background: #fff; border: 1px solid var(--color-border-1); border-radius: 4px; padding: 14px 18px; }
.query-row { display: flex; align-items: center; gap: 10px; }
.spl-input { flex: 1; }
.spl-input :deep(.el-input-group__prepend) { background: #f7f9fa; }
.mono { font-family: 'SFMono-Regular', Consolas, 'Liberation Mono', Menlo, monospace; font-size: 12px; }
/* 扩展属性：各类日志的特有字段（如 nginx request_time、mysql query_time、syslog facility） */
.attrs-list { display: flex; flex-direction: column; gap: 4px; }
.attrs-item { display: flex; gap: 8px; font-size: 12px; line-height: 1.5; }
.attrs-key { flex: 0 0 130px; color: var(--color-text-3); font-family: 'SFMono-Regular', Consolas, Menlo, monospace; word-break: break-all; }
.attrs-val { flex: 1; color: var(--color-text-1); word-break: break-all; }
.chips-row { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; margin-top: 10px; }
.chips-label { font-size: 13px; color: var(--color-text-2); }
.chip { font-family: 'SFMono-Regular', Consolas, monospace; font-size: 12px; color: var(--color-primary); }
.hint { font-size: 12px; color: var(--color-text-3); }
.hint code { font-family: 'SFMono-Regular', Consolas, monospace; background: #f0f3f5; padding: 0 4px; border-radius: 3px; }

.hist-card :deep(.el-card__body) { padding: 8px 16px 12px; }
.card-head { display: flex; justify-content: space-between; align-items: center; }
.card-title { font-size: 14px; font-weight: 600; color: var(--color-text-1); }
.chart { width: 100%; height: 160px; }
.lnk { color: var(--color-link); cursor: pointer; }

.main-layout { display: flex; gap: 12px; align-items: stretch; }
.fields { width: 200px; flex-shrink: 0; display: flex; flex-direction: column; background: #fff; border: 1px solid var(--color-border-1); border-radius: 4px; }
.fields-head { display: flex; justify-content: space-between; align-items: center; padding: 10px 14px; border-bottom: 1px solid var(--color-border-1); }
.fields-title { font-size: 14px; font-weight: 600; }
.fields-body { flex: 1; min-height: 0; padding: 6px 0 10px; overflow: auto; }
.fields-group { font-size: 12px; color: var(--color-text-3); padding: 8px 14px 4px; }
.field-item { display: flex; justify-content: space-between; align-items: center; padding: 6px 14px; cursor: pointer; }
.field-item:hover { background: var(--el-color-primary-light-9); }
.field-check { display: flex; align-items: center; gap: 8px; font-size: 13px; color: var(--color-text-2); }
.field-count { font-size: 12px; color: var(--color-text-3); font-variant-numeric: tabular-nums; }

.results { flex: 1; min-width: 0; background: #fff; border: 1px solid var(--color-border-1); border-radius: 4px; padding: 12px 14px; }
.related-note { display: flex; align-items: flex-start; gap: 8px; background: var(--el-color-primary-light-9); border: 1px solid var(--el-color-primary-light-7); border-radius: 4px; padding: 8px 12px; margin-bottom: 10px; font-size: 12px; line-height: 1.6; color: var(--color-text-2); }
.related-note-label { flex-shrink: 0; font-weight: 600; color: var(--color-primary); }
.batch-bar { display: flex; justify-content: space-between; align-items: center; background: var(--el-color-primary-light-9); border: 1px solid var(--el-color-primary-light-7); border-radius: 4px; padding: 6px 12px; margin-bottom: 10px; font-size: 13px; color: var(--color-text-2); }
.batch-actions { display: flex; gap: 4px; }
.pager { display: flex; justify-content: space-between; align-items: center; gap: 12px; margin-top: 12px; }
.pager-total { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; min-width: 0; }
.total { font-size: 13px; color: var(--color-text-3); white-space: nowrap; }
.cursor-pager { display: flex; align-items: center; flex-wrap: wrap; gap: 10px; }
.page-indicator { font-size: 13px; color: var(--color-text-2); white-space: nowrap; }
.jump-pager { display: flex; align-items: center; gap: 6px; font-size: 13px; color: var(--color-text-2); white-space: nowrap; }
.jump-input { width: 64px; }

.export-tip { font-size: 13px; color: var(--color-text-2); line-height: 1.7; margin-bottom: 10px; }
.export-confirm { border: 1px solid var(--color-border-1); border-radius: 4px; padding: 12px 14px; margin-bottom: 14px; background: #fafcfc; }
.export-confirm-list { margin: 0; display: grid; gap: 8px; }
.export-confirm-list > div { display: flex; gap: 12px; align-items: baseline; }
.export-confirm-list dt { flex: 0 0 72px; color: var(--color-text-3); font-size: 12px; }
.export-confirm-list dd { margin: 0; min-width: 0; color: var(--color-text-1); font-size: 13px; line-height: 1.6; word-break: break-word; }
.export-confirm-list code { font-family: inherit; white-space: pre-wrap; }
.export-confirm-tags { display: inline-flex; flex-wrap: wrap; gap: 6px; }
.export-confirm-note { margin-top: 10px; padding-top: 8px; border-top: 1px dashed var(--color-border-1); font-size: 12px; color: var(--color-text-3); line-height: 1.6; }
.export-alert { margin-bottom: 12px; }
.export-current { border: 1px solid var(--color-border-1); border-radius: 4px; padding: 12px 14px; margin-bottom: 14px; background: #fafcfc; }
.export-current-head { display: flex; align-items: center; justify-content: space-between; margin-bottom: 10px; }
.export-current-title { font-size: 13px; font-weight: 600; color: var(--color-text-1); }
.export-current-meta { margin-top: 8px; font-size: 12px; color: var(--color-text-3); }
.export-error { margin-top: 8px; font-size: 12px; color: var(--el-color-danger); line-height: 1.6; word-break: break-word; }
.export-note { margin-top: 8px; font-size: 12px; color: var(--el-color-warning-dark-2); line-height: 1.6; }
.export-current-actions { display: flex; gap: 8px; margin-top: 10px; }
.export-history-head { display: flex; align-items: center; justify-content: space-between; margin-bottom: 6px; font-size: 13px; font-weight: 600; color: var(--color-text-1); }

/* 智能检索弹窗：左自然语言 / 中生成 / 右 PPL */
.ai-body { display: grid; grid-template-columns: minmax(0, 1fr) 84px minmax(0, 1fr); gap: 16px; align-items: start; }
.ai-pane { min-width: 0; }
.ai-pane-head { display: flex; align-items: center; justify-content: space-between; margin-bottom: 8px; }
.ai-pane-title { font-size: 13px; font-weight: 600; color: var(--color-text-1); }
.ai-pane-hint { font-size: 11px; color: var(--color-text-3); }
.ai-textarea :deep(.el-textarea__inner) { height: 240px; padding: 10px 12px 22px; font-size: 13px; line-height: 1.8; border-radius: 4px; }
.ai-textarea :deep(.el-input__count) { right: 10px; bottom: 6px; font-size: 11px; color: var(--color-text-3); background: transparent; }
.ai-examples { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; margin-top: 10px; }
.ai-examples-label { font-size: 12px; color: var(--color-text-3); }
.ai-example { max-width: 100%; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; padding: 3px 10px; border: 1px solid var(--color-border-1); border-radius: 4px; background: #fff; font-size: 12px; color: var(--color-text-2); cursor: pointer; }
.ai-example:hover { border-color: var(--color-primary); color: var(--color-primary); }
.ai-mid { display: flex; flex-direction: column; align-items: center; gap: 8px; padding-top: 100px; }
.ai-arrow { font-size: 14px; color: var(--color-text-3); }
.ai-ppl-box { box-sizing: border-box; height: 240px; overflow: auto; padding: 10px 12px; border: 1px solid #e2ece8; border-radius: 4px; background: #f6fbf9; }
.ai-ppl-box pre { margin: 0; font-family: 'SFMono-Regular', Consolas, 'Liberation Mono', Menlo, monospace; font-size: 12.5px; line-height: 1.9; color: #23423d; white-space: pre-wrap; word-break: break-word; }
.ai-placeholder { font-size: 13px; color: var(--color-text-3); }
.ai-meta { margin-top: 8px; font-size: 12px; color: var(--color-text-3); }
.ai-alert { margin-top: 12px; }
.ai-verify { margin-top: 12px; font-size: 12px; line-height: 1.7; }
.ai-verify-ok { color: #0f8a5f; }
.ai-check { margin-right: 6px; font-weight: 600; }
.ai-warn { margin-top: 2px; color: #b26a00; }

/* footer：左说明 + 右按钮组 */
.ai-dialog :deep(.el-dialog__footer) { padding: 12px 20px; border-top: 1px solid var(--color-border-1); }
.ai-footer { display: flex; align-items: center; justify-content: space-between; gap: 16px; }
.ai-footer-note { font-size: 12px; color: var(--color-text-3); }
.ai-footer-btns { display: flex; align-items: center; gap: 8px; }
.ai-btn { display: inline-flex; align-items: center; gap: 4px; height: 32px; padding: 0 14px; border: 1px solid var(--color-border-1); border-radius: 4px; background: #fff; font-size: 13px; color: var(--color-text-2); cursor: pointer; }
.ai-btn svg { width: 14px; height: 14px; }
.ai-btn:hover:not(:disabled) { border-color: var(--color-primary); color: var(--color-primary); }
.ai-btn:disabled { background: #fafbfb; color: #b9c4c2; cursor: not-allowed; }
.ai-btn-primary { border-color: var(--color-primary); background: var(--color-primary); color: #fff; }
.ai-btn-primary:hover:not(:disabled) { border-color: #026e68; background: #026e68; color: #fff; }
.ai-btn-primary:disabled { border-color: #cfd8d7; background: #cfd8d7; color: #f4f7f7; }
</style>

<style>
/* footer 属 Element Plus 内部节点，用全局选择器限定在本弹窗内覆盖内边距与分隔线 */
.ai-dialog .el-dialog__footer { padding: 12px 20px; border-top: 1px solid var(--color-border-1); }
</style>
