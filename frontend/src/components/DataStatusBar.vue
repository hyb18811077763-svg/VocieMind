<template>
  <div v-if="data">
    <el-alert
      v-if="isProblem"
      :type="meta.type"
      :title="`数据状态：${meta.label}`"
      :closable="false"
      show-icon
      class="status-alert"
    >
      <div class="status-alert__body">
        <p v-if="meta.desc">{{ meta.desc }}</p>
        <ul v-if="reasons.length" class="status-alert__reasons">
          <li v-for="(r, i) in reasons" :key="i">{{ r }}</li>
        </ul>
        <p class="status-alert__scope">范围：{{ scopeText }}</p>
      </div>
    </el-alert>
    <div v-else class="status-line">
      <el-tag type="success" size="small" effect="plain">当前查询数据可用</el-tag>
      <span class="status-line__summary">{{ scopeText }}</span>
      <span class="status-line__more" v-if="versionText || resultVersion">
        <InfoTip :text="`口径 ${versionText || '—'} · 结果版本 ${resultVersion || '—'}；完整版本与请求 ID 见「数据质量 → 查看详情」。`" />
      </span>
    </div>
    <!-- ② 完整 SKU 按需展开，限制高度，避免大量商品挤占看板首屏。 -->
    <details v-if="scopeSkus.length" class="scope-details">
      <summary>查看商品范围（{{ scopeSkus.length }} 个）</summary>
      <div class="scope-details__list" aria-label="本次查询商品列表" tabindex="0">
        <span v-for="sku in scopeSkus" :key="sku" class="scope-details__sku">{{ sku }}</span>
      </div>
    </details>
  </div>
</template>

<script setup>
import { computed } from 'vue'
import { dataStatusMeta } from '@/utils/query.mjs'
import InfoTip from '@/components/InfoTip.vue'

/**
 * 数据状态条：OK 时低调成一行，非 OK 时显著提示缺口。
 * 缺口原因（后端给的 dataStatusReasons）原样展示，不在这里改写措辞。
 */
const props = defineProps({
  data: { type: Object, default: null }
})

const status = computed(() => String(props.data?.dataStatus || '').toUpperCase())
const meta = computed(() => dataStatusMeta(status.value))
const isProblem = computed(() => !!status.value && status.value !== 'OK')
const reasons = computed(() => props.data?.dataStatusReasons || [])
const resultVersion = computed(() => props.data?.resultVersion || props.data?.sample?.resultVersion || '')

const scopeSkus = computed(() => props.data?.scope?.skus || [])

/** ① 首屏仅显示范围规模与时间，完整商品列表放在折叠区。 */
const scopeText = computed(() => {
  const scope = props.data?.scope
  if (!scope) return '范围未确认'
  const skus = scopeSkus.value
  const products = props.data?.scopeMode === 'ALL_PRODUCTS'
    ? `全部商品（${skus.length} 个）`
    : skus.length === 1 ? `SKU ${skus[0]}` : `已选 ${skus.length} 个商品`
  const platforms = scope.platforms || []
  const platformText = platforms.length === 0 ? '全部平台'
    : platforms.length <= 2 ? platforms.join('、') : `${platforms.length} 个平台`
  return `${products} · ${platformText} · ${scope.days ?? '—'} 天`
})

const versionText = computed(() => {
  const v = props.data?.versions
  if (!v) return ''
  return [v.metricContract, v.policy].filter(Boolean).join(' / ')
})
</script>

<style scoped>
.status-alert {
  margin-bottom: 14px;
}
.status-alert__body p {
  margin: 4px 0;
  line-height: 1.6;
}
.status-alert__reasons {
  margin: 6px 0;
  padding-left: 18px;
  line-height: 1.7;
}
.status-alert__scope {
  color: #6b7280;
  font-size: 12.5px;
}
.scope-details {
  margin: 0 0 14px;
  font-size: 12px;
  color: var(--eagle-text-2);
}
.scope-details summary {
  width: fit-content;
  cursor: pointer;
  color: var(--el-color-primary);
  padding: 4px 2px;
}
.scope-details summary:focus-visible {
  outline: 2px solid var(--el-color-primary);
  outline-offset: 3px;
  border-radius: 3px;
}
.scope-details__list {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  max-height: 160px;
  overflow-y: auto;
  margin-top: 8px;
  padding: 12px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 8px;
  background: var(--el-fill-color-light);
}
.scope-details__sku {
  padding: 3px 8px;
  border-radius: 4px;
  background: var(--el-bg-color);
  font-variant-numeric: tabular-nums;
}
.status-line__summary {
  line-height: 1.6;
}
.status-line {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
  font-size: 12.5px;
  color: var(--eagle-text-2);
  padding: 6px 2px 10px;
}
</style>
