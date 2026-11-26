<template>
  <div class="metric-card" :style="{ '--metric-color': tint }">
    <div v-if="icon" class="metric-card__icon" :style="{ background: tint }">
      <el-icon :size="18"><component :is="icon" /></el-icon>
    </div>
    <div class="metric-card__body">
      <div class="metric-card__label">{{ label }}</div>
      <div class="metric-card__value">
        {{ display }}<small v-if="unit && display !== '—'">{{ unit }}</small>
      </div>
      <div v-if="foot || delta !== null" class="metric-card__foot">
        <span v-if="delta !== null" class="metric-card__delta" :class="deltaClass">{{ deltaText }}</span>
        <span v-if="foot" :class="{ 'is-emphasis': emphasis }">{{ foot }}</span>
      </div>
    </div>
  </div>
</template>

<script setup>
import { computed } from 'vue'

const props = defineProps({
  label: { type: String, required: true },
  value: { type: [Number, String], default: '—' },
  unit: { type: String, default: '' },
  foot: { type: String, default: '' },
  /** 环比变化：百分比增长传 '%'（默认），百分点差异传 'pt' */
  delta: { type: Number, default: null },
  deltaUnit: { type: String, default: '%' },
  /** 环比方向反转：PSI 上升是好事 */
  higherIsBetter: { type: Boolean, default: false },
  color: { type: String, default: 'rgba(30,111,255,0.09)' },
  /** Element Plus 图标组件名（全局已注册），如 ChatDotRound */
  icon: { type: String, default: '' },
  /** 脚注是否强调（如「需优先核查」） */
  emphasis: { type: Boolean, default: false }
})

const display = computed(() => {
  if (props.value === null || props.value === undefined || props.value === '') return '—'
  if (typeof props.value === 'number') {
    return Number.isInteger(props.value) ? props.value.toLocaleString() : props.value.toFixed(2)
  }
  if (typeof props.value === 'string' && /^-?\d+(\.\d+)?$/.test(props.value.trim())) {
    const n = Number(props.value)
    return Number.isInteger(n) ? n.toLocaleString() : n.toFixed(2)
  }
  return props.value
})

const tint = computed(() => props.color)

const deltaSuffix = computed(() => (props.deltaUnit === 'pt' ? ' 个百分点' : '%'))

const deltaText = computed(() => {
  if (props.delta === null || props.delta === undefined) return ''
  const sign = props.delta > 0 ? '+' : ''
  return `较上期 ${sign}${Number(props.delta).toFixed(1)}${deltaSuffix.value}`
})

const deltaClass = computed(() => {
  if (props.delta === null || props.delta === 0) return ''
  const positive = props.delta > 0
  return positive === props.higherIsBetter ? 'up' : 'down'
})
</script>
