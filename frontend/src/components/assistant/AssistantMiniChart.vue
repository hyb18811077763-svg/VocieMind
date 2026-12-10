<script setup>
import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import * as echarts from 'echarts'

/**
 * 助手回显用的 140px 迷你图。
 *
 * 只消费接口给的 charts[]（type / title / unit / categories / series），不在前端改数，
 * 也不复用看板的 ChartPanel —— 那里带标题栏和工具栏，塞进对话会喧宾夺主。
 */
const props = defineProps({
  chart: { type: Object, required: true }
})

const elRef = ref(null)
let instance = null

const BAR_COLORS = ['#ef4444', '#f59e0b', '#94a3b8']
const LINE_COLORS = ['#315dda', '#94a3b8']

function buildOption(chart) {
  const unit = chart.unit || ''
  const series = Array.isArray(chart.series) ? chart.series : []
  if (chart.type === 'pie') {
    const data = (series[0]?.data || []).map((value, index) => ({
      name: chart.categories?.[index] ?? `项 ${index + 1}`,
      value
    }))
    return {
      tooltip: { trigger: 'item', backgroundColor: 'rgba(10,29,56,0.92)', borderWidth: 0, textStyle: { color: '#fff', fontSize: 11 } },
      series: [{
        type: 'pie',
        radius: ['46%', '72%'],
        center: ['50%', '52%'],
        data,
        label: { show: false },
        itemStyle: { borderColor: '#fff', borderWidth: 1 }
      }],
      color: ['#315dda', '#4cbad9', '#ea6a12', '#6d5bd0', '#ec4899', '#14b8a6', '#94a3b8']
    }
  }
  if (chart.type === 'bar') {
    const values = series[0]?.data || []
    return {
      grid: { left: 4, right: 26, top: 8, bottom: 4, containLabel: true },
      tooltip: { trigger: 'axis', axisPointer: { type: 'shadow' }, backgroundColor: 'rgba(10,29,56,0.92)', borderWidth: 0, textStyle: { color: '#fff', fontSize: 11 } },
      xAxis: { type: 'value', axisLabel: { show: false }, splitLine: { lineStyle: { color: '#eef2f8' } }, axisLine: { show: false }, axisTick: { show: false } },
      // Java 按差评率升序给 categories（最后一个是最差），默认轴序即为「越靠上越严重」
      yAxis: {
        type: 'category',
        data: chart.categories || [],
        axisLine: { show: false },
        axisTick: { show: false },
        axisLabel: { color: '#6b7280', fontSize: 10, width: 78, overflow: 'truncate' }
      },
      series: [{
        type: 'bar',
        barWidth: 12,
        data: values.map((value, index) => ({
          value,
          // 颜色跟着名次走：最后一位（最差）红、倒数第二橙、其余灰
          itemStyle: {
            color: BAR_COLORS[Math.max(0, values.length - 1 - index)] || '#94a3b8',
            borderRadius: [0, 6, 6, 0]
          }
        })),
        label: {
          show: true,
          position: 'right',
          color: '#6b7280',
          fontSize: 10,
          formatter: ({ value }) => (value == null ? '' : `${value}${unit}`)
        }
      }]
    }
  }
  // 折线：缺日用 null 断点，绝不补 0，否则会被读成「差评率为 0」
  const multiSeries = series.length > 1
  return {
    // 多条线（总量/负面量）常驻图例：颜色与线一致，窄屏自动换行，不遮挡坐标轴。
    legend: multiSeries ? {
      show: true,
      top: 0,
      left: 0,
      right: 0,
      icon: 'roundRect',
      itemWidth: 10,
      itemHeight: 6,
      itemGap: 10,
      textStyle: { color: '#6b7280', fontSize: 10 },
      data: series.map((item) => item.name || '')
    } : { show: false },
    grid: { left: 4, right: 12, top: multiSeries ? 24 : 10, bottom: 4, containLabel: true },
    tooltip: { trigger: 'axis', backgroundColor: 'rgba(10,29,56,0.92)', borderWidth: 0, textStyle: { color: '#fff', fontSize: 11 } },
    xAxis: {
      type: 'category',
      boundaryGap: false,
      data: chart.categories || [],
      axisLine: { lineStyle: { color: '#eef2f8' } },
      axisTick: { show: false },
      axisLabel: { color: '#9ca3af', fontSize: 10 }
    },
    // 双轴：差评率（%）与负面评论数（条）量纲不同，共用一个轴会让人误读量级
    yAxis: chart.dualAxis === true && series.length > 1
      ? [
          { type: 'value', name: unit || '', nameTextStyle: { fontSize: 9, color: '#9ca3af' }, axisLabel: { color: '#9ca3af', fontSize: 10, formatter: (value) => `${value}${unit}` }, splitLine: { lineStyle: { color: '#eef2f8' } } },
          { type: 'value', name: chart.countUnit || '条', nameTextStyle: { fontSize: 9, color: '#9ca3af' }, axisLabel: { color: '#9ca3af', fontSize: 10 }, splitLine: { show: false } }
        ]
      : { type: 'value', axisLabel: { color: '#9ca3af', fontSize: 10, formatter: (value) => `${value}${unit}` }, splitLine: { lineStyle: { color: '#eef2f8' } } },
    series: series.map((item, index) => ({
      name: item.name,
      type: 'line',
      yAxisIndex: chart.dualAxis === true && series.length > 1 && index > 0 ? 1 : 0,
      data: item.data,
      connectNulls: false,
      smooth: false,
      symbolSize: 5,
      lineStyle: { width: 2, color: LINE_COLORS[index % LINE_COLORS.length] },
      itemStyle: { color: LINE_COLORS[index % LINE_COLORS.length] }
    }))
  }
}

function render() {
  if (!instance) return
  instance.setOption(buildOption(props.chart), true)
}

function resize() {
  instance?.resize()
}

onMounted(() => {
  if (!elRef.value) return
  instance = echarts.init(elRef.value)
  render()
  window.addEventListener('resize', resize)
})

onBeforeUnmount(() => {
  window.removeEventListener('resize', resize)
  instance?.dispose()
  instance = null
})

watch(() => props.chart, render, { deep: true })
</script>

<template>
  <div class="mini-chart">
    <div class="mini-chart__h">
      <span>{{ chart.title }}</span>
      <small v-if="chart.unit">单位 {{ chart.unit }}</small>
    </div>
    <div ref="elRef" class="mini-chart__box"></div>
  </div>
</template>

<style scoped>
.mini-chart {
  background: #fafbfe;
  border: 1px solid #f0f3f9;
  border-radius: 8px;
  padding: 8px 8px 4px;
  min-width: 0;
}
.mini-chart__h {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 4px 2px;
  font-size: 11px;
  color: #6b7280;
}
.mini-chart__h small {
  color: #9ca3af;
}
.mini-chart__box {
  height: 140px;
}
</style>
