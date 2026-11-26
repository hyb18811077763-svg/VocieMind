<template>
  <div class="eagle-card">
    <div class="eagle-card__head">
      <div class="eagle-card__title">
        {{ title }}<InfoTip v-if="titleTip" :text="titleTip" />
      </div>
      <div class="eagle-card__extra"><slot name="extra" /></div>
    </div>
    <div class="eagle-card__body" :style="{ padding: bodyPadding }">
      <div v-if="option" ref="chartRef" :class="['chart-box', size]" />
      <slot />
    </div>
  </div>
</template>

<script setup>
import { onBeforeUnmount, onMounted, ref, watch, nextTick } from 'vue'
import * as echarts from 'echarts'
import InfoTip from '@/components/InfoTip.vue'

const props = defineProps({
  title: { type: String, required: true },
  /** 口径说明：显示在标题右侧的问号，把长注解从正文挪走 */
  titleTip: { type: String, default: '' },
  /** ECharts 配置项；变化即重绘 */
  option: { type: Object, default: null },
  size: { type: String, default: '' },
  bodyPadding: { type: String, default: '16px 18px' }
})

const emit = defineEmits(['chart-click'])
const chartRef = ref(null)
let chart = null

function render() {
  if (!chart || !props.option) return
  chart.setOption(props.option, true)
}

function resize() {
  chart?.resize()
}

/**
 * 事件分两类：点图元给 series 详情；点空白（例如柱子之间的日期刻度）按 x 轴换算成
 * dataIndex 再抛。只挂 chart.on('click') 的话，用户点「某一天」经常点不中，下钻就像坏了。
 */
function bindEvents() {
  chart.on('click', p => emit('chart-click', p))
  chart.getZr().on('click', event => {
    if (!props.option) return
    const point = [event.offsetX, event.offsetY]
    if (!chart.containPixel({ gridIndex: 0 }, point)) return
    const index = chart.convertFromPixel({ xAxisIndex: 0 }, point[0])
    if (index === undefined || Number.isNaN(Number(index))) return
    emit('chart-click', { componentType: 'axis', dataIndex: Math.round(Number(index)) })
  })
}

/**
 * 容器尺寸变化必须跟随重算：栅格从 1fr 变 2fr/1fr、侧栏收缩、浮窗停靠让位时
 * 只监听 window.resize 不够，canvas 会保持旧宽度并压到相邻面板上。
 */
let observer = null

onMounted(() => {
  if (!chartRef.value) return
  chart = echarts.init(chartRef.value)
  bindEvents()
  render()
  window.addEventListener('resize', resize)
  if (typeof ResizeObserver !== 'undefined') {
    observer = new ResizeObserver(() => resize())
    observer.observe(chartRef.value)
  }
})

watch(() => props.option, async () => {
  await nextTick()
  if (!chart && chartRef.value && props.option) {
    chart = echarts.init(chartRef.value)
    bindEvents()
    window.addEventListener('resize', resize)
  }
  render()
}, { deep: true })

onBeforeUnmount(() => {
  observer?.disconnect()
  observer = null
  window.removeEventListener('resize', resize)
  chart?.dispose()
  chart = null
})
</script>
