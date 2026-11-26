<script setup>
import { computed } from 'vue'
import { datasetLabel, scopeDateText, scopeShortText, scopeText } from '@/utils/askScope'

/**
 * 问答范围条（/chat 与右下角浮窗共用同一段渲染）。
 *
 * 两件事分开：
 * - 提交前/提交瞬间冻结的范围 → 「本次范围」；
 * - 后端确认范围（POST 响应 / SSE / GET 详情里的 scope）→ 「已确认范围」。
 * 后端没回 scope 时 confirmed 为 null，继续显示原范围，不报错、不显示空标签。
 *
 * compact（浮窗用）：只给一枚短标签「美妆 · 正式数据 · SKU 9601 · 11 月 19–25 日」，
 * 点开才看数据集、商品、平台、完整日期与原始标识。触发体是真 button，
 * 键盘 Enter 能开、触屏能点——只用 hover 的提示在键盘和触屏上等于没有。
 */
const props = defineProps({
  /** 本次提问冻结的范围（提交前是当前筛选，提交后不再随页面变化） */
  pending: { type: Object, default: null },
  /** 后端确认范围（可为空） */
  confirmed: { type: Object, default: null },
  /** 请求进行中：范围已冻结，提示用户改筛选只影响下一次 */
  frozen: { type: Boolean, default: false },
  /** 浮窗紧凑模式：短标签 + 可点开的详情 */
  compact: { type: Boolean, default: false }
})

const pendingText = computed(() => scopeText(props.pending))
const confirmedText = computed(() => scopeText(props.confirmed))
const text = computed(() => confirmedText.value || pendingText.value)
const label = computed(() => (confirmedText.value ? '已确认范围' : '本次范围'))
/** 确认范围与提交范围不一致时把提交范围留作对照（例如后端把区间收敛成单日） */
const changed = computed(() => !!confirmedText.value && !!pendingText.value && confirmedText.value !== pendingText.value)

/** 详情以「实际生效的范围」为准：后端确认过就用确认的 */
const detail = computed(() => props.confirmed || props.pending || {})
const short = computed(() => scopeShortText(detail.value))
const skus = computed(() => {
  const s = detail.value?.skus
  if (Array.isArray(s) && s.length) return s.map(String)
  return detail.value?.sku ? [String(detail.value.sku)] : []
})
const platforms = computed(() => (Array.isArray(detail.value?.platforms) ? detail.value.platforms : []))
const fullDate = computed(() => scopeDateText(detail.value) || '未限日期')
const datasetText = computed(() => datasetLabel(detail.value?.datasetKey))
const stateText = computed(() => {
  if (props.confirmed) return props.frozen ? '已确认（本次请求已冻结）' : '已确认'
  return props.frozen ? '已冻结（改筛选只影响下一次）' : '待提交'
})
</script>

<template>
  <el-popover
    v-if="compact && short"
    placement="top-start"
    :width="310"
    trigger="click"
    popper-class="vm-scope-pop"
  >
    <template #reference>
      <button
        type="button"
        class="scope-chip"
        :class="{ 'is-frozen': frozen }"
        :aria-label="`提问范围：${short}，点击查看完整范围`"
        :title="text"
      >
        <span class="scope-chip__dot" aria-hidden="true"></span>
        <span class="scope-chip__text">{{ short }}</span>
        <span class="scope-chip__badge">{{ frozen ? '已冻结' : (confirmed ? '已确认' : '待提交') }}</span>
      </button>
    </template>

    <div class="scope-detail">
      <div class="scope-detail__title">{{ confirmed ? '已确认范围' : '本次范围' }}</div>
      <dl>
        <dt>状态</dt><dd>{{ stateText }}</dd>
        <dt>数据集</dt><dd>{{ datasetText }}</dd>
        <dt>商品</dt><dd>{{ skus.length ? skus.join('、') : '全部商品' }}</dd>
        <dt>平台</dt><dd>{{ platforms.length ? platforms.join('、') : '不限平台' }}</dd>
        <dt>日期</dt><dd>{{ fullDate }}<span v-if="detail.timezone">（{{ detail.timezone }}）</span></dd>
        <dt v-if="changed">提交时</dt><dd v-if="changed">{{ pendingText }}</dd>
        <dt>原始标识</dt>
        <dd class="scope-detail__raw">{{ detail.datasetKey || '—' }}<template v-if="skus.length"> · sku:{{ skus.join(',') }}</template></dd>
      </dl>
    </div>
  </el-popover>

  <div v-else-if="text" class="ask-scope" :class="{ 'is-frozen': frozen }">
    <span class="ask-scope__label">{{ label }}：</span>
    <span class="ask-scope__text">{{ text }}</span>
    <span v-if="changed" class="ask-scope__origin">（提交时：{{ pendingText }}）</span>
    <span v-if="frozen" class="ask-scope__badge">已冻结</span>
  </div>
</template>

<style scoped>
.ask-scope {
  display: inline-flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 2px;
  min-width: 0;
  font-size: 12px;
  line-height: 1.6;
  color: #334155;
}
.ask-scope__label {
  color: #64748b;
  font-weight: 600;
}
.ask-scope__text {
  color: #1f2937;
}
.ask-scope__origin {
  color: #94a3b8;
}
.ask-scope__badge {
  margin-left: 6px;
  padding: 0 6px;
  border: 1px solid #dbe4f5;
  border-radius: 999px;
  color: #315dda;
  background: #f2f7ff;
  font-size: 11px;
}

/* 短标签：一枚可点的 chip，点开看完整范围 */
.scope-chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  max-width: 100%;
  padding: 3px 8px;
  font-size: 12px;
  line-height: 1.5;
  color: #1f2937;
  text-align: left;
  background: #f4f7fd;
  border: 1px solid #e2e9f6;
  border-radius: 999px;
  cursor: pointer;
}
.scope-chip:hover { border-color: #315dda; color: #315dda; }
.scope-chip:focus-visible { outline: 2px solid #315dda; outline-offset: 1px; }
.scope-chip.is-frozen { background: #f7f9fc; border-style: dashed; }
.scope-chip__dot {
  flex-shrink: 0;
  width: 6px;
  height: 6px;
  background: #4cbad9;
  border-radius: 50%;
}
.scope-chip__text {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.scope-chip__badge {
  flex-shrink: 0;
  padding: 0 6px;
  font-size: 10.5px;
  color: #315dda;
  background: #eaf1ff;
  border-radius: 999px;
}

.scope-detail__title {
  margin-bottom: 6px;
  font-size: 12.5px;
  font-weight: 600;
  color: #1f2937;
}
.scope-detail dl {
  display: grid;
  grid-template-columns: 62px minmax(0, 1fr);
  gap: 4px 8px;
  margin: 0;
  font-size: 12px;
  line-height: 1.7;
}
.scope-detail dt { color: #8a93a4; }
.scope-detail dd { margin: 0; color: #1f2937; word-break: break-all; }
.scope-detail__raw { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: 11px; color: #6b7280; }
</style>
