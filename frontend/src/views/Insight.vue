<template>
  <div>
    <FilterBar
      :model-value="filters"
      :categories="options.categories"
      :brands="options.brands"
      :channels="options.channels"
      :skus="options.skus"
      @change="onFilter"
    />

    <!-- 对比研究视角：先看整体水平，再下钻到具体机型 -->
    <div class="metric-grid">
      <MetricCard label="覆盖机型" :value="skuRank.length" unit="款"
                  foot="按情感指数降序" icon="Goods" color="rgba(49,93,218,0.12)" />
      <MetricCard label="口碑最优机型" :value="best?.name || '—'"
                  :foot="`PSI ${best?.psi ?? '—'}% · 好评率 ${best?.goodRate ?? '—'}%`"
                  icon="TrophyFilled" color="rgba(22,163,74,0.12)" />
      <MetricCard label="口碑最弱机型" :value="worst?.name || '—'"
                  :foot="`PSI ${worst?.psi ?? '—'}% · 差评率 ${worst?.badRate ?? '—'}%`"
                  icon="WarningFilled" color="rgba(239,68,68,0.12)" />
      <MetricCard label="机型平均 PSI" :value="avgPsi" unit="%"
                  :foot="`样本内 ${skuRank.length} 款机型算术平均`"
                  icon="DataLine" color="rgba(76,186,217,0.12)" />
    </div>

    <!-- 排行：适合横向比较，不是发现近期异常的入口（异常在鹰眼看板） -->
    <ChartPanel title="机型口碑排行">
      <template #extra>
        <el-radio-group v-model="rankDimension" size="small" @change="loadRanking">
          <el-radio-button label="sku">按机型</el-radio-button>
          <el-radio-button label="category">按品类</el-radio-button>
        </el-radio-group>
      </template>
      <el-table :data="rankRows" size="small" stripe v-loading="loading" max-height="420">
        <el-table-column label="#" width="60">
          <template #default="{ row }">
            <span :class="['rank-cell', row.rank <= 3 ? 'top' + row.rank : '']">{{ row.rank }}</span>
          </template>
        </el-table-column>
        <el-table-column prop="name" :label="rankDimension === 'sku' ? '机型' : '品类'" min-width="160" />
        <el-table-column prop="total" label="评论量" width="95" align="right" />
        <el-table-column label="情感指数" width="180">
          <template #default="{ row }">
            <div style="display: flex; align-items: center; gap: 8px">
              <span :style="{ color: psiColor(row.psi), fontWeight: 600, width: 52 }">{{ row.psi }}%</span>
              <div class="psi-bar" style="flex: 1">
                <div class="psi-bar__fill"
                     :style="{ width: Math.min(100, Math.max(0, row.psi)) + '%', background: psiColor(row.psi) }" />
              </div>
            </div>
          </template>
        </el-table-column>
        <el-table-column label="好评率" width="100" align="right">
          <template #default="{ row }"><span class="sent-tag good">{{ row.goodRate }}%</span></template>
        </el-table-column>
        <el-table-column label="差评率" width="100" align="right">
          <template #default="{ row }"><span class="sent-tag bad">{{ row.badRate }}%</span></template>
        </el-table-column>
        <el-table-column label="操作" width="110" align="center" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="gotoComments(row)">查看评论</el-button>
          </template>
        </el-table-column>
      </el-table>
      <div class="chart-note">
        PSI = (好评 − 差评) ÷ (好评 + 差评) × 100%，分母不含中评；排行适合横向比较，
        近期异常请到「鹰眼看板」的问题增长榜查看。
      </div>
    </ChartPanel>

    <div class="grid grid-2" style="margin-top: 14px">
      <ChartPanel title="渠道口碑对比" :option="channelOption">
        <template #extra><span class="muted">同一筛选下的跨渠道差异</span></template>
      </ChartPanel>
      <ChartPanel title="标签分布（四级标签树）" :option="treeOption">
        <template #extra><span class="muted">环上为一级模块，越靠外层级越细</span></template>
      </ChartPanel>
    </div>

    <div class="page-note">
      <el-icon><InfoFilled /></el-icon>
      按真实评论聚合；样本不足的机型不参与排行。
      <InfoTip text="坐标按真实数据绘制，不照描设计稿；「查看评论」会带上机型筛选进入评论列表。" />
    </div>
  </div>
</template>

<script setup>
import { computed, onMounted, reactive, ref } from 'vue'
import InfoTip from '@/components/InfoTip.vue'
import { useRouter } from 'vue-router'
import { InfoFilled } from '@element-plus/icons-vue'
import ChartPanel from '@/components/ChartPanel.vue'
import FilterBar from '@/components/FilterBar.vue'
import MetricCard from '@/components/MetricCard.vue'
import { analysisApi, dashboardApi, dimensionApi } from '@/api'
import { chartBase } from '@/composables/useECharts'
import { chartTree } from '@/utils/num'

const router = useRouter()

const filters = reactive({ period: 'day' })
const options = reactive({ categories: [], brands: [], channels: [], skus: [] })
const skuRank = ref([])
const catRank = ref([])
const treeData = ref([])
const channelData = ref([])
const rankDimension = ref('sku')
const loading = ref(false)

const rankRows = computed(() => (rankDimension.value === 'sku' ? skuRank.value : catRank.value))
const best = computed(() => skuRank.value[0])
const worst = computed(() => skuRank.value[skuRank.value.length - 1])
const avgPsi = computed(() => {
  if (!skuRank.value.length) return '—'
  const s = skuRank.value.reduce((acc, r) => acc + (r.psi || 0), 0)
  return (s / skuRank.value.length).toFixed(2)
})

function psiColor(psi) {
  if (psi >= 60) return '#16a34a'
  if (psi >= 30) return '#f59e0b'
  return '#ef4444'
}

function onFilter(v) {
  Object.assign(filters, v)
  load()
}

async function loadOptions() {
  const data = await dimensionApi.filters()
  options.categories = data.categories || []
  options.brands = data.brands || []
  options.channels = data.channels || []
  options.skus = data.skus || []
}

async function loadRanking() {
  const [sku, cat] = await Promise.all([
    dashboardApi.ranking({ ...filters, dimension: 'sku', limit: 20 }),
    dashboardApi.ranking({ ...filters, dimension: 'category', limit: 20 })
  ])
  skuRank.value = sku || []
  catRank.value = cat || []
}

async function load() {
  loading.value = true
  try {
    const params = { ...filters }
    await loadRanking()
    const [tt, cc] = await Promise.all([
      analysisApi.tagTree(params),
      analysisApi.channelCompare(params)
    ])
    treeData.value = chartTree(tt || [])
    channelData.value = cc || []
  } finally {
    loading.value = false
  }
}

function gotoComments(row) {
  router.push({ path: '/search', query: { sku: rankDimension.value === 'sku' ? row.name : undefined } })
}

const channelOption = computed(() => ({
  ...chartBase,
  tooltip: { ...chartBase.tooltip, trigger: 'axis', axisPointer: { type: 'cross' } },
  legend: { data: ['情感指数', '好评率', '差评率'], top: 4, right: 10, icon: 'roundRect', itemWidth: 10 },
  grid: { left: 12, right: 16, top: 46, bottom: 8, containLabel: true },
  xAxis: {
    type: 'category', data: channelData.value.map((c) => c.channel),
    axisLine: { lineStyle: { color: '#e5e7eb' } }, axisLabel: { color: '#6b7280' }
  },
  yAxis: {
    type: 'value', name: '%', nameTextStyle: { color: '#9ca3af', fontSize: 11 },
    splitLine: { lineStyle: { color: '#f1f3f7' } }, axisLabel: { color: '#6b7280' }
  },
  series: [
    { name: '情感指数', type: 'bar', barMaxWidth: 30, data: channelData.value.map((c) => c.psi),
      itemStyle: { color: '#315dda', borderRadius: [4, 4, 0, 0] },
      label: { show: true, position: 'top', color: '#4b5563', fontSize: 11 } },
    { name: '好评率', type: 'line', smooth: false, showSymbol: true, symbol: 'circle', symbolSize: 5,
      data: channelData.value.map((c) => c.goodRate),
      lineStyle: { width: 2, color: '#16a34a' }, itemStyle: { color: '#16a34a' } },
    { name: '差评率', type: 'line', smooth: false, showSymbol: true, symbol: 'circle', symbolSize: 5,
      data: channelData.value.map((c) => c.badRate),
      lineStyle: { width: 2, color: '#ef4444' }, itemStyle: { color: '#ef4444' } }
  ]
}))

const treeOption = computed(() => ({
  ...chartBase,
  tooltip: { trigger: 'item', formatter: '{b}：{c}（{d}%）' },
  series: [{
    type: 'sunburst',
    radius: ['12%', '86%'],
    data: treeData.value,
    label: { rotate: 'radial', fontSize: 11, color: '#4b5563' },
    itemStyle: { borderColor: '#fff', borderWidth: 1.5 },
    levels: [
      {},
      { itemStyle: { borderWidth: 3, borderColor: '#fff' } },
      { itemStyle: { borderWidth: 1.5, borderColor: '#fff' } }
    ]
  }]
}))

onMounted(async () => {
  try {
    await loadOptions()
    await load()
  } catch (e) {
    console.error('产品洞察加载失败', e)
  }
})
</script>

<style scoped>
.muted { font-size: 12px; color: var(--eagle-text-2); }
.chart-note { font-size: 11.5px; color: #9ca3af; margin-top: 8px; line-height: 1.6; }
</style>
