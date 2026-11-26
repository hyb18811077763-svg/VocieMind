<template>
  <div>
    <div class="filter-bar">
      <div class="filter-bar__item">
        <span class="filter-bar__label">对比维度</span>
        <el-radio-group v-model="targetType" @change="onTypeChange">
          <el-radio-button label="SKU">同一款产品</el-radio-button>
          <el-radio-button label="BRAND">同一家品牌</el-radio-button>
        </el-radio-group>
      </div>
      <div class="filter-bar__item">
        <span class="filter-bar__label">{{ targetType === 'SKU' ? '机型' : '品牌' }}</span>
        <el-select v-model="targetValue" placeholder="请选择" filterable style="width: 180px" @change="load">
          <el-option v-for="o in targetOptions" :key="o.code || o.id" :label="o.name"
                     :value="targetType === 'SKU' ? o.code : o.id" />
        </el-select>
      </div>
      <div class="filter-bar__item">
        <span class="filter-bar__label">对比粒度</span>
        <el-radio-group v-model="granularity" size="small">
          <el-radio-button label="daily">日</el-radio-button>
          <el-radio-button label="monthly">月</el-radio-button>
          <el-radio-button label="yearly">年</el-radio-button>
        </el-radio-group>
      </div>
      <div class="filter-bar__item">
        <span class="filter-bar__label">渠道</span>
        <el-select v-model="channelId" placeholder="全部渠道" clearable style="width: 140px" @change="load">
          <el-option v-for="c in channels" :key="c.id" :label="c.name" :value="c.id" />
        </el-select>
      </div>
      <div class="filter-bar__item" style="margin-left: auto">
        <el-button type="primary" size="small" :icon="Refresh" :loading="loading" @click="load">刷新</el-button>
      </div>
    </div>

    <div class="metric-grid" v-if="loaded">
      <MetricCard label="当前情感指数 PSI" :value="current?.psi" unit="%"
                  :delta="deltaPsi" delta-unit="pt" higher-is-better
                  :foot="`${current?.period || ''} 口径`" color="rgba(76,186,217,0.1)" />
      <MetricCard label="当前好评率" :value="current?.goodRate" unit="%"
                  :foot="`好评 ${current?.goodCount ?? 0} 条`" color="rgba(22,163,74,0.1)" />
      <MetricCard label="当前差评率" :value="current?.badRate" unit="%"
                  :foot="`差评 ${current?.badCount ?? 0} 条`" color="rgba(239,68,68,0.1)" />
      <MetricCard label="累计评论量" :value="totalCount" unit="条"
                  :foot="`覆盖 ${points.length} 个${granularityLabel}期`" color="rgba(49,93,218,0.09)" />
      <MetricCard label="较上一周期 PSI" :value="deltaPsi" unit="pt" delta-unit="pt"
                  :foot="deltaPsi === null ? '首个周期无环比' : (deltaPsi >= 0 ? '口碑向好 ↑' : '口碑劣化 ↓')"
                  :color="deltaPsi === null ? 'rgba(156,162,176,0.1)' : (deltaPsi >= 0 ? 'rgba(22,163,74,0.1)' : 'rgba(239,68,68,0.1)')" />
    </div>

    <ChartPanel :title="`${granularityLabel}度口碑历史对比`">
      <template #extra>
        <span class="muted">PSI / 好评率 / 差评率 三线对比 · 同一{{ targetType === 'SKU' ? '产品' : '品牌' }}</span>
      </template>
      <div ref="chartEl" class="chart-box" />
      <div class="chart-note">
        口径与看板一致：PSI = (好评 − 差评) ÷ (好评 + 差评) × 100%，分母不含中评；
        好评率 / 差评率分母为好评＋中评＋差评。
      </div>
    </ChartPanel>

    <ChartPanel :title="`${granularityLabel}度历史明细`" style="margin-top: 14px">
      <template #extra>
        <el-radio-group v-model="granularity" size="small">
          <el-radio-button label="daily">日</el-radio-button>
          <el-radio-button label="monthly">月</el-radio-button>
          <el-radio-button label="yearly">年</el-radio-button>
        </el-radio-group>
      </template>
      <el-table :data="tableRows" size="small" stripe v-loading="loading" max-height="480">
        <el-table-column prop="period" :label="`${granularityLabel}度`" width="130" />
        <el-table-column prop="total" label="评论量" width="100" align="right" />
        <el-table-column label="情感指数 PSI" width="170">
          <template #default="{ row }">
            <span :style="{ color: psiColor(row.psi), fontWeight: 600 }">{{ row.psi }}%</span>
            <span v-if="row.psiChange !== null" class="psi-change"
                  :class="row.psiChange >= 0 ? 'up' : 'down'">
              {{ row.psiChange >= 0 ? '+' : '' }}{{ row.psiChange }}
            </span>
          </template>
        </el-table-column>
        <el-table-column label="好评率" width="110" align="right">
          <template #default="{ row }"><span class="sent-tag good">{{ row.goodRate }}%</span></template>
        </el-table-column>
        <el-table-column label="差评率" width="110" align="right">
          <template #default="{ row }"><span class="sent-tag bad">{{ row.badRate }}%</span></template>
        </el-table-column>
        <el-table-column prop="goodCount" label="好评" width="90" align="right" />
        <el-table-column prop="midCount" label="中评" width="90" align="right" />
        <el-table-column prop="badCount" label="差评" width="90" align="right" />
      </el-table>
      <div class="chart-note">PSI 变化列是与上一周期的差值，单位为分；首个周期无环比显示「—」。</div>
    </ChartPanel>
  </div>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { Refresh } from '@element-plus/icons-vue'
import * as echarts from 'echarts'
import ChartPanel from '@/components/ChartPanel.vue'
import MetricCard from '@/components/MetricCard.vue'
import { dimensionApi, historyApi } from '@/api'
import { chartBase } from '@/composables/useECharts'

const targetType = ref('SKU')
const targetValue = ref(null)
const granularity = ref('daily')
const channelId = ref(null)
const data = ref({ daily: [], monthly: [], yearly: [] })
const options = ref({ skus: [], brands: [], channels: [] })
const loaded = ref(false)
const loading = ref(false)

const chartEl = ref(null)
let chart = null

const targetOptions = computed(() => (targetType.value === 'SKU' ? options.value.skus : options.value.brands))
const points = computed(() => data.value[granularity.value] || [])
const granularityLabel = computed(() => ({ daily: '日', monthly: '月', yearly: '年' }[granularity.value]))
const current = computed(() => points.value[points.value.length - 1])
const deltaPsi = computed(() => current.value?.psiChange ?? null)
const totalCount = computed(() => points.value.reduce((a, s) => a + (s.total || 0), 0))

const tableRows = computed(() => [...points.value].reverse())

function psiColor(psi) {
  if (psi >= 60) return '#16a34a'
  if (psi >= 30) return '#f59e0b'
  return '#ef4444'
}

function onTypeChange() {
  targetValue.value = null
  load()
}

async function loadOptions() {
  const d = await dimensionApi.filters()
  options.value = { skus: d.skus || [], brands: d.brands || [], channels: d.channels || [] }
  if (!targetValue.value && targetOptions.value.length) {
    targetValue.value = targetType.value === 'SKU' ? targetOptions.value[0].code : targetOptions.value[0].id
  }
}

async function load() {
  if (!targetValue.value) {
    loaded.value = false
    return
  }
  loading.value = true
  try {
    const params = targetType.value === 'SKU' ? { sku: targetValue.value } : { brandId: targetValue.value }
    if (channelId.value) params.channelId = channelId.value
    data.value = await historyApi.compare(params)
    loaded.value = true
    render()
  } finally {
    loading.value = false
  }
}

function render() {
  const el = chartEl.value
  if (!el) return
  if (!chart) chart = echarts.init(el)
  const list = points.value
  if (!list.length) {
    chart.clear()
    chart.setOption({
      ...chartBase,
      title: { text: '该对象暂无评论数据', left: 'center', top: 'middle', textStyle: { fontSize: 13, color: '#9ca3af', fontWeight: 400 } }
    }, true)
    return
  }
  chart.setOption({
    ...chartBase,
    tooltip: { ...chartBase.tooltip, axisPointer: { type: 'line' }, formatter: (params) => {
      const i = params[0]?.dataIndex
      const p = list[i]
      if (!p) return ''
      const rows = params.map((x) => `${x.marker}${x.seriesName}：${x.value}%`).join('<br/>')
      return `<b>${p.period}</b><br/>${rows}<br/>评论量：${p.total}`
    } },
    legend: { data: ['情感指数 PSI', '好评率', '差评率'], top: 4, right: 10, icon: 'roundRect', itemWidth: 10 },
    grid: { left: 12, right: 16, top: 46, bottom: 8, containLabel: true },
    xAxis: {
      type: 'category', data: list.map((p) => p.period), boundaryGap: false,
      axisLine: { lineStyle: { color: '#e5e7eb' } }, axisLabel: { color: '#6b7280', fontSize: 11 }
    },
    yAxis: {
      type: 'value', name: '%', nameTextStyle: { color: '#9ca3af', fontSize: 11 },
      splitLine: { lineStyle: { color: '#f1f3f7' } }, axisLabel: { color: '#6b7280' }
    },
    series: [
      { name: '情感指数 PSI', type: 'line', smooth: false, showSymbol: true, symbol: 'circle', symbolSize: 5,
        data: list.map((p) => p.psi), lineStyle: { width: 2.5, color: '#315dda' }, itemStyle: { color: '#315dda' }, z: 5 },
      { name: '好评率', type: 'line', smooth: false, showSymbol: false, connectNulls: false,
        data: list.map((p) => p.goodRate), lineStyle: { width: 2, color: '#16a34a' }, z: 3 },
      { name: '差评率', type: 'line', smooth: false, showSymbol: false, connectNulls: false,
        data: list.map((p) => p.badRate), lineStyle: { width: 2, color: '#ef4444' }, z: 3 }
    ]
  }, true)
}

function handleResize() {
  chart?.resize()
}

onMounted(async () => {
  window.addEventListener('resize', handleResize)
  try {
    await loadOptions()
    await load()
  } catch (e) {
    console.error('历史对比加载失败', e)
  }
})

onBeforeUnmount(() => {
  window.removeEventListener('resize', handleResize)
  chart?.dispose()
})
</script>

<style scoped>
.muted { font-size: 12px; color: var(--eagle-text-2); }
.chart-note { font-size: 11.5px; color: #9ca3af; margin-top: 8px; line-height: 1.6; }
.psi-change { margin-left: 8px; font-size: 12px; font-weight: 600; }
.psi-change.up { color: var(--eagle-good); }
.psi-change.down { color: var(--eagle-bad); }
</style>
