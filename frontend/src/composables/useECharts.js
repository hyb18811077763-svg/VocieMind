import { onBeforeUnmount, onMounted, shallowRef } from 'vue'
import * as echarts from 'echarts'

/**
 * ECharts 封装：自动 resize、组件卸载时销毁。
 *
 * @param elRef   容器 DOM 的 ref
 * @param getOption 可选，返回初始配置项的函数
 */
export function useECharts(elRef, getOption) {
  const chart = shallowRef(null)

  const render = (option) => {
    if (!chart.value || !option) return
    chart.value.setOption(option, true)
  }

  const resize = () => {
    chart.value?.resize()
  }

  onMounted(() => {
    if (!elRef.value) return
    chart.value = echarts.init(elRef.value)
    const option = typeof getOption === 'function' ? getOption() : null
    if (option) chart.value.setOption(option, true)
    window.addEventListener('resize', resize)
  })

  onBeforeUnmount(() => {
    window.removeEventListener('resize', resize)
    chart.value?.dispose()
    chart.value = null
  })

  return { chart, render, resize }
}

/** 品牌分类色板：前两色是品牌主色，其余按冷暖交替，保证多系列可辨（同时配合线型/标签） */
export const brandPalette = [
  '#315dda', // 认知蓝（主系列）
  '#4cbad9', // 声纹青（次系列）
  '#6d5bd0', // 紫（第三系列）
  '#ea6a12', // 橙（对比系列）
  '#1a9c8b', // 深青
  '#9b3fb0'  // 品红紫
]

/** 语义色：情感/风险在全站固定，不随分类色板漂移 */
export const semanticColor = {
  positive: '#16a34a',
  neutral: '#d97706',
  negative: '#dc2626',
  unknown: '#7c8aa5',
  risk: '#c2410c',
  accent: '#4cbad9',
  primary: '#315dda'
}

/** 统一图表风格：轴线、网格、图例、浮层一起改，避免各页面只换 color 导致风格割裂 */
export const chartBase = {
  color: brandPalette,
  textStyle: {
    fontFamily: "'PingFang SC','Microsoft YaHei',Arial,sans-serif",
    color: '#3c4a63'
  },
  tooltip: {
    trigger: 'axis',
    axisPointer: { type: 'shadow', shadowStyle: { color: 'rgba(49, 93, 218, 0.06)' } },
    backgroundColor: 'rgba(8, 13, 23, 0.94)',
    borderWidth: 0,
    padding: [8, 12],
    textStyle: { color: '#f2f7ff', fontSize: 12 },
    extraCssText: 'border-radius:8px;box-shadow:0 8px 24px rgba(8,13,23,.28)'
  },
  legend: {
    icon: 'roundRect',
    itemWidth: 10,
    itemHeight: 10,
    itemGap: 14,
    textStyle: { color: '#5b6b86', fontSize: 12 }
  },
  grid: { left: 12, right: 16, top: 40, bottom: 8, containLabel: true },
  categoryAxis: {
    axisLine: { lineStyle: { color: '#dfe5f0' } },
    axisTick: { show: false },
    axisLabel: { color: '#5b6b86', fontSize: 12 },
    splitLine: { show: false }
  },
  valueAxis: {
    axisLine: { show: false },
    axisTick: { show: false },
    axisLabel: { color: '#5b6b86', fontSize: 12 },
    splitLine: { lineStyle: { color: '#eef1f8', type: 'dashed' } }
  }
}

/** 旧名保留：页面里引用 sentimentColor 的地方继续可用，只是色值跟随品牌 */
export const sentimentColor = {
  '好评': semanticColor.positive,
  '中评': semanticColor.neutral,
  '差评': semanticColor.negative
}
