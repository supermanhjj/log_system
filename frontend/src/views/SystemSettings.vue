<script setup>
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { Download, Refresh } from '@element-plus/icons-vue'
import {
  exportAuditCsv,
  getExportConfig,
  getLoginSecurityConfig,
  getParams,
  getSearchConfig,
  listAudit,
  putExportConfig,
  putLoginSecurityConfig,
  putParams,
  putSearchConfig,
} from '../api/system'
import { useAppStore } from '../stores/app'
import { useAuthStore } from '../stores/auth'

const router = useRouter()
const auth = useAuthStore()
const app = useAppStore()

const me = computed(() => auth.user || {})

// ---- 页签：按权限决定可见性 ----
const TABS = [
  { key: 'params', label: '系统参数', perm: ['param', 'view'] },
  { key: 'export', label: '日志导出', perm: ['param', 'view'] },
  { key: 'search', label: '检索设置', perm: ['param', 'view'] },
  { key: 'login', label: '登录安全', perm: ['param', 'view'] },
  { key: 'audit', label: '审计日志', perm: ['audit', 'view'] },
]
const visibleTabs = computed(() => TABS.filter((t) => auth.has(t.perm[0], t.perm[1])))
const activeTab = ref('params')
watch(visibleTabs, (list) => {
  if (list.length && !list.some((t) => t.key === activeTab.value)) activeTab.value = list[0].key
}, { immediate: true })

const metaError = ref('')

function errText(e, fallback) {
  const status = e.response?.status
  if (status === 401) {
    auth.clear()
    router.replace({ path: '/login', query: { redirect: '/settings/system' } })
    return '登录态已失效，请重新登录'
  }
  if (status === 403) return e.response?.data?.detail || '当前角色无此操作权限'
  return e.response?.data?.detail || e.message || fallback
}

// ---- 系统参数 ----
// 数值型参数的单位后缀，仅用于显示，不参与提交
const UNIT = { search_p95_target: 'ms' }

const paramLoading = ref(false)
const paramError = ref('')
const paramSaving = ref(false)
const paramList = ref([])
const paramForm = reactive({})
const paramNote = ref('')

async function loadParams() {
  paramLoading.value = true
  paramError.value = ''
  try {
    const res = await getParams()
    paramList.value = res.items || []
    paramNote.value = res.note || ''
    Object.keys(paramForm).forEach((k) => delete paramForm[k])
    paramList.value.forEach((p) => {
      paramForm[p.key] = p.type === 'bool' ? p.value === 'true' : p.value
    })
  } catch (e) {
    paramError.value = errText(e, '系统参数加载失败')
  } finally {
    paramLoading.value = false
  }
}

async function saveParams() {
  paramSaving.value = true
  try {
    const res = await putParams({ ...paramForm })
    ElMessage.success(res.message || '系统参数已保存')
    loadParams()
  } catch (e) {
    ElMessage.error(errText(e, '保存失败'))
  } finally {
    paramSaving.value = false
  }
}

// ---- 日志导出配置 ----
const exportLoading = ref(false)
const exportError = ref('')
const exportSaving = ref(false)
const exportItems = ref([])
const exportForm = reactive({})
const exportNote = ref('')

async function loadExportConfig() {
  exportLoading.value = true
  exportError.value = ''
  try {
    const res = await getExportConfig()
    exportItems.value = res.items || []
    exportNote.value = res.note || ''
    Object.keys(exportForm).forEach((k) => delete exportForm[k])
    exportItems.value.forEach((p) => {
      exportForm[p.key] = p.type === 'int' ? Number(p.value) : p.value
    })
  } catch (e) {
    exportError.value = errText(e, '日志导出配置加载失败')
  } finally {
    exportLoading.value = false
  }
}

async function saveExportConfig() {
  const items = {}
  for (const p of exportItems.value) {
    const raw = exportForm[p.key]
    if (p.type === 'int') {
      const n = Number(raw)
      if (raw === '' || raw === null || raw === undefined || !Number.isInteger(n)) {
        ElMessage.warning(`「${p.label}」必须是整数`)
        return
      }
      if (n < p.min || n > p.max) {
        ElMessage.warning(`「${p.label}」需在 ${p.min}–${p.max} 之间`)
        return
      }
      items[p.key] = String(n)
    } else {
      const text = String(raw ?? '').trim()
      if (!text) {
        ElMessage.warning(`「${p.label}」不能为空`)
        return
      }
      items[p.key] = text
    }
  }
  if (Number(items.search_export_max_active_per_tenant) < Number(items.search_export_max_active_per_user)) {
    ElMessage.warning('「单租户并发任务」不能小于「单账号并发任务」')
    return
  }
  exportSaving.value = true
  try {
    const res = await putExportConfig(items)
    ElMessage.success(res.message || '日志导出配置已保存')
    loadExportConfig()
  } catch (e) {
    ElMessage.error(errText(e, '保存失败'))
  } finally {
    exportSaving.value = false
  }
}

// ---- 检索设置 ----
const searchLoading = ref(false)
const searchError = ref('')
const searchSaving = ref(false)
const searchItems = ref([])
const searchForm = reactive({})
const searchNote = ref('')

async function loadSearchConfig() {
  searchLoading.value = true
  searchError.value = ''
  try {
    const res = await getSearchConfig()
    searchItems.value = res.items || []
    searchNote.value = res.note || ''
    Object.keys(searchForm).forEach((k) => delete searchForm[k])
    searchItems.value.forEach((p) => {
      if (p.type === 'bool') searchForm[p.key] = String(p.value) === 'true'
      else searchForm[p.key] = Number(p.value)
    })
  } catch (e) {
    searchError.value = errText(e, '检索配置加载失败')
  } finally {
    searchLoading.value = false
  }
}

async function saveSearchConfig() {
  const items = {}
  for (const p of searchItems.value) {
    const raw = searchForm[p.key]
    if (p.type === 'bool') {
      items[p.key] = raw ? 'true' : 'false'
      continue
    }
    const n = Number(raw)
    if (raw === '' || raw === null || raw === undefined || !Number.isInteger(n)) {
      ElMessage.warning(`「${p.label}」必须是整数`)
      return
    }
    if (n < p.min || n > p.max) {
      ElMessage.warning(`「${p.label}」需在 ${p.min}–${p.max} 之间`)
      return
    }
    items[p.key] = String(n)
  }
  if (Number(items.search_max_window) < Number(items.search_max_page_size)) {
    ElMessage.warning('「翻页窗口上限」不能小于「单页条数上限」')
    return
  }
  searchSaving.value = true
  try {
    const res = await putSearchConfig(items)
    ElMessage.success(res.message || '检索配置已保存')
    loadSearchConfig()
  } catch (e) {
    ElMessage.error(errText(e, '保存失败'))
  } finally {
    searchSaving.value = false
  }
}

// ---- 登录安全配置 ----
const loginLoading = ref(false)
const loginError = ref('')
const loginSaving = ref(false)
const loginItems = ref([])
const loginForm = reactive({})
const loginNote = ref('')

async function loadLoginConfig() {
  loginLoading.value = true
  loginError.value = ''
  try {
    const res = await getLoginSecurityConfig()
    loginItems.value = res.items || []
    loginNote.value = res.note || ''
    Object.keys(loginForm).forEach((k) => delete loginForm[k])
    loginItems.value.forEach((p) => {
      loginForm[p.key] = Number(p.value)
    })
  } catch (e) {
    loginError.value = errText(e, '登录安全配置加载失败')
  } finally {
    loginLoading.value = false
  }
}

async function saveLoginConfig() {
  const items = {}
  for (const p of loginItems.value) {
    const raw = loginForm[p.key]
    const n = Number(raw)
    if (raw === '' || raw === null || raw === undefined || !Number.isInteger(n)) {
      ElMessage.warning(`「${p.label}」必须是整数`)
      return
    }
    if (n < p.min || n > p.max) {
      ElMessage.warning(`「${p.label}」需在 ${p.min}–${p.max} 之间`)
      return
    }
    items[p.key] = String(n)
  }
  loginSaving.value = true
  try {
    const res = await putLoginSecurityConfig(items)
    ElMessage.success(res.message || '登录安全配置已保存')
    loadLoginConfig()
  } catch (e) {
    ElMessage.error(errText(e, '保存失败'))
  } finally {
    loginSaving.value = false
  }
}

// ---- 审计日志 ----
const auditLoading = ref(false)
const auditError = ref('')
const auditItems = ref([])
const auditTotal = ref(0)
const auditPage = ref(1)
const auditPageSize = ref(20)
const auditActions = ref([])
const auditFilters = reactive({ keyword: '', action: '', result: '', dateFrom: '', dateTo: '' })
const auditRange = ref([])

watch(auditRange, (v) => {
  auditFilters.dateFrom = v?.[0] || ''
  auditFilters.dateTo = v?.[1] || ''
})

async function loadAudit() {
  auditLoading.value = true
  auditError.value = ''
  try {
    const res = await listAudit({ ...auditFilters, page: auditPage.value, pageSize: auditPageSize.value })
    auditItems.value = res.items || []
    auditTotal.value = res.total || 0
    auditActions.value = res.actions || []
  } catch (e) {
    auditError.value = errText(e, '审计日志加载失败')
    auditItems.value = []
    auditTotal.value = 0
  } finally {
    auditLoading.value = false
  }
}

function searchAudit() {
  auditPage.value = 1
  loadAudit()
}

function resetAudit() {
  Object.assign(auditFilters, { keyword: '', action: '', result: '', dateFrom: '', dateTo: '' })
  auditRange.value = []
  searchAudit()
}

// ---- 页头动作 ----
const canExport = computed(() => activeTab.value === 'audit' && auth.has('audit', 'export'))

function reloadActive() {
  if (activeTab.value === 'params') loadParams()
  else if (activeTab.value === 'export') loadExportConfig()
  else if (activeTab.value === 'search') loadSearchConfig()
  else if (activeTab.value === 'login') loadLoginConfig()
  else loadAudit()
}

function onTabChange(key) {
  if (key === 'params' && !paramList.value.length) loadParams()
  if (key === 'export' && !exportItems.value.length) loadExportConfig()
  if (key === 'search' && !searchItems.value.length) loadSearchConfig()
  if (key === 'login' && !loginItems.value.length) loadLoginConfig()
  if (key === 'audit' && !auditItems.value.length) loadAudit()
}

async function onExport() {
  try {
    await exportAuditCsv(auditFilters)
    ElMessage.success('已导出审计日志（CSV）')
  } catch (e) {
    ElMessage.error(errText(e, '导出失败'))
  }
}

onMounted(async () => {
  if (auth.has('param', 'view')) { activeTab.value = 'params'; loadParams() }
  else if (auth.has('audit', 'view')) { activeTab.value = 'audit'; loadAudit() }
})
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div class="breadcrumb"><span>平台管理</span><span class="sep">/</span><span class="cur">系统设置</span></div>
      <div class="head-bar">
        <div>
          <h1 class="title">系统设置</h1>
          <p class="desc">系统参数、检索设置、日志导出、登录安全与操作审计，保存后自动生效，检索运行期参数约 5 秒内生效</p>
        </div>
        <div class="head-actions">
          <el-button :icon="Refresh" @click="reloadActive">刷新</el-button>
          <el-button v-if="canExport" :icon="Download" @click="onExport">导出</el-button>
        </div>
      </div>
    </div>

    <el-alert v-if="metaError" type="error" :closable="false" show-icon :title="metaError" style="margin-bottom:0" />

    <section class="card">
      <div class="card-head">
        <el-tabs v-model="activeTab" class="tabs" @tab-change="onTabChange">
          <el-tab-pane v-for="t in visibleTabs" :key="t.key" :label="t.label" :name="t.key" />
        </el-tabs>
        <span class="tenant-hint">
          当前租户：{{ me.tenantName || app.tenant }} ·
          当前角色：{{ me.roleName || '—' }}
        </span>
      </div>

      <!-- ================= 系统参数 ================= -->
      <div v-if="activeTab === 'params'">
        <el-alert v-if="paramError" type="error" :closable="false" show-icon :title="paramError" class="block-alert" />
        <div v-loading="paramLoading" class="param-body">
          <div v-for="p in paramList" :key="p.key" class="param-row">
            <label class="param-label">{{ p.label }}</label>
            <div class="param-control">
              <template v-if="p.type === 'enum'">
                <el-select v-model="paramForm[p.key]" style="width: 200px">
                  <el-option v-for="o in p.options" :key="o" :label="o" :value="o" />
                </el-select>
              </template>
              <template v-else-if="p.type === 'bool'">
                <el-switch v-model="paramForm[p.key]" />
              </template>
              <template v-else>
                <el-input v-model="paramForm[p.key]" style="width: 120px">
                  <template v-if="UNIT[p.key]" #suffix>{{ UNIT[p.key] }}</template>
                </el-input>
              </template>
              <span class="param-note">{{ p.note }}</span>
            </div>
          </div>
          <div class="param-row">
            <span class="param-label"></span>
            <div class="param-control">
              <el-button type="primary" :loading="paramSaving" :disabled="!auth.has('param', 'update')" @click="saveParams">保存</el-button>
              <el-button @click="loadParams">重置</el-button>
            </div>
          </div>
        </div>
        <p v-if="paramNote" class="note">{{ paramNote }}</p>
      </div>

      <!-- ================= 日志导出 ================= -->
      <div v-else-if="activeTab === 'export'">
        <el-alert v-if="exportError" type="error" :closable="false" show-icon :title="exportError" class="block-alert" />
        <div v-loading="exportLoading" class="param-body">
          <div v-for="p in exportItems" :key="p.key" class="param-row">
            <label class="param-label">{{ p.label }}</label>
            <div class="param-control">
              <el-input-number
                v-if="p.type === 'int'"
                v-model="exportForm[p.key]"
                :min="p.min"
                :max="p.max"
                :step="1"
                controls-position="right"
                style="width: 170px"
              />
              <el-input v-else v-model="exportForm[p.key]" style="width: 300px" />
              <span v-if="p.unit" class="param-note">{{ p.unit }}</span>
              <span class="param-note">{{ p.note }}</span>
            </div>
          </div>
          <div class="param-row">
            <span class="param-label"></span>
            <div class="param-control">
              <el-button type="primary" :loading="exportSaving" :disabled="!auth.has('param', 'update')" @click="saveExportConfig">保存</el-button>
              <el-button @click="loadExportConfig">重置</el-button>
            </div>
          </div>
        </div>
        <p v-if="exportNote" class="note">{{ exportNote }}</p>
      </div>

      <!-- ================= 检索设置 ================= -->
      <div v-else-if="activeTab === 'search'">
        <el-alert v-if="searchError" type="error" :closable="false" show-icon :title="searchError" class="block-alert" />
        <div v-loading="searchLoading" class="param-body">
          <div v-for="p in searchItems" :key="p.key" class="param-row">
            <label class="param-label">{{ p.label }}</label>
            <div class="param-control">
              <el-switch v-if="p.type === 'bool'" v-model="searchForm[p.key]" />
              <el-input-number
                v-else
                v-model="searchForm[p.key]"
                :min="p.min"
                :max="p.max"
                :step="1"
                controls-position="right"
                style="width: 170px"
              />
              <span v-if="p.unit" class="param-note">{{ p.unit }}</span>
              <span class="param-note">{{ p.note }}</span>
            </div>
          </div>
          <div class="param-row">
            <span class="param-label"></span>
            <div class="param-control">
              <el-button type="primary" :loading="searchSaving" :disabled="!auth.has('param', 'update')" @click="saveSearchConfig">保存</el-button>
              <el-button @click="loadSearchConfig">重置</el-button>
            </div>
          </div>
        </div>
        <p v-if="searchNote" class="note">{{ searchNote }}</p>
      </div>

      <!-- ================= 登录安全 ================= -->
      <div v-else-if="activeTab === 'login'">
        <el-alert v-if="loginError" type="error" :closable="false" show-icon :title="loginError" class="block-alert" />
        <div v-loading="loginLoading" class="param-body">
          <div v-for="p in loginItems" :key="p.key" class="param-row">
            <label class="param-label">{{ p.label }}</label>
            <div class="param-control">
              <el-input-number
                v-model="loginForm[p.key]"
                :min="p.min"
                :max="p.max"
                :step="1"
                controls-position="right"
                style="width: 170px"
              />
              <span v-if="p.unit" class="param-note">{{ p.unit }}</span>
              <span class="param-note">{{ p.note }}</span>
            </div>
          </div>
          <div class="param-row">
            <span class="param-label"></span>
            <div class="param-control">
              <el-button type="primary" :loading="loginSaving" :disabled="!auth.has('param', 'update')" @click="saveLoginConfig">保存</el-button>
              <el-button @click="loadLoginConfig">重置</el-button>
            </div>
          </div>
        </div>
        <p v-if="loginNote" class="note">{{ loginNote }}</p>
      </div>

      <!-- ================= 审计日志 ================= -->
      <div v-else>
        <div class="filter-row">
          <div class="filter-item">
            <label>关键字</label>
            <el-input v-model="auditFilters.keyword" placeholder="操作人 / 账号 / 对象 / 类型" clearable @keyup.enter="searchAudit" />
          </div>
          <div class="filter-item">
            <label>操作类型</label>
            <el-select v-model="auditFilters.action" placeholder="全部类型" clearable>
              <el-option v-for="a in auditActions" :key="a" :label="a" :value="a" />
            </el-select>
          </div>
          <div class="filter-item">
            <label>结果</label>
            <el-select v-model="auditFilters.result" placeholder="全部结果" clearable>
              <el-option label="成功" value="success" />
              <el-option label="失败" value="failed" />
            </el-select>
          </div>
          <div class="filter-item">
            <label>操作时间</label>
            <el-date-picker
              v-model="auditRange"
              type="daterange"
              value-format="YYYY-MM-DD"
              start-placeholder="开始日期"
              end-placeholder="结束日期"
              style="width: 240px"
            />
          </div>
          <div class="filter-actions">
            <el-button type="primary" @click="searchAudit">查询</el-button>
            <el-button @click="resetAudit">重置</el-button>
          </div>
        </div>

        <el-alert v-if="auditError" type="error" :closable="false" show-icon :title="auditError" class="block-alert" />

        <el-table v-loading="auditLoading" :data="auditItems" row-key="id" stripe>
          <el-table-column prop="time" label="操作时间" min-width="160" />
          <el-table-column prop="userName" label="操作人" min-width="110" />
          <el-table-column prop="account" label="账号" min-width="120" />
          <el-table-column prop="action" label="操作类型" min-width="120" />
          <el-table-column prop="target" label="操作对象" min-width="200" show-overflow-tooltip />
          <el-table-column prop="ip" label="来源 IP" min-width="130" />
          <el-table-column label="结果" width="90">
            <template #default="{ row }">
              <el-tag size="small" :type="row.result === 'success' ? 'success' : 'danger'" effect="plain">
                {{ row.result === 'success' ? '成功' : '失败' }}
              </el-tag>
            </template>
          </el-table-column>
          <template #empty><div class="empty-box">暂无审计记录</div></template>
        </el-table>

        <div class="pager">
          <span>共 {{ auditTotal }} 条</span>
          <div class="pager-right">
            <el-pagination
              v-model:current-page="auditPage"
              v-model:page-size="auditPageSize"
              :total="auditTotal"
              :page-sizes="[20, 50, 100]"
              layout="sizes, prev, pager, next, jumper"
              @current-change="loadAudit"
              @size-change="() => { auditPage = 1; loadAudit() }"
            />
          </div>
        </div>
      </div>
    </section>
  </div>
</template>

<style scoped>
.page { display: flex; flex-direction: column; gap: 12px; }
.page-head { background: #fff; border: 1px solid var(--color-border-1); border-radius: 4px; padding: 14px 18px; }
.breadcrumb { font-size: 12px; color: var(--color-text-3); }
.breadcrumb .sep { margin: 0 6px; }
.breadcrumb .cur { color: var(--color-text-2); }
.head-bar { display: flex; justify-content: space-between; align-items: flex-start; margin-top: 8px; gap: 12px; }
.title { font-size: 18px; font-weight: 600; color: var(--color-text-1); margin: 0; }
.desc { margin: 4px 0 0; font-size: 12px; color: var(--color-text-3); }
.head-actions { display: flex; gap: 8px; flex-shrink: 0; }

.card { background: #fff; border: 1px solid var(--color-border-1); border-radius: 4px; }
.card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 0 18px;
  border-bottom: 1px solid var(--color-border-1);
}
.tabs { flex: 1; }
.tabs :deep(.el-tabs__header) { margin: 0; }
.tabs :deep(.el-tabs__nav-wrap::after) { display: none; }
.tenant-hint { font-size: 12px; color: var(--color-text-3); flex-shrink: 0; }

.filter-row {
  display: flex;
  align-items: flex-end;
  gap: 14px;
  flex-wrap: wrap;
  padding: 14px 18px;
  border-bottom: 1px solid var(--color-border-1);
}
.filter-item { display: flex; flex-direction: column; gap: 6px; }
.filter-item label { font-size: 12px; color: var(--color-text-2); }
.filter-item :deep(.el-input), .filter-item :deep(.el-select) { width: 170px; }
.filter-actions { display: flex; gap: 8px; margin-left: auto; }

.block-alert { margin: 12px 18px; width: auto; }

.pager {
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 12px 18px 16px;
  font-size: 13px;
  color: var(--color-text-3);
}
.pager-right { display: flex; align-items: center; gap: 12px; }

.note { margin: 0; padding: 10px 18px 16px; font-size: 12px; color: var(--color-text-3); }

.param-body { padding: 18px; max-width: 860px; }
.param-row { display: flex; align-items: center; gap: 12px; padding: 8px 0; }
.param-label { width: 96px; flex-shrink: 0; text-align: right; font-size: 13px; color: var(--color-text-2); }
.param-control { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.param-note { font-size: 12px; color: var(--color-text-3); }

.empty-box { padding: 22px 0; color: var(--color-text-3); font-size: 13px; }
</style>
