<template>
  <div>
    <el-alert v-if="error" :title="error" type="error" :closable="false" style="margin-bottom:12px" />
    <div class="filter-bar">
      <div class="filter-bar__item" style="flex: 1; min-width: 320px">
        <span class="filter-bar__label">关键词</span>
        <el-input v-model="keyword" clearable placeholder="例如：保湿 / 卡粉 / 演示护肤精华A"
                  @keyup.enter="search">
          <template #append>
            <el-button :icon="Search" @click="search">搜索</el-button>
          </template>
        </el-input>
      </div>
      <div class="filter-bar__item">
        <span class="filter-bar__label">品类</span>
        <el-select v-model="categoryId" placeholder="全部品类" clearable style="width: 140px">
          <el-option v-for="c in options.categories" :key="c.id" :label="c.name" :value="c.id" />
        </el-select>
      </div>
      <div class="filter-bar__item">
        <span class="filter-bar__label">渠道</span>
        <el-select v-model="channelId" placeholder="全部渠道" clearable style="width: 130px">
          <el-option v-for="c in options.channels" :key="c.id" :label="c.name" :value="c.id" />
        </el-select>
      </div>
      <div class="filter-bar__item">
        <span class="filter-bar__label">商品/SKU</span>
        <el-select v-model="sku" placeholder="全部商品" clearable filterable style="width: 170px">
          <el-option v-for="s in options.skus" :key="s.code" :label="s.name" :value="s.code" />
        </el-select>
      </div>
      <div class="filter-bar__item">
        <span class="filter-bar__label">情感</span>
        <el-radio-group v-model="sentiment" size="small" @change="page=1;search()">
          <el-radio-button label="">全部</el-radio-button>
          <el-radio-button label="好评">好评</el-radio-button>
          <el-radio-button label="中评">中评</el-radio-button>
          <el-radio-button label="差评">差评</el-radio-button>
        </el-radio-group>
      </div>
      <div class="filter-bar__item">
        <span class="filter-bar__label">日期</span>
        <el-date-picker v-model="dateRange" type="daterange" value-format="YYYY-MM-DD" range-separator="至" start-placeholder="开始" end-placeholder="结束" style="width: 240px" @change="search" />
      </div>
      <div class="filter-bar__item" style="margin-left: auto">
        <el-button :icon="RefreshLeft" @click="reset">重置</el-button>
        <el-button type="primary" :icon="Download" :disabled="!result.total" @click="download">导出</el-button>
      </div>
    </div>

    <!-- 当前取数范围：数据集 + 批次 + 日期，三者共同决定这一页看到哪些评论 -->
    <div class="scope-bar">
      <span class="scope-bar__label">当前范围</span>
      <el-tag type="info" effect="plain" size="small">数据集：{{ scopeDatasetLabel }}</el-tag>
      <el-tag v-if="batchNo" type="warning" effect="plain" size="small" closable @close="clearBatch">
        批次：{{ batchNo }}
      </el-tag>
      <el-tag v-else type="info" effect="plain" size="small">批次：不限（数据集 + 日期）</el-tag>
      <el-tag effect="plain" size="small">{{ dateRange?.[0] }} ~ {{ dateRange?.[1] }}</el-tag>
      <el-tag effect="plain" size="small">商品：{{ sku || '全部商品' }}</el-tag>
      <el-tag v-if="platformFilter" effect="plain" size="small">平台：{{ platformFilter }}</el-tag>
      <el-tag v-if="sentiment" effect="plain" size="small" type="danger">只看{{ sentiment }}</el-tag>
      <el-tag v-if="tagId" effect="plain" size="small" type="warning">标签 #{{ tagId }}</el-tag>
      <span class="muted">列表、翻页、导出使用同一范围</span>
    </div>

    <!-- 命中结果口径卡 -->
    <div class="metric-grid">
      <MetricCard label="命中评论" :value="result.total" unit="条"
                  :foot="hitFoot"
                  icon="Search" color="rgba(30,111,255,0.12)" />
      <MetricCard label="好评率" :value="goodRate" unit="%"
                  :foot="`好评 ${result.goodCount || 0} 条`"
                  icon="CircleCheckFilled" color="rgba(22,163,74,0.12)" />
      <MetricCard label="差评率" :value="badRate" unit="%"
                  :foot="`差评 ${result.badCount || 0} 条`"
                  icon="CircleCloseFilled" color="rgba(239,68,68,0.12)" />
      <MetricCard label="情感指数 PSI" :value="result.psi" unit="%"
                  :foot="`中评 ${result.midCount || 0} 条不计入分母`"
                  icon="DataLine" color="rgba(0,180,166,0.12)" />
    </div>

    <!-- 情感构成：一条堆叠条，替代重复的饼图 -->
    <div class="eagle-card" style="margin-bottom: 14px">
      <div class="eagle-card__body" v-if="result.total > 0">
        <div class="sent-bar">
          <div class="sent-bar__seg good" :style="{ width: (goodRate || 0) + '%' }">
            <span v-if="goodRate > 8">好评 {{ goodRate }}%</span>
          </div>
          <div class="sent-bar__seg mid" :style="{ width: (midRate || 0) + '%' }">
            <span v-if="midRate > 8">中评 {{ midRate }}%</span>
          </div>
          <div class="sent-bar__seg bad" :style="{ width: (badRate || 0) + '%' }">
            <span v-if="badRate > 8">差评 {{ badRate }}%</span>
          </div>
        </div>
        <div class="chart-note">
          口径：好评率 / 差评率分母为命中评论中的有效情感分类总数（正面＋中性＋负面）；
          PSI = (好评 − 差评) ÷ (好评 + 差评) × 100%，分母不含中评。
          <template v-if="!result.total && searched">没有命中记录，请换个关键词或放宽筛选。</template>
        </div>
      </div>
      <div class="empty-tip" v-else-if="searched">未命中任何评论</div>
    </div>

    <!-- 结果列表 -->
    <div class="eagle-card">
      <div class="eagle-card__head">
        <div class="eagle-card__title">
          评论结果
          <b style="color: var(--eagle-primary); margin-left: 6px">{{ Number(resultTotal).toLocaleString() }} 条</b>
          <span class="muted" style="font-weight: 400; margin-left: 10px">按发表时间降序</span>
        </div>
        <div class="muted">筛选（含情感/关键词）已计入全部命中口径</div>
      </div>
      <div class="eagle-card__body">
        <div class="result-list" v-loading="loading">
          <div class="result-item" v-for="c in pagedRecords" :key="c.id">
            <div class="result-item__head">
              <span :class="['sent-tag', sentClass(c.sentimentLabel)]">{{ c.sentimentLabel }}</span>
              <b class="result-item__title">{{ c.productTitle || c.sku }}</b>
              <span class="muted">{{ c.channelName || '—' }} · {{ c.brandName || '—' }}</span>
              <span class="muted" style="margin-left: auto">{{ formatDateTime(c.publishTime) }}</span>
            </div>
            <div class="result-item__text" v-html="highlight(c.content)" />
            <div class="result-item__tags" v-if="(c.tags || []).length">
              <span class="tag-chip" v-for="t in c.tags.slice(0, 6)" :key="t">{{ t }}</span>
            </div>
          </div>
          <div class="empty-tip" v-if="!pagedRecords.length && !loading">暂无评论</div>
        </div>
        <div style="display: flex; justify-content: space-between; align-items: center; margin-top: 12px">
          <span class="muted">关键词高亮只作用于本页展示，导出为全量命中结果</span>
          <el-pagination v-model:current-page="page" :page-size="pageSize" :total="filteredTotal"
                         layout="total, prev, pager, next" />
        </div>
      </div>
    </div>
  </div>
</template>

<script setup>
import { computed, inject, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { Download, RefreshLeft, Search } from '@element-plus/icons-vue'
import MetricCard from '@/components/MetricCard.vue'
import { analysisApi, dimensionApi, searchApi } from '@/api'
import { formatDateTime, pct as calcPct, sentClass, toNumber } from '@/utils/display.mjs'

const route = useRoute()

const keyword = ref('')
const tagId = ref(null)
const categoryId = ref(null)
const channelId = ref(null)
const sku = ref(null)
const sentiment = ref('')
const dateRange = ref(null)
const error = ref('')
const dataset = inject('dataset', ref(null))
const searched = ref(false)
const loading = ref(false)
const page = ref(1)
const pageSize = 20
const options = ref({ categories: [], channels: [], skus: [] })
// 导入页「查评论」带来的批次：精确匹配，列表/翻页/导出必须同一范围（null = 不限批次）
const batchNo = ref(null)
// 看板「原评论」抽屉跳过来时带上的平台（对应 ES 的 source 字段，逗号分隔可多值）
const platformFilter = ref('')
// 请求标识：快速切日期/筛选时，旧响应回来不得覆盖当前页
let searchEpoch = 0
// 范围条显示本次实际查询的数据集：链接里带了就以链接为准，否则用当前演示数据集
const scopeDatasetLabel = computed(() => {
  const fromRoute = route.query.datasetKey ? String(route.query.datasetKey) : ''
  return fromRoute || dataset.value?.name || dataset.value?.datasetKey || '默认演示数据集'
})
const result = ref({ records: [], total: 0, goodCount: 0, midCount: 0, badCount: 0, psi: null })

const resultTotal = computed(() => toNumber(result.value.total, 0) || 0)
const goodRate = computed(() => result.value.goodRate ?? calcPct(result.value.goodCount, resultTotal.value))
const midRate = computed(() => calcPct(result.value.midCount, resultTotal.value))
const badRate = computed(() => result.value.badRate ?? calcPct(result.value.badCount, resultTotal.value))
const hitFoot = computed(() => {
  if (keyword.value) return `关键词「${keyword.value}」`
  if (tagId.value) return '按标签筛选'
  return '全部评论'
})

const pagedRecords = computed(() => result.value.records || [])
const filteredTotal = computed(() => resultTotal.value)

function sentimentValue() {
  if (sentiment.value === '好评') return 1
  if (sentiment.value === '中评') return 0
  if (sentiment.value === '差评') return -1
  return undefined
}

function escapeHtml(s) {
  return (s || '').replace(/[&<>"]/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]))
}

function highlight(content) {
  const text = escapeHtml(content)
  const kw = keyword.value.trim()
  if (!kw) return text
  const safe = escapeHtml(kw).replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
  return text.replace(new RegExp(safe, 'gi'), (m) => `<mark>${m}</mark>`)
}

async function loadOptions() {
  const data = await dimensionApi.filters()
  options.value = { categories: data.categories || [], channels: data.channels || [], skus: data.skus || [] }
}

async function search() {
  const epoch = ++searchEpoch
  loading.value = true
  try {
    error.value = ''
    const data = await searchApi.comments({
      keyword: keyword.value || undefined,
      tagId: tagId.value || undefined,
      categoryId: categoryId.value || undefined,
      channelId: channelId.value || undefined,
      sku: sku.value || undefined,
      datasetKey: route.query.datasetKey ? String(route.query.datasetKey) : dataset.value?.datasetKey,
      batchNo: batchNo.value || undefined,
      platform: platformFilter.value || undefined,
      sentiment: sentimentValue(),
      startDate: dateRange.value?.[0],
      endDate: dateRange.value?.[1],
      page: page.value,
      size: pageSize
    })
    if (epoch !== searchEpoch) return
    const next = data || { records: [], total: 0, psi: null }
    next.total = toNumber(next.total, 0) || 0
    next.goodCount = toNumber(next.goodCount, 0) || 0
    next.midCount = toNumber(next.midCount, 0) || 0
    next.badCount = toNumber(next.badCount, 0) || 0
    result.value = next
    searched.value = true
  } catch (e) {
    if (epoch !== searchEpoch) return
    error.value = e.message || '搜索失败，未把失败显示成 0 条'
    result.value = { records: [], total: 0, goodCount: null, midCount: null, badCount: null, psi: null }
    searched.value = true
  } finally {
    if (epoch === searchEpoch) loading.value = false
  }
}

function clearBatch() {
  batchNo.value = null
  page.value = 1
  search()
}

function reset() {
  keyword.value = ''
  batchNo.value = null
  platformFilter.value = ''
  tagId.value = null
  categoryId.value = null
  channelId.value = null
  sku.value = null
  sentiment.value = ''
  dateRange.value = dataset.value?.defaultStartDate ? [dataset.value.defaultStartDate, dataset.value.defaultEndDate] : null
  page.value = 1
  search()
}

function download() {
  window.open(analysisApi.exportUrl({
    keyword: keyword.value || undefined,
    tagId: tagId.value || undefined,
    categoryId: categoryId.value || undefined,
    channelId: channelId.value || undefined,
    sku: sku.value || undefined,
    datasetKey: route.query.datasetKey ? String(route.query.datasetKey) : dataset.value?.datasetKey,
    batchNo: batchNo.value || undefined,
    platform: platformFilter.value || undefined,
    sentiment: sentimentValue(),
    startDate: dateRange.value?.[0],
    endDate: dateRange.value?.[1]
  }), '_blank')
}

/**
 * 按链接重建筛选：每一次跳转都是一份新的范围，链接里没有的项必须回到空/默认，
 * 否则从别的页面跳过来会带着上一次的批次、商品或标签，看到的数据对不上。
 */
function applyRouteQuery(q) {
  keyword.value = q.keyword ? String(q.keyword) : ''
  tagId.value = q.tagId ? String(q.tagId) : null
  categoryId.value = q.categoryId ? Number(q.categoryId) : null
  channelId.value = q.channelId ? Number(q.channelId) : null
  sku.value = q.sku ? String(q.sku) : null
  batchNo.value = q.batchNo ? String(q.batchNo) : null
  platformFilter.value = q.platform ? String(q.platform) : ''
  sentiment.value = ['差评', '中评', '好评'].includes(q.sentiment) ? String(q.sentiment) : ''
  if (q.startDate && q.endDate) {
    dateRange.value = [String(q.startDate), String(q.endDate)]
  } else {
    dateRange.value = dataset.value?.defaultStartDate
      ? [dataset.value.defaultStartDate, dataset.value.defaultEndDate] : null
  }
}

onMounted(async () => {
  await loadOptions()
  applyRouteQuery(route.query)
  await search()
})

watch(() => route.query, async (q) => {
  applyRouteQuery(q)
  page.value = 1
  await search()
}, { deep: true })
</script>

<style scoped>
.muted { font-size: 12px; color: var(--eagle-text-2); }
.scope-bar {
  display: flex; align-items: center; gap: 8px; flex-wrap: wrap;
  margin: 0 0 12px; padding: 8px 12px; border-radius: 8px;
  background: var(--eagle-bg-2, #f7f8fa);
}
.scope-bar__label { font-size: 12px; font-weight: 600; color: var(--eagle-text-2); }
.sent-bar {
  display: flex; height: 26px; border-radius: 13px; overflow: hidden; background: #f1f3f7;
}
.sent-bar__seg {
  display: flex; align-items: center; justify-content: center;
  font-size: 12px; color: #fff; font-weight: 600; transition: width .4s ease; min-width: 0;
}
.sent-bar__seg.good { background: #16a34a; }
.sent-bar__seg.mid { background: #f59e0b; }
.sent-bar__seg.bad { background: #ef4444; }
.chart-note { font-size: 11.5px; color: #9ca3af; margin-top: 10px; line-height: 1.7; }
.result-item { padding: 14px 0; border-bottom: 1px solid var(--eagle-border); }
.result-item:last-child { border-bottom: none; }
.result-item__head { display: flex; align-items: center; gap: 10px; margin-bottom: 8px; }
.result-item__title { font-size: 13.5px; color: var(--eagle-text); }
.result-item__text { font-size: 13.5px; line-height: 1.7; color: #374151; }
.result-item__text :deep(mark) { background: rgba(255, 106, 0, 0.18); color: #b45309; padding: 0 2px; border-radius: 2px; }
.result-item__tags { margin-top: 8px; }
</style>
