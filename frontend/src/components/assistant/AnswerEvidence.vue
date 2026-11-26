<script setup>
import AssistantMiniChart from './AssistantMiniChart.vue'

/**
 * 数据回显：指标卡 → 迷你图 → 差评摘录 → 可折叠来源 → 跳转。
 *
 * 所有数字都来自 Java 组装的 evidence，前端不再算差评率 / PSI / 环比；
 * 缺哪块就不渲染哪块，不画空白占位。
 */
const props = defineProps({
  evidence: { type: Object, default: null },
  // 回显对象名与窗口兜底：老记录可能只有顶层 skuName，没有 evidence
  skuName: { type: String, default: '' },
  windowStart: { type: String, default: '' },
  windowEnd: { type: String, default: '' }
})

const emit = defineEmits(['jump'])

function fmt(value) {
  if (value === null || value === undefined) return '—'
  if (typeof value === 'number') {
    // 60.0 → 60；-33.33 → -33.33，和预览一致
    return Number.isInteger(value) ? String(value) : String(Math.round(value * 100) / 100)
  }
  return String(value)
}

function objectName() {
  return props.evidence?.skuName || props.skuName || '全盘'
}

function windowText() {
  const start = props.evidence?.windowStart || props.windowStart
  const end = props.evidence?.windowEnd || props.windowEnd
  if (start && end && start !== end) return `${start} 至 ${end}`
  return end || start || ''
}

function deltaClass(item) {
  if (!item?.deltaText) return ''
  if (item.deltaDirection === 'up') return 'delta-up'
  if (item.deltaDirection === 'down') return 'delta-down'
  return ''
}

function deltaArrow(item) {
  if (!item?.deltaText) return ''
  if (item.deltaDirection === 'up') return '↑ '
  if (item.deltaDirection === 'down') return '↓ '
  return ''
}

function quoteMeta(quote) {
  return [quote.productTitle, quote.commentDate, quote.tagName].filter(Boolean).join(' · ')
}

function hasMetrics() {
  return Array.isArray(props.evidence?.metrics) && props.evidence.metrics.length > 0
}

function hasCharts() {
  return Array.isArray(props.evidence?.charts) && props.evidence.charts.length > 0
}

function hasQuotes() {
  return Array.isArray(props.evidence?.quotes) && props.evidence.quotes.length > 0
}

function hasSources() {
  return Array.isArray(props.evidence?.sources) && props.evidence.sources.length > 0
}

function hasLinks() {
  return Array.isArray(props.evidence?.links) && props.evidence.links.length > 0
}

function hasFollowups() {
  return Array.isArray(props.evidence?.actionFollowups) && props.evidence.actionFollowups.length > 0
}

function hasAny() {
  return hasMetrics() || hasCharts() || hasQuotes() || hasFollowups() || hasSources() || hasLinks()
}

/** 跟进卡左边框按优先级着色：P0 红、P1 橙、P2 灰。 */
function followupClass(item) {
  const priority = String(item?.priority || 'P2').toUpperCase()
  if (priority === 'P0' || priority === 'HIGH') return 'fu--p0'
  if (priority === 'P1' || priority === 'MEDIUM' || priority === 'MID') return 'fu--p1'
  return 'fu--p2'
}
</script>

<template>
  <div v-if="hasAny()" class="echo">
    <div class="echo__title">数据回显 · 对象 {{ objectName() }} · {{ windowText() }}</div>

    <div v-if="hasMetrics()" class="echo-metrics">
      <div v-for="item in evidence.metrics" :key="item.key" class="echo-card">
        <div class="echo-card__label">{{ item.label }}</div>
        <div class="echo-card__value">
          {{ fmt(item.value) }}<small v-if="item.unit">{{ item.unit }}</small>
        </div>
        <!-- 没有前一日数据时 Java 不给 deltaText，这里就不画箭头，更不写 0 -->
        <div v-if="item.deltaText" class="echo-card__delta">
          <span :class="deltaClass(item)">{{ deltaArrow(item) }}{{ item.deltaText }}</span>
        </div>
      </div>
    </div>

    <div v-if="hasCharts()" class="echo-charts">
      <AssistantMiniChart
        v-for="(chart, index) in evidence.charts"
        :key="`${chart.type}-${index}`"
        :chart="chart"
      />
    </div>

    <div v-if="hasQuotes()" class="quotes">
      <div v-for="quote in evidence.quotes" :key="quote.id || quote.content" class="quote">
        <div class="quote__meta">
          <span>{{ quoteMeta(quote) }}</span>
          <span v-if="quote.sentimentLabel" class="tag-chip">{{ quote.sentimentLabel }}</span>
        </div>
        <div>“{{ quote.content }}”</div>
      </div>
    </div>

    <div v-if="hasFollowups()" class="followups">
      <div class="followups__h">建议跟进</div>
      <div class="followups__list">
        <div
          v-for="item in evidence.actionFollowups"
          :key="item.actionId"
          class="fu"
          :class="followupClass(item)"
        >
          <div class="fu__top">
            <span class="fu__layer">{{ item.layerLabel }}</span>
            <span class="fu__pri">{{ item.priority }}</span>
            <span class="fu__owner">{{ item.owner }}</span>
          </div>
          <div class="fu__title">{{ item.title }}</div>
          <div v-if="item.watchMetric" class="fu__meta">盯：{{ item.watchMetric }}</div>
          <div v-if="item.expectedEffect" class="fu__meta">目标：{{ item.expectedEffect }}</div>
        </div>
      </div>
      <div class="followups__note">{{ evidence.disclaimer || 'AI 建议，仅供参考，不替代人工决策。' }}</div>
    </div>

    <details v-if="hasSources()" class="source">
      <summary>数据来源</summary>
      <div class="source__body">
        <div v-for="(source, index) in evidence.sources" :key="index" class="source__row">{{ source }}</div>
      </div>
    </details>

    <div v-if="hasLinks()" class="echo-actions">
      <button
        v-for="link in evidence.links"
        :key="link.label"
        type="button"
        class="btn"
        :class="{ 'btn--primary': link.route === '/dashboard' }"
        @click="emit('jump', link)"
      >
        {{ link.label }}
      </button>
    </div>
  </div>
</template>

<style scoped>
.echo {
  margin-top: 10px;
  padding-top: 10px;
  border-top: 1px solid #eef2f8;
}
.echo__title {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 8px;
  font-size: 12px;
  font-weight: 700;
  color: #1f2937;
}
.echo-metrics {
  display: grid;
  grid-template-columns: repeat(4, 1fr);
  gap: 8px;
  margin-bottom: 10px;
}
.echo-card {
  position: relative;
  overflow: hidden;
  padding: 8px 10px;
  background: #f8faff;
  border: 1px solid #eef2f8;
  border-radius: 8px;
}
.echo-card__label {
  font-size: 11px;
  color: #6b7280;
}
.echo-card__value {
  margin-top: 2px;
  font-size: 18px;
  font-weight: 700;
  line-height: 1.2;
  letter-spacing: -0.3px;
}
.echo-card__value small {
  margin-left: 1px;
  font-size: 11px;
  font-weight: 500;
  color: #6b7280;
}
.echo-card__delta {
  margin-top: 4px;
  font-size: 11px;
  color: #6b7280;
}
.delta-up {
  color: #16a34a;
  font-weight: 600;
}
.delta-down {
  color: #ef4444;
  font-weight: 600;
}
.echo-charts {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 8px;
  margin-bottom: 10px;
}
.quotes {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin-bottom: 10px;
}
.quote {
  padding: 8px 10px;
  font-size: 12px;
  line-height: 1.55;
  color: #4b5563;
  background: #fafbfe;
  border: 1px solid #f0f3f9;
  border-radius: 8px;
}
.quote__meta {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  align-items: center;
  margin-bottom: 3px;
  font-size: 11px;
  color: #9ca3af;
}
.tag-chip {
  display: inline-block;
  padding: 1px 8px;
  font-size: 11px;
  color: #35508a;
  background: #eef2fb;
  border: 1px solid #dde6f7;
  border-radius: 4px;
}
.followups {
  margin-bottom: 10px;
}
.followups__h {
  margin-bottom: 6px;
  font-size: 12px;
  font-weight: 700;
  color: #1f2937;
}
.followups__list {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 8px;
}
.fu {
  padding: 7px 10px;
  background: #f8faff;
  border: 1px solid #eef2f8;
  border-left-width: 3px;
  border-radius: 8px;
}
.fu--p0 {
  border-left-color: #ef4444;
}
.fu--p1 {
  border-left-color: #f59e0b;
}
.fu--p2 {
  border-left-color: #cbd5e1;
}
.fu__top {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  align-items: center;
  font-size: 11px;
  color: #6b7280;
}
.fu__layer {
  color: #315dda;
  font-weight: 700;
}
.fu__pri {
  padding: 0 5px;
  color: #374151;
  background: #fff;
  border: 1px solid #e6eaf2;
  border-radius: 4px;
}
.fu__title {
  margin-top: 2px;
  font-size: 12.5px;
  font-weight: 600;
  color: #1f2937;
}
.fu__meta {
  margin-top: 2px;
  font-size: 11px;
  color: #9ca3af;
}
.followups__note {
  margin-top: 6px;
  font-size: 11px;
  color: #9ca3af;
}
.source {
  margin-bottom: 10px;
  background: #fafbfe;
  border: 1px solid #f0f3f9;
  border-radius: 8px;
}
.source summary {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 8px 10px;
  font-size: 12px;
  color: #6b7280;
  cursor: pointer;
  list-style: none;
}
.source summary::-webkit-details-marker {
  display: none;
}
.source summary::after {
  content: '展开';
  font-size: 11px;
  color: #9ca3af;
}
.source[open] summary::after {
  content: '收起';
}
.source__body {
  padding: 0 10px 10px;
}
.source__row {
  margin-top: 6px;
  padding: 6px 8px;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 11.5px;
  color: #374151;
  background: #fff;
  border: 1px solid #eef2f8;
  border-radius: 6px;
  word-break: break-all;
}
.echo-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}
.btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  height: 28px;
  padding: 0 12px;
  font-size: 12px;
  color: #374151;
  background: #fff;
  border: 1px solid #dcdfe6;
  border-radius: 4px;
  cursor: pointer;
}
.btn:hover {
  color: #315dda;
  border-color: #b3d0ff;
  background: #f7faff;
}
.btn--primary {
  color: #315dda;
  border-color: #b3d0ff;
}
.btn--primary:hover {
  color: #fff;
  background: #315dda;
  border-color: #315dda;
}
@media (max-width: 1100px) {
  .echo-metrics,
  .echo-charts {
    grid-template-columns: 1fr 1fr;
  }
}
@media (max-width: 900px) {
  .echo-charts,
  .followups__list {
    grid-template-columns: 1fr;
  }
}
@media (max-width: 640px) {
  .echo-metrics {
    grid-template-columns: 1fr;
  }
}
</style>
