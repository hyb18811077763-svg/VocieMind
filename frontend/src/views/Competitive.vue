<template>
  <div>
    <el-alert title="按品类共同维度对比；当前评分使用整句情感近似，不能视为维度级模型评价。问题词按现有规则匹配，数据集/模拟数据仅供演示。" type="info" :closable="false"/>
    <!-- 筛选：我方 / 竞品 1 对 1，统一时间与渠道 -->
    <div class="filter-bar">
      <div class="filter-bar__item">
        <span class="filter-bar__label">我方商品</span>
        <el-select v-model="filters.mine" filterable style="width: 170px" @change="mineChanged">
          <el-option v-for="s in skuOptions" :key="s.code" :label="s.name" :value="s.code" />
        </el-select>
      </div>
      <div class="vs-badge">VS</div>
      <div class="filter-bar__item">
        <span class="filter-bar__label">对比商品</span>
        <el-select v-model="filters.other" filterable style="width: 170px" @change="load">
          <el-option v-for="s in competitorOptions" :key="s.code" :label="s.name" :value="s.code"
                     :disabled="s.code === filters.mine" />
        </el-select>
      </div>
      <div class="filter-bar__item">
        <span class="filter-bar__label">时间</span>
        <el-radio-group v-model="filters.days" size="small" @change="load">
          <el-radio-button :label="7">近7天</el-radio-button>
          <el-radio-button :label="30">近30天</el-radio-button>
        </el-radio-group>
      </div>
      <div class="filter-bar__item">
        <span class="filter-bar__label">渠道</span>
        <el-select v-model="filters.channelId" placeholder="全部共同渠道" clearable style="width: 160px" @change="load">
          <el-option v-for="c in channels" :key="c.id" :label="c.name" :value="c.id" />
        </el-select>
      </div>
      <div class="filter-bar__item" style="margin-left: auto">
        <el-button type="primary" size="small" :icon="Refresh" :loading="loading" @click="load">刷新</el-button>
      </div>
    </div>

    <!-- 双方样本量与共同维度数 -->
    <div class="summary-bar" v-if="overview">
      <div class="summary-bar__item">
        我方有效评论 <b>{{ fmt(overview.mineCount) }}</b> 条
      </div>
      <div class="summary-bar__item">
        竞品有效评论 <b>{{ fmt(overview.otherCount) }}</b> 条
      </div>
      <div class="summary-bar__item">
        共同维度 <b>{{ overview.commonDims }}</b> 项
      </div>
    </div>
    <div class="summary-bar summary-bar--muted" v-else>
      <div class="summary-bar__item">{{ loading ? '加载中…' : '请选择双方商品' }}</div>
    </div>

    <div class="grid grid-1-1">
      <ChartPanel title="口碑维度对比">
        <template #extra><span class="muted">各维度得分 0—100，越高越好</span></template>
        <div ref="radarEl" class="chart-box" />
      </ChartPanel>

      <ChartPanel title="维度差距明细">
        <template #extra><span class="muted">分差 = 我方 − 竞品 · 单位：分</span></template>
        <div class="gap-summary" v-if="overview?.mainGap">
          主要差距：{{ overview.mainGap }}
        </div>
        <el-table :data="dims" size="small" stripe max-height="300" v-loading="loading">
          <el-table-column prop="name" label="维度" min-width="110" />
          <el-table-column label="我方" width="80" align="right">
            <template #default="{ row }">
              <span v-if="row.sufficient" class="num">{{ row.mine }}</span>
              <span v-else class="insufficient">样本不足</span>
            </template>
          </el-table-column>
          <el-table-column label="竞品" width="80" align="right">
            <template #default="{ row }">
              <span v-if="row.sufficient" class="num">{{ row.other }}</span>
              <span v-else class="insufficient">样本不足</span>
            </template>
          </el-table-column>
          <el-table-column label="分差" width="90" align="right">
            <template #default="{ row }">
              <span :class="['delta', row.delta > 0 ? 'up' : (row.delta < 0 ? 'down' : '')]">
                {{ row.delta > 0 ? '+' : '' }}{{ row.delta }}
              </span>
            </template>
          </el-table-column>
          <el-table-column label="双方样本" width="110" align="right">
            <template #default="{ row }">
              <span class="sample">{{ row.mineN }} / {{ row.otherN }}</span>
            </template>
          </el-table-column>
        </el-table>
        <div class="chart-note">样本不足时不评分，不做看似精确的排名。</div>
      </ChartPanel>
    </div>

    <div class="grid grid-1-1">
      <ChartPanel title="口碑差距变化">
        <template #extra>
          <div class="head-tools">
            <el-select v-model="selectedDim" size="small" style="width: 140px" @change="loadTrendAndIssues">
              <el-option v-for="d in dims" :key="d.name" :label="d.name" :value="d.name" />
            </el-select>
            <span class="muted">{{ granularityText }}</span>
          </div>
        </template>
        <div class="gap-summary" v-if="trend?.mainGap">{{ trend.mainGap }}</div>
        <div ref="trendEl" class="chart-box" />
        <div class="chart-note">周期得分按该周期评论总数计算；样本不足的周期不连线补零。</div>
      </ChartPanel>

      <ChartPanel title="重点口碑差异">
        <template #extra>
          <div class="head-tools">
            <el-select v-model="selectedDim" size="small" style="width: 140px" @change="loadTrendAndIssues">
              <el-option v-for="d in dims" :key="d.name" :label="d.name" :value="d.name" />
            </el-select>
            <span class="muted">负面提及率越低越好</span>
          </div>
        </template>
        <div ref="issueEl" class="chart-box" />
        <el-table :data="issueRows" size="small" class="issue-table">
          <el-table-column prop="issue" label="问题" width="110" />
          <el-table-column label="我方提及率" width="110" align="right">
            <template #default="{ row }"><span class="num">{{ row.mineRate }}%</span></template>
          </el-table-column>
          <el-table-column label="竞品提及率" width="110" align="right">
            <template #default="{ row }"><span class="num">{{ row.otherRate }}%</span></template>
          </el-table-column>
          <el-table-column label="差距" width="140" align="right">
            <template #default="{ row }">
              <span :class="['delta', row.delta > 0 ? 'down' : 'up']">
                我方{{ row.delta > 0 ? '高' : '低' }} {{ Math.abs(row.delta) }} 个百分点
              </span>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="100" align="center" fixed="right">
            <template #default="{ row }">
              <el-button link type="primary" size="small" @click="openEvidence(row)">查看证据</el-button>
            </template>
          </el-table-column>
        </el-table>
        <div class="chart-note">仅展示 3 项重点差异；同一评论同一问题只计一次，各问题提及率不必合计 100%。</div>
      </ChartPanel>
    </div>

    <div class="page-note">
      <el-icon><InfoFilled /></el-icon>
      维度得分 = 该维度正面评论数 ÷ 有效情感评论数 × 100；问题负面提及率 = 涉及该问题的负面评论数 ÷ 该商品当前范围全部有效评论数 × 100。
      同时间同渠道不保证抽样代表性，覆盖差异或样本不足时已提示，口碑差异只提示核查，不能直接认定产品缺陷。
    </div>

    <!-- 查看证据：按机型左右对照相关评论 -->
    <el-drawer v-model="evidence" :title="`查看证据 · ${evidenceIssue || ''}`" size="72%">
      <div class="evidence-filter">
        <el-tag size="small" effect="plain">维度：{{ selectedDim }}</el-tag>
        <el-tag size="small" effect="plain">问题：{{ evidenceIssue }}</el-tag>
        <el-tag size="small" effect="plain">时间：近{{ filters.days }}天</el-tag>
        <el-tag size="small" effect="plain">渠道：{{ channelText }}</el-tag>
      </div>
      <div class="evidence-cols">
        <div class="evidence-col" v-loading="evidenceLoading">
          <div class="evidence-col__title">我方 · {{ filters.mine }}（{{ evidenceMine.length }} 条）</div>
          <div class="evidence-item" v-for="c in evidenceMine" :key="'m' + c.id">
            <div class="evidence-item__text" v-html="highlight(c.content)" />
            <div class="evidence-item__meta">
              <span :class="['sent-tag', c.sentiment > 0 ? 'good' : (c.sentiment < 0 ? 'bad' : 'mid')]">{{ c.sentimentLabel }}</span>
              <span>{{ (c.channelName || '') + ' · ' + (c.publishTime || '').slice(0, 10) }}</span>
            </div>
          </div>
          <div class="empty-tip" v-if="!evidenceMine.length">该问题在我方暂无匹配评论</div>
        </div>
        <div class="evidence-col" v-loading="evidenceLoading">
          <div class="evidence-col__title">竞品 · {{ filters.other }}（{{ evidenceOther.length }} 条）</div>
          <div class="evidence-item" v-for="c in evidenceOther" :key="'o' + c.id">
            <div class="evidence-item__text" v-html="highlight(c.content)" />
            <div class="evidence-item__meta">
              <span :class="['sent-tag', c.sentiment > 0 ? 'good' : (c.sentiment < 0 ? 'bad' : 'mid')]">{{ c.sentimentLabel }}</span>
              <span>{{ (c.channelName || '') + ' · ' + (c.publishTime || '').slice(0, 10) }}</span>
            </div>
          </div>
          <div class="empty-tip" v-if="!evidenceOther.length">该问题在竞品暂无匹配评论</div>
        </div>
      </div>
    </el-drawer>
  </div>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { Refresh, InfoFilled } from '@element-plus/icons-vue'
import * as echarts from 'echarts'
import ChartPanel from '@/components/ChartPanel.vue'
import { analysisApi, competitiveApi, dimensionApi } from '@/api'
import { chartBase } from '@/composables/useECharts'

const MINE_COLOR = '#315dda'
const OTHER_COLOR = '#4cbad9'

const filters = ref({ mine: '', other: '', days: 30, channelId: null })
const channels = ref([])
const skuOptions = ref([])
const products = ref([]), categories = ref([])
function rootCategory(id){const seen=new Set();while(id!=null&&!seen.has(id)){seen.add(id);const c=categories.value.find(c=>c.id===id);if(!c?.parentId)return id;id=c.parentId}return id}
const competitorOptions=computed(()=>{const mine=products.value.find(p=>p.sku===filters.value.mine);return skuOptions.value.filter(s=>s.code!==filters.value.mine&&products.value.some(p=>p.sku===s.code&&rootCategory(p.categoryId)===rootCategory(mine?.categoryId)))})
async function mineChanged(){if(!competitorOptions.value.some(p=>p.code===filters.value.other))filters.value.other=competitorOptions.value[0]?.code||'';overview.value=null;trend.value=null;issues.value=null;await load()}
const dims = ref([])
const overview = ref(null)
const trend = ref(null)
const issues = ref(null)
const selectedDim = ref('')
const loading = ref(false)

const radarEl = ref(null)
const trendEl = ref(null)
const issueEl = ref(null)

const evidence = ref(false)
const evidenceLoading = ref(false)
const evidenceIssue = ref('')
const evidenceMine = ref([])
const evidenceOther = ref([])

let radarChart = null
let trendChart = null
let issueChart = null

const granularityText = computed(() => '日粒度 · 缺样本不补零')
const channelText = computed(() => {
  if (!filters.value.channelId) return '全部共同渠道'
  const c = channels.value.find((x) => x.id === filters.value.channelId)
  return c ? c.name : '全部共同渠道'
})
const issueRows = computed(() => issues.value?.issues || [])

function fmt(n) {
  return Number(n || 0).toLocaleString()
}

// ------------------------------------------------------------ 加载

async function loadOptions() {
  const data = await dimensionApi.filters()
  products.value=await dimensionApi.products();categories.value=data.categories||[]
  channels.value = data.channels || []
  skuOptions.value = data.skus || []
  if (!filters.value.mine && skuOptions.value.length) {
    filters.value.mine = skuOptions.value[0].code
  }
  if (!filters.value.other && skuOptions.value.length > 1) {
    filters.value.other = competitorOptions.value[0]?.code || ''
  }
  if (!filters.value.mine || !filters.value.other) return
  const d = await competitiveApi.dims()
  dims.value = d || []
  if (!selectedDim.value && dims.value.length) {
    selectedDim.value = dims.value[0].name
  }
}

async function load() {
  if (!filters.value.mine || !filters.value.other || filters.value.mine === filters.value.other) return
  loading.value = true
  try {
    overview.value = await competitiveApi.overview(params())
    dims.value=overview.value?.dims || []
    if (dims.value.length && !dims.value.some((d) => d.name === selectedDim.value)) {
      selectedDim.value = dims.value[0].name
    }
    await loadTrendAndIssues()
    renderRadar()
  } finally {
    loading.value = false
  }
}

async function loadTrendAndIssues() {
  if (!selectedDim.value || !dims.value.length) return
  const p = { ...params(), dim: selectedDim.value }
  const [tr, is] = await Promise.all([competitiveApi.trend(p), competitiveApi.issues(p)])
  trend.value = tr
  issues.value = is
  renderTrend()
  renderIssues()
}

function params() {
  return {
    mine: filters.value.mine,
    other: filters.value.other,
    days: filters.value.days,
    channelId: filters.value.channelId || undefined, granularity: 'day'
  }
}

// ------------------------------------------------------------ 图表

function renderRadar() {
  const el = radarEl.value
  if (!el || !overview.value) return
  if (!radarChart) radarChart = echarts.init(el)
  const list = overview.value.dims || []
  if (!list.length) {
    radarChart.clear()
    radarChart.setOption({
      ...chartBase,
      title: { text: '双方暂无样本量足够的共同维度', left: 'center', top: 'middle', textStyle: { fontSize: 13, color: '#9ca3af', fontWeight: 400 } }
    }, true)
    return
  }
  radarChart.setOption({
    ...chartBase,
    tooltip: { ...chartBase.tooltip, trigger: 'item', formatter: (p) => {
      const i = p.dataIndex
      const d = list[i]
      return `<b>${d.name}</b><br/>我方·${filters.value.mine}：${d.sufficient ? d.mine : '样本不足'}`
        + `<br/>竞品·${filters.value.other}：${d.sufficient ? d.other : '样本不足'}`
        + `<br/>分差：${d.delta > 0 ? '+' : ''}${d.delta} 分`
        + `<br/>样本：${d.mineN} / ${d.otherN}`
    } },
    legend: {
      data: [`我方·${filters.value.mine}`, `竞品·${filters.value.other}`],
      bottom: 0, icon: 'roundRect', itemWidth: 12, itemHeight: 6
    },
    radar: {
      indicator: list.map((d) => ({ name: d.name, max: 100 })),
      radius: '62%', center: ['50%', '48%'],
      axisName: { color: '#4b5563', fontSize: 12 },
      splitLine: { lineStyle: { color: '#e5e7eb' } },
      splitArea: { areaStyle: { color: ['rgba(248,250,252,0.6)', 'rgba(241,243,247,0.6)'] } },
      axisLine: { lineStyle: { color: '#e5e7eb' } }
    },
    series: [{
      type: 'radar',
      symbolSize: 4,
      data: [
        {
          name: `我方·${filters.value.mine}`, value: list.map((d) => d.sufficient ? d.mine : 0),
          lineStyle: { color: MINE_COLOR, width: 2 },
          itemStyle: { color: MINE_COLOR },
          areaStyle: { color: 'rgba(49,93,218,0.18)' }
        },
        {
          name: `竞品·${filters.value.other}`, value: list.map((d) => d.sufficient ? d.other : 0),
          lineStyle: { color: OTHER_COLOR, width: 2 },
          itemStyle: { color: OTHER_COLOR },
          areaStyle: { color: 'rgba(76,186,217,0.14)' }
        }
      ]
    }]
  }, true)
}

function renderTrend() {
  const el = trendEl.value
  if (!el) return
  if (!trendChart) trendChart = echarts.init(el)
  const points = trend.value?.points || []
  const weekly = trend.value?.granularity === 'week'
  trendChart.setOption({
    ...chartBase,
    tooltip: { ...chartBase.tooltip, axisPointer: { type: 'line' }, formatter: (params) => {
      const i = params[0]?.dataIndex
      const p = points[i]
      if (!p) return ''
      const delta = (p.mine != null && p.other != null) ? (p.mine - p.other) : null
      return `<b>${p.period}</b><br/>我方·${filters.value.mine}：${p.mine ?? '样本不足'}`
        + `<br/>竞品·${filters.value.other}：${p.other ?? '样本不足'}`
        + (delta != null ? `<br/>分差：${delta > 0 ? '+' : ''}${delta} 分` : '')
        + `<br/>样本：${p.mineN} / ${p.otherN}`
    } },
    legend: { data: [`我方·${filters.value.mine}`, `竞品·${filters.value.other}`], top: 4, right: 10, icon: 'roundRect', itemWidth: 12, itemHeight: 6 },
    grid: { left: 12, right: 16, top: 46, bottom: 8, containLabel: true },
    xAxis: {
      type: 'category', data: points.map((p) => p.period), boundaryGap: false,
      axisLine: { lineStyle: { color: '#e5e7eb' } }, axisLabel: { color: '#6b7280', fontSize: 11 }
    },
    yAxis: {
      type: 'value', min: 0, max: 100, name: '口碑得分（0—100）',
      nameTextStyle: { color: '#9ca3af', fontSize: 11 },
      splitLine: { lineStyle: { color: '#f1f3f7' } }, axisLabel: { color: '#6b7280' }
    },
    series: [
      { name: `我方·${filters.value.mine}`, type: 'line', smooth: false, showSymbol: true, symbol: 'circle', symbolSize: 5,
        connectNulls: false, data: points.map((p) => p.mine),
        lineStyle: { width: 2.5, color: MINE_COLOR }, itemStyle: { color: MINE_COLOR }, z: 5 },
      { name: `竞品·${filters.value.other}`, type: 'line', smooth: false, showSymbol: true, symbol: 'circle', symbolSize: 5,
        connectNulls: false, data: points.map((p) => p.other),
        lineStyle: { width: 2.5, color: OTHER_COLOR }, itemStyle: { color: OTHER_COLOR }, z: 5 }
    ]
  }, true)
  void weekly
}

function renderIssues() {
  const el = issueEl.value
  if (!el) return
  if (!issueChart) issueChart = echarts.init(el)
  const list = issueRows.value
  if (!list.length) {
    issueChart.clear()
    issueChart.setOption({
      ...chartBase,
      title: { text: '该维度下暂无可对比的问题', left: 'center', top: 'middle', textStyle: { fontSize: 13, color: '#9ca3af', fontWeight: 400 } }
    }, true)
    return
  }
  // 所有行共用同一横轴，必须从 0 起
  const max = Math.max(...list.flatMap((i) => [i.mineRate, i.otherRate]))
  const upper = Math.max(5, Math.ceil(max / 5) * 5)
  const labels = list.map((i) => i.issue).reverse()
  issueChart.setOption({
    ...chartBase,
    tooltip: { ...chartBase.tooltip, trigger: 'axis', axisPointer: { type: 'shadow' }, formatter: (params) => {
      const i = params[0]?.dataIndex
      const row = list[list.length - 1 - i]
      if (!row) return ''
      return `<b>${row.issue}</b><br/>我方·${filters.value.mine}：${row.mineRate}%（${row.mineCount}/${row.mineN}）`
        + `<br/>竞品·${filters.value.other}：${row.otherRate}%（${row.otherCount}/${row.otherN}）`
        + `<br/>差距：${row.delta > 0 ? '我方高' : '我方低'} ${Math.abs(row.delta)} 个百分点`
    } },
    legend: { data: [`我方·${filters.value.mine}`, `竞品·${filters.value.other}`], top: 4, right: 10, icon: 'roundRect', itemWidth: 12, itemHeight: 6 },
    grid: { left: 12, right: 66, top: 40, bottom: 8, containLabel: true },
    xAxis: {
      type: 'value', min: 0, max: upper, interval: upper / 4,
      axisLabel: { color: '#6b7280', formatter: '{value}%' },
      splitLine: { lineStyle: { color: '#f1f3f7' } }
    },
    yAxis: { type: 'category', data: labels, axisLine: { lineStyle: { color: '#e5e7eb' } }, axisLabel: { color: '#374151', fontSize: 12 } },
    series: [
      { name: `我方·${filters.value.mine}`, type: 'bar', barWidth: 12, barGap: '30%',
        data: [...list].reverse().map((i) => i.mineRate),
        itemStyle: { color: MINE_COLOR, borderRadius: [0, 4, 4, 0] },
        label: { show: true, position: 'right', formatter: '{c}%', color: '#4b5563', fontSize: 11 } },
      { name: `竞品·${filters.value.other}`, type: 'bar', barWidth: 12,
        data: [...list].reverse().map((i) => i.otherRate),
        itemStyle: { color: OTHER_COLOR, borderRadius: [0, 4, 4, 0] },
        label: { show: true, position: 'right', formatter: '{c}%', color: '#4b5563', fontSize: 11 } }
    ]
  }, true)
}

// ------------------------------------------------------------ 证据

async function openEvidence(row) {
  evidenceIssue.value = row.issue
  evidence.value = true
  evidenceLoading.value = true
  try {
    const [mine, other] = await Promise.all([
      analysisApi.comments({ sku: filters.value.mine, keyword: row.issue, startDate: daysAgo(filters.value.days), endDate: daysAgo(1), channelId: filters.value.channelId || undefined, sentiment: -1, size: 30 }),
      analysisApi.comments({ sku: filters.value.other, keyword: row.issue, startDate: daysAgo(filters.value.days), endDate: daysAgo(1), channelId: filters.value.channelId || undefined, sentiment: -1, size: 30 })
    ])
    evidenceMine.value = (mine?.records || []).filter((c) => c.sentiment < 0)
    evidenceOther.value = (other?.records || []).filter((c) => c.sentiment < 0)
  } finally {
    evidenceLoading.value = false
  }
}

function daysAgo(n) {
  const d = new Date()
  d.setDate(d.getDate() - n)
  return d.toISOString().slice(0, 10)
}

function highlight(text) {
  if (!text) return ''
  const kw = evidenceIssue.value
  if (!kw) return escapeHtml(text)
  return escapeHtml(text).split(kw).join(`<mark>${escapeHtml(kw)}</mark>`)
}

function escapeHtml(s) {
  return String(s).replace(/[&<>"]/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]))
}

function handleResize() {
  radarChart?.resize()
  trendChart?.resize()
  issueChart?.resize()
}

watch(() => [filters.value.days, filters.value.mine, filters.value.other], () => {})

onMounted(async () => {
  window.addEventListener('resize', handleResize)
  try {
    await loadOptions()
    await load()
  } catch (e) {
    console.error('竞品分析加载失败', e)
  }
})

onBeforeUnmount(() => {
  window.removeEventListener('resize', handleResize)
  radarChart?.dispose()
  trendChart?.dispose()
  issueChart?.dispose()
})
</script>

<style scoped>
.muted { font-size: 12px; color: var(--eagle-text-2); }
.vs-badge {
  width: 34px; height: 34px; border-radius: 50%;
  background: linear-gradient(135deg, var(--eagle-primary), var(--eagle-teal));
  color: #fff; font-weight: 700; font-size: 13px;
  display: flex; align-items: center; justify-content: center; flex-shrink: 0;
}
.summary-bar {
  display: flex; align-items: center;
  background: #eef4ff; border: 1px solid #dbe7ff;
  border-radius: var(--eagle-radius); padding: 12px 8px;
  margin-bottom: 14px; color: var(--eagle-text-2); font-size: 13px;
}
.summary-bar--muted { background: #f7f9fc; border-color: var(--eagle-border); }
.summary-bar__item {
  flex: 1; text-align: center;
  border-right: 1px solid #dbe7ff;
}
.summary-bar--muted .summary-bar__item { border-right-color: var(--eagle-border); }
.summary-bar__item:last-child { border-right: none; }
.summary-bar__item b { color: var(--eagle-primary); font-size: 18px; margin: 0 4px; }
.gap-summary {
  background: #fff7ed; color: #b45309; border: 1px solid #fed7aa;
  border-radius: 6px; padding: 8px 12px; font-size: 13px; margin-bottom: 10px;
}
.head-tools { display: flex; align-items: center; gap: 10px; }
.num { font-weight: 600; color: var(--eagle-text); }
.delta.up { color: var(--eagle-good); font-weight: 600; }
.delta.down { color: var(--eagle-bad); font-weight: 600; }
.insufficient { color: #9ca3af; font-size: 12px; }
.sample { color: var(--eagle-text-2); font-size: 12px; }
.chart-note { font-size: 11.5px; color: #9ca3af; margin-top: 8px; line-height: 1.5; }
.issue-table { margin-top: 8px; }
.page-note {
  display: flex; gap: 8px; align-items: flex-start;
  background: #f7f9fc; border: 1px solid var(--eagle-border); border-radius: var(--eagle-radius);
  padding: 12px 16px; font-size: 12px; color: var(--eagle-text-2); line-height: 1.7;
}
.page-note .el-icon { color: var(--eagle-primary); margin-top: 2px; flex-shrink: 0; }
.evidence-filter { display: flex; gap: 8px; margin-bottom: 14px; flex-wrap: wrap; }
.evidence-cols { display: grid; grid-template-columns: 1fr 1fr; gap: 16px; }
.evidence-col {
  background: #f7f9fc; border: 1px solid var(--eagle-border);
  border-radius: var(--eagle-radius); padding: 12px; max-height: 68vh; overflow-y: auto;
}
.evidence-col__title { font-size: 13px; font-weight: 600; margin-bottom: 10px; color: var(--eagle-text); }
.evidence-item { background: #fff; border: 1px solid var(--eagle-border); border-radius: 8px; padding: 10px 12px; margin-bottom: 8px; }
.evidence-item__text { font-size: 13px; line-height: 1.6; color: #374151; }
.evidence-item__text :deep(mark) { background: rgba(255, 106, 0, 0.18); color: #b45309; padding: 0 2px; border-radius: 2px; }
.evidence-item__meta { display: flex; gap: 10px; align-items: center; margin-top: 8px; font-size: 12px; color: #9ca3af; }
@media (max-width: 1280px) { .evidence-cols { grid-template-columns: 1fr; } }
</style>
