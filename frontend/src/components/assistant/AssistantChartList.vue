<script setup>
import AssistantMiniChart from './AssistantMiniChart.vue'

/**
 * 分析师回答里的图。只画 normalizeAnswer 已经适配好的序列，不在这里改数。
 */
defineProps({
  charts: { type: Array, default: () => [] }
})
</script>

<template>
  <div v-if="charts.length" class="chart-list">
    <AssistantMiniChart
      v-for="(chart, index) in charts"
      :key="`${chart.type}-${chart.title}-${index}`"
      :chart="chart"
    />
  </div>
</template>

<style scoped>
.chart-list {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(240px, 1fr));
  gap: 8px;
}
</style>
