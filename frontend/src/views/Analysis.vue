<template>
  <div>
    <QueryFilterBar
      :model-value="filters"
      :sku-options="skuOptions"
      :platform-options="platformOptions"
      :resolution="resolution"
      :resolve-error="resolveError"
      :resolving="resolving"
      :loading="loading"
      @change="onFilter"
      @resolve="resolveCurrent"
      @pick-candidate="pickCandidate"
      @reset="resetFilters"
    />

    <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" style="margin-bottom: 12px" />
    <DataStatusBar :data="metricsData" />

    <div class="grid grid-1-1">
      <ChartPanel title="指标（值 + 状态 + 分子 / 分母）">
        <template #extra>
          <span class="muted">口径 {{ metricsData?.versions?.metricContract || '—' }}</span>
        </template>
        <el-table :data="metricRows" size="small" stripe v-loading="loading" empty-text="暂无指标">
          <el-table-column prop="name" label="指标" min-width="150" />
          <el-table-column label="值" width="110" align="right">
            <template #default="{ row }">
              <span :class="['metric-val', `is-${row.display.tone}`]">{{ row.display.text }}</span>
            </template>
          </el-table-column>
          <el-table-column label="状态" width="86" align="center">
            <template #default="{ row }">
              <el-tag size="small" :type="statusTagType(row.status)" effect="plain">{{ row.status }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="分子 / 分母" width="120" align="right">
            <template #default="{ row }">
              <span v-if="row.numerator !== null || row.denominator !== null" class="muted">
                {{ countText(row.numerator) }} / {{ countText(row.denominator) }}
              </span>
              <span v-else class="muted">—</span>
            </template>
          </el-table-column>
          <el-table-column label="" width="78" align="right">
            <template #default="{ row }">
              <el-button link type="primary" size="small" @click="drillMetric(row)">证据</el-button>
            </template>
          </el-table-column>
        </el-table>
        <div class="chart-note">
          ZERO 显示 0（真的是 0）；N/A 显示 —（分母为零，不可除）；UNKNOWN 显示未确认；FAILED 显示查询失败。
        </div>
      </ChartPanel>

      <ChartPanel title="每日趋势（同一范围）" :option="trendOption" body-padding="8px 18px 16px">
        <div class="chart-note">空值点表示当天没有可信数据，不补 0。</div>
      </ChartPanel>
    </div>

    <ChartPanel title="标签下钻（选择标签后 Q / Q÷K / Q÷N 才有分母）" style="margin-top: 14px">
      <template #extra>
        <el-select
          v-model="tagIds"
          multiple
          collapse-tags
          filterable
          clearable
          placeholder="全部标签"
          style="width: 260px"
          @change="onTagChange"
        >
          <el-option v-for="t in tagOptions" :key="t.id" :label="t.name" :value="t.id" />
        </el-select>
      </template>
      <div class="chart-note" style="margin-top: 0">
        标签来自基础配置的标签树（叶子优先）。选择后指标与证据同时收窄到同一 tagIds，不各查一套。
      </div>
    </ChartPanel>

    <!-- 证据列表：显示官方结果版本与命中标签 -->
    <ChartPanel :title="`证据 · ${countText(evidence.total)} 条`" style="margin-top: 14px">
      <template #extra>
        <el-select v-model="sentiment" clearable placeholder="全部情感" size="small" style="width: 120px" @change="reloadEvidence">
          <el-option label="好评" :value="1" />
          <el-option label="差评" :value="-1" />
        </el-select>
        <el-input v-model="keyword" clearable placeholder="正文关键词" size="small" style="width: 170px" @change="reloadEvidence" />
        <el-button size="small" :loading="evidenceLoading" @click="reloadEvidence">刷新</el-button>
      </template>
      <el-alert v-if="evidenceError" :title="evidenceError" type="error" show-icon :closable="false" style="margin-bottom: 10px" />
      <div class="evidence-meta">
        <el-tag v-if="evidence.resultVersion" size="small" effect="plain" type="info">
          官方结果版本 {{ evidence.resultVersion }}
        </el-tag>
        <el-tag v-if="drillMetricId" size="small" effect="plain" closable @close="clearMetric">指标 {{ drillMetricId }}</el-tag>
        <el-tag v-for="id in tagIds" :key="id" size="small" effect="plain" closable @close="removeTag(id)">
          {{ tagLabel(id) }}
        </el-tag>
        <span class="muted">第 {{ evidencePage }} 页 · 每页 {{ pageSize }} 条</span>
      </div>
      <el-table
        :data="evidence.items"
        size="small"
        stripe
        v-loading="evidenceLoading"
        empty-text="当前条件下没有证据"
        @row-click="openDetail"
      >
        <el-table-column label="正文" min-width="300" show-overflow-tooltip>
          <template #default="{ row }"><span class="comment-cell">{{ row.content }}</span></template>
        </el-table-column>
        <el-table-column prop="sku" label="商品" width="100" />
        <el-table-column prop="platform" label="平台" width="100" />
        <el-table-column label="情感" width="80" align="center">
          <template #default="{ row }">
            <span class="sent-tag" :class="sentClass(row.sentimentLabel)">{{ row.sentimentLabel || '—' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="命中标签" min-width="150">
          <template #default="{ row }">
            <span v-for="t in hitTags(row)" :key="t" class="tag-chip">{{ t }}</span>
            <span v-if="!hitTags(row).length" class="muted">—</span>
          </template>
        </el-table-column>
        <el-table-column label="结果版本" width="100" align="right">
          <template #default="{ row }">{{ row.resultVersion ?? '—' }}</template>
        </el-table-column>
        <el-table-column label="时间" width="130">
          <template #default="{ row }">{{ fmtTime(row.publishTime) }}</template>
        </el-table-column>
      </el-table>
      <el-pagination
        layout="total,prev,pager,next"
        :total="Number(evidence.total) || 0"
        :page-size="pageSize"
        :current-page="evidencePage"
        @current-change="onPage"
      />
    </ChartPanel>

    <el-drawer :model-value="!!detail" title="评论原文" size="560px" @close="detail = null">
      <template v-if="detail">
        <div class="detail-meta">
          <el-tag size="small" effect="plain">{{ detail.platform || '—' }}</el-tag>
          <el-tag size="small" effect="plain">{{ detail.sku || '—' }}</el-tag>
          <span class="sent-tag" :class="sentClass(detail.sentimentLabel)">{{ detail.sentimentLabel || '—' }}</span>
          <span class="muted">{{ fmtTime(detail.publishTime) }}</span>
        </div>
        <p class="full-comment">{{ detail.content }}</p>
        <dl class="kv-list">
          <dt>官方评论 ID</dt>
          <dd>{{ detail.officialKey || detail.commentId }}</dd>
          <dt>内部评论 ID</dt>
          <dd>{{ detail.commentId }}</dd>
          <dt>结果版本</dt>
          <dd>{{ detail.resultVersion ?? '—' }}</dd>
        </dl>
        <div class="detail-tags">
          <div class="muted">全部标签</div>
          <span v-for="t in detail.tags || []" :key="t.tagId" class="tag-chip" :class="{ 'is-hit': (detail.hitTagIds || []).includes(t.tagId) }">
            {{ t.name }}
          </span>
        </div>
      </template>
    </el-drawer>
  </div>
</template>

<script setup>
import { computed, inject, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import QueryFilterBar from '@/components/QueryFilterBar.vue'
import DataStatusBar from '@/components/DataStatusBar.vue'
import ChartPanel from '@/components/ChartPanel.vue'
import { dimensionApi } from '@/api'
import { queryApi } from '@/api/queryApi'
import { chartBase } from '@/composables/useECharts'
import { useAskStore } from '@/composables/useAskStore'
import {
  buildQueryRequest,
  countText,
  defaultFilters,
  datasetDefaultWindow,
  metricDisplay
} from '@/utils/query.mjs'

const route = useRoute()
const dataset = inject('dataset', ref(null))

const filters = reactive(defaultFilters())
let dateSelected = false
// 商品分析页的筛选也是「当前数据」：浮窗提问按这里的范围走
const askStore = useAskStore()
const skuOptions = ref([])
const platformOptions = ref([])
const tagOptions = ref([])
const tagIds = ref([])
const resolution = ref(null)
const resolveError = ref('')
const resolving = ref(false)

const metricsData = ref(null)
const loading = ref(false)
const error = ref('')

const evidence = reactive({ items: [], total: 0, resultVersion: '' })
const evidenceLoading = ref(false)
const evidenceError = ref('')
const evidencePage = ref(1)
const pageSize = 20
const drillMetricId = ref('')
const sentiment = ref(null)
const keyword = ref('')
const detail = ref(null)

let epoch = 0
let controller = null
let evEpoch = 0
let evController = null

const DEFAULT_METRICS = ['T', 'C', 'N', 'K', 'N/T', 'N/C']

const metricRows = computed(() =>
  (metricsData.value?.metrics || []).map((m) => ({
    ...m,
    status: String(m.status || 'OK').toUpperCase(),
    display: metricDisplay(m)
  }))
)

const trendOption = computed(() => {
  const pts = metricsData.value?.points || []
  if (!pts.length) return null
  const valueOf = (p, key) => (String(p.status || 'OK').toUpperCase() === 'FAILED' ? null : p[key])
  return {
    ...chartBase,
    legend: { data: ['评论量', '确认负面', '负面率'], top: 0 },
    grid: { left: 10, right: 14, top: 34, bottom: 6, containLabel: true },
    xAxis: { type: 'category', data: pts.map((p) => String(p.bucket || '').slice(5)), axisLabel: { hideOverlap: true } },
    yAxis: [
      { type: 'value', name: '条', splitNumber: 4 },
      { type: 'value', name: '%', splitNumber: 4 }
    ],
    series: [
      { name: '评论量', type: 'bar', barMaxWidth: 20, data: pts.map((p) => valueOf(p, 'total')) },
      { name: '确认负面', type: 'bar', barMaxWidth: 20, data: pts.map((p) => valueOf(p, 'negative')) },
      { name: '负面率', type: 'line', yAxisIndex: 1, symbolSize: 6, connectNulls: false, data: pts.map((p) => valueOf(p, 'negativeRate')) }
    ]
  }
})

function statusTagType(status) {
  if (status === 'OK') return 'success'
  if (status === 'ZERO') return 'info'
  if (status === 'FAILED') return 'danger'
  if (status === 'UNKNOWN') return 'warning'
  return 'info'
}

function fmtTime(v) {
  if (!v) return '—'
  return String(v).replace('T', ' ').slice(0, 16)
}

function sentClass(label) {
  if (label === '好评') return 'good'
  if (label === '差评') return 'bad'
  return 'mid'
}

function tagLabel(id) {
  const found = tagOptions.value.find((t) => String(t.id) === String(id))
  return found ? found.name : `#${id}`
}

/** 命中标签：优先用后端 hitTagIds，再用 tags 映射名字 */
function hitTags(row) {
  const hits = row.hitTagIds || []
  const list = (row.tags || []).filter((t) => hits.includes(t.tagId) || hits.map(String).includes(String(t.tagId)))
  return (list.length ? list : (row.tags || [])).map((t) => t.name).slice(0, 4)
}

function queryBody() {
  return buildQueryRequest({ ...filters, datasetKey: filters.datasetKey || dataset.value?.datasetKey })
}

async function resolveCurrent() {
  const value = String(filters.value || '').trim()
  if (!value) {
    resolution.value = null
    resolveError.value = '先填写要解析的商品值'
    return null
  }
  resolving.value = true
  resolveError.value = ''
  try {
    const data = await queryApi.resolve({ kind: filters.kind, value, datasetKey: filters.datasetKey || dataset.value?.datasetKey })
    resolution.value = data?.resolution || null
    return resolution.value
  } catch (e) {
    if (e?.canceled) return null
    resolution.value = e.payload?.resolution || null
    resolveError.value = e.message || '商品解析失败'
    return resolution.value
  } finally {
    resolving.value = false
  }
}

function pickCandidate(sku) {
  filters.kind = 'SKU'
  filters.value = sku
  reloadAll()
}

function onFilter(next) {
  dateSelected ||= next.from !== filters.from || next.to !== filters.to
  Object.assign(filters, next)
  reloadAll()
}

function resetFilters() {
  dateSelected = false
  Object.assign(filters, defaultFilters({ datasetKey: filters.datasetKey, ...datasetDefaultWindow(dataset.value) }))
  tagIds.value = []
  drillMetricId.value = ''
  if (skuOptions.value.length) {
    filters.kind = 'SKU'
    filters.value = skuOptions.value[0].code || skuOptions.value[0].sku
  }
  reloadAll()
}

function onTagChange() {
  reloadAll()
}

function removeTag(id) {
  tagIds.value = tagIds.value.filter((x) => String(x) !== String(id))
  reloadAll()
}

function drillMetric(row) {
  drillMetricId.value = row.metricId
  evidencePage.value = 1
  loadEvidence()
}

function clearMetric() {
  drillMetricId.value = ''
  evidencePage.value = 1
  loadEvidence()
}

function onPage(p) {
  evidencePage.value = p
  loadEvidence()
}

function reloadEvidence() {
  evidencePage.value = 1
  loadEvidence()
}

async function loadMetrics() {
  const value = String(filters.value || '').trim()
  if (!value) {
    metricsData.value = null
    return
  }
  const my = ++epoch
  if (controller) controller.abort()
  controller = new AbortController()
  loading.value = true
  error.value = ''
  try {
    const metricIds = [...DEFAULT_METRICS]
    if (tagIds.value.length) metricIds.push('Q', 'Q/K', 'Q/N')
    const body = { ...queryBody(), metricIds, tagIds: [...tagIds.value] }
    const data = await queryApi.metrics(body, { signal: controller.signal })
    if (my !== epoch) return
    metricsData.value = data
    resolution.value = data?.resolution || null
  } catch (e) {
    if (my !== epoch || e?.canceled) return
    error.value = e.message || '指标查询失败（未把失败显示成 0）'
    metricsData.value = null
  } finally {
    if (my === epoch) loading.value = false
  }
}

async function loadEvidence() {
  const value = String(filters.value || '').trim()
  if (!value) {
    evidence.items = []
    evidence.total = 0
    return
  }
  const my = ++evEpoch
  if (evController) evController.abort()
  evController = new AbortController()
  evidenceLoading.value = true
  evidenceError.value = ''
  try {
    const body = {
      query: queryBody(),
      metricId: drillMetricId.value || undefined,
      tagIds: [...tagIds.value],
      sentiment: sentiment.value ?? undefined,
      keyword: keyword.value || undefined,
      page: evidencePage.value,
      size: pageSize
    }
    const data = await queryApi.evidence(body, { signal: evController.signal })
    if (my !== evEpoch) return
    evidence.items = data?.items || []
    evidence.total = data?.total || 0
    evidence.resultVersion = data?.resultVersion || ''
  } catch (e) {
    if (my !== evEpoch || e?.canceled) return
    evidenceError.value = e.message || '证据查询失败'
    evidence.items = []
    evidence.total = 0
  } finally {
    if (my === evEpoch) evidenceLoading.value = false
  }
}

async function reloadAll() {
  await loadMetrics()
  await loadEvidence()
}

function openDetail(row) {
  detail.value = row
}

/** 深链接：sku/series/spu/alias + tagId + from/to */
function applyRouteQuery() {
  const q = route.query || {}
  const read = (k) => (typeof q[k] === 'string' ? q[k] : '')
  let touched = false
  for (const kind of ['sku', 'spu', 'series', 'alias']) {
    const v = read(kind)
    if (v) {
      filters.kind = kind.toUpperCase()
      filters.value = v
      touched = true
      break
    }
  }
  const from = read('from') || read('startDate')
  const to = read('to') || read('endDate')
  if (from && to) {
    dateSelected = true
    filters.from = from.slice(0, 10)
    filters.to = shiftDay(to.slice(0, 10), 1)
    touched = true
  }
  if (read('tagId')) {
    const n = Number(read('tagId'))
    tagIds.value = Number.isFinite(n) ? [n] : []
    touched = true
  }
  if (read('datasetKey')) filters.datasetKey = read('datasetKey')
  return touched
}

watch(
  () => [filters.datasetKey, filters.kind, filters.value, filters.from, filters.to, filters.platforms],
  () => {
    askStore.replaceScope({
      datasetKey: filters.datasetKey || dataset.value?.datasetKey,
      sku: filters.kind === 'SKU' ? String(filters.value || '') : '',
      from: filters.from || '',
      to: filters.to ? shiftDay(filters.to, -1) : '',
      platforms: filters.platforms
    })
  },
  { immediate: true, deep: true }
)

function shiftDay(s, n) {
  const [y, m, d] = String(s).split('-').map(Number)
  const date = new Date(y, (m || 1) - 1, d || 1)
  date.setDate(date.getDate() + n)
  return `${date.getFullYear()}-${String(date.getMonth() + 1).padStart(2, '0')}-${String(date.getDate()).padStart(2, '0')}`
}

/** 标签树扁平化：叶子优先，但仍保留中间层供筛选 */
function flattenTags(nodes, out = [], prefix = '') {
  for (const n of nodes || []) {
    const path = prefix ? `${prefix} / ${n.name}` : n.name
    const kids = n.children || []
    if (kids.length) {
      flattenTags(kids, out, path)
    } else {
      out.push({ id: n.id, name: path })
    }
  }
  return out
}

async function bootstrap() {
  const [opts, tree] = await Promise.all([
    dimensionApi.filters().catch(() => null),
    dimensionApi.tagTree().catch(() => null)
  ])
  if (opts) {
    skuOptions.value = opts.skus || []
    platformOptions.value = (opts.channels || []).map((c) => c.name).filter(Boolean)
  }
  if (tree) {
    const flat = flattenTags(Array.isArray(tree) ? tree : tree?.children || tree?.tags || [])
    tagOptions.value = flat.slice(0, 500)
  }
  applyRouteQuery()
  if (!dateSelected) Object.assign(filters, datasetDefaultWindow(dataset.value))
  if (!filters.value && skuOptions.value.length) {
    filters.kind = 'SKU'
    filters.value = skuOptions.value[0].code || skuOptions.value[0].sku
  }
  await reloadAll()
}

watch(
  () => route.query,
  () => {
    if (applyRouteQuery()) reloadAll()
  }
)

watch(dataset, (d) => {
  if (!d?.datasetKey) return
  const previousDataset = filters.datasetKey
  const window = datasetDefaultWindow(d)
  const changedWindow = !dateSelected && (filters.from !== window.from || filters.to !== window.to)
  filters.datasetKey = d.datasetKey
  if (changedWindow) Object.assign(filters, window)
  if (filters.value && (previousDataset !== d.datasetKey || changedWindow)) reloadAll()
})
onMounted(bootstrap)
onBeforeUnmount(() => {
  epoch += 1
  evEpoch += 1
  if (controller) controller.abort()
  if (evController) evController.abort()
  controller = null
  evController = null
})
</script>

<style scoped>
.metric-val {
  font-weight: 600;
}
.metric-val.is-na,
.metric-val.is-zero {
  color: #9aa3af;
}
.metric-val.is-unknown {
  color: #b45309;
  font-weight: 500;
}
.metric-val.is-fail {
  color: var(--eagle-bad);
  font-weight: 500;
}
.evidence-meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin-bottom: 10px;
  font-size: 12.5px;
}
.muted {
  color: #8a93a3;
  font-size: 12px;
}
.chart-note {
  font-size: 12px;
  color: #7b8494;
  margin-top: 8px;
  line-height: 1.6;
}
.detail-meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin-bottom: 10px;
}
.full-comment {
  white-space: pre-wrap;
  line-height: 1.9;
  color: #1f2937;
}
.detail-tags {
  margin-top: 16px;
  line-height: 2;
}
.tag-chip.is-hit {
  background: #fff1e6;
  border-color: #ffd7b8;
  color: #b45309;
  font-weight: 600;
}
</style>
