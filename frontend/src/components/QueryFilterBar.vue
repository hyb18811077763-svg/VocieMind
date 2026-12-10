<template>
  <div class="filter-bar query-filter">
    <div class="filter-bar__item">
      <span class="filter-bar__label">商品口径</span>
      <el-select v-model="inner.kind" style="width: 108px" @change="onKindChange">
        <el-option v-for="k in kinds" :key="k.value" :label="k.label" :value="k.value" />
      </el-select>
    </div>
    <div class="filter-bar__item">
      <span class="filter-bar__label">值</span>
      <!-- 全部商品由服务端解析成授权商品全集，没有「值」可填；留输入框会让人以为要写点什么 -->
      <el-input
        v-if="inner.kind === 'ALL'"
        disabled
        model-value="全部授权商品"
        style="width: 190px"
      />
      <el-select
        v-else
        v-model="inner.value"
        filterable
        allow-create
        default-first-option
        clearable
        placeholder="sku / 系列 / SPU / 别名"
        style="width: 190px"
        :loading="resolving"
        @change="emitChange"
      >
        <el-option v-for="s in suggestions" :key="s.value" :label="s.label" :value="s.value" />
      </el-select>
      <el-button v-if="inner.kind !== 'ALL'" :loading="resolving" size="small" @click="$emit('resolve')">解析</el-button>
    </div>
    <div class="filter-bar__item">
      <span class="filter-bar__label">时间</span>
      <el-date-picker
        v-model="range"
        type="daterange"
        value-format="YYYY-MM-DD"
        range-separator="至"
        start-placeholder="开始"
        end-placeholder="结束"
        :clearable="false"
        style="width: 240px"
        @change="onRange"
      />
    </div>
    <div class="filter-bar__item">
      <span class="filter-bar__label">平台</span>
      <el-select
        v-model="inner.platforms"
        multiple
        collapse-tags
        collapse-tags-tooltip
        filterable
        allow-create
        clearable
        placeholder="全部平台"
        style="width: 190px"
        @change="emitChange"
      >
        <el-option v-for="p in platformOptions" :key="p" :label="p" :value="p" />
      </el-select>
    </div>
    <div class="filter-bar__item query-filter__tail">
      <el-button type="primary" :loading="loading" @click="emitChange">查询</el-button>
      <el-button @click="reset">重置</el-button>
    </div>

    <!-- 商品解析：歧义/未找到必须把真实候选摆出来让人选，不替用户猜 -->
    <div v-if="inner.kind !== 'ALL' && (resolution || resolveError)" class="query-filter__resolution">
      <el-tag :type="resolutionMeta.type" size="small" effect="plain">{{ resolutionMeta.label }}</el-tag>
      <span class="query-filter__reason">{{ resolution?.reason || resolveError }}</span>
      <template v-if="candidates.length">
        <span class="query-filter__cand-label">候选：</span>
        <el-button
          v-for="c in candidates"
          :key="c.sku"
          size="small"
          plain
          @click="$emit('pick-candidate', c.sku)"
        >{{ c.sku }}<em v-if="c.title"> · {{ c.title }}</em></el-button>
      </template>
      <span v-if="resolvedSkus.length" class="query-filter__skus">
        命中 SKU：{{ resolvedSkus.join('、') }}
      </span>
    </div>
    <!-- 规则说明收进标题旁提示：默认展示只留可操作字段 -->
    <div class="query-filter__hint">
      <InfoTip text="默认使用数据集推荐日期，未提供时使用最近 7 个完整自然日。界面日期含首尾；商品口径四选一，同时给多个后端会直接报错。" />
      <span>可调整时间范围</span>
    </div>
  </div>
</template>

<script setup>
import { computed, reactive, ref, watch } from 'vue'
import { RESOLUTION_META } from '@/utils/query.mjs'
import InfoTip from '@/components/InfoTip.vue'

const props = defineProps({
  modelValue: { type: Object, default: () => ({}) },
  skuOptions: { type: Array, default: () => [] },
  platformOptions: { type: Array, default: () => [] },
  resolution: { type: Object, default: null },
  resolveError: { type: String, default: '' },
  resolving: { type: Boolean, default: false },
  loading: { type: Boolean, default: false }
})
const emit = defineEmits(['change', 'resolve', 'pick-candidate', 'reset'])

const kinds = [
  { value: 'ALL', label: '全部商品' },
  { value: 'SERIES', label: '系列' },
  { value: 'SPU', label: 'SPU' },
  { value: 'SKU', label: '商品 SKU' },
  { value: 'ALIAS', label: '别名' },
  { value: 'AUTO', label: '自动匹配' }
]

const inner = reactive({
  kind: props.modelValue.kind || 'SERIES',
  value: props.modelValue.value || '',
  from: props.modelValue.from || '',
  to: props.modelValue.to || '',
  platforms: [...(props.modelValue.platforms || [])]
})

const pad2 = (n) => String(n).padStart(2, '0')
const toDate = (s) => {
  const [y, m, d] = String(s || '').split('-').map(Number)
  return new Date(y, (m || 1) - 1, d || 1)
}
const fmt = (d) => `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`
const shift = (s, n) => {
  const d = toDate(s)
  d.setDate(d.getDate() + n)
  return fmt(d)
}

// UI 用「闭区间」显示，请求用左闭右开：显示的结束日 = to - 1 天
const range = ref(
  inner.from && inner.to ? [inner.from, shift(inner.to, -1)] : []
)

function onRange(v) {
  if (!Array.isArray(v) || v.length !== 2) return
  inner.from = v[0]
  inner.to = shift(v[1], 1)
  emitChange()
}

watch(
  () => props.modelValue,
  (v) => {
    if (!v) return
    inner.kind = v.kind || inner.kind
    inner.value = v.value ?? inner.value
    inner.platforms = [...(v.platforms || [])]
    if (v.from && v.to) {
      inner.from = v.from
      inner.to = v.to
      const next = [v.from, shift(v.to, -1)]
      if (JSON.stringify(next) !== JSON.stringify(range.value)) range.value = next
    }
  },
  { deep: true }
)

const suggestions = computed(() => {
  if (inner.kind !== 'SKU' && inner.kind !== 'AUTO') return []
  return (props.skuOptions || []).map((s) => ({ value: s.code || s.sku, label: `${s.code || s.sku}${s.name ? ' · ' + s.name : ''}` }))
})

const resolutionMeta = computed(() => RESOLUTION_META[String(props.resolution?.status || 'NOT_FOUND').toUpperCase()] || RESOLUTION_META.NOT_FOUND)
const candidates = computed(() => props.resolution?.candidates || [])
const resolvedSkus = computed(() => (props.resolution?.products || []).map((p) => p.sku))

function onKindChange() {
  // 切到「全部商品」时清掉单品的值：留着会让摘要显示「全部商品 · 9601」这种自相矛盾的组合
  if (inner.kind === 'ALL') inner.value = ''
  emitChange()
}

function emitChange() {
  emit('change', {
    kind: inner.kind,
    value: inner.value,
    from: inner.from,
    to: inner.to,
    platforms: [...inner.platforms]
  })
}

function reset() {
  emit('reset')
}
</script>

<style scoped>
.query-filter {
  align-items: flex-start;
  row-gap: 10px;
}
.query-filter__tail {
  margin-left: auto;
  align-items: center;
}
.query-filter__resolution {
  flex-basis: 100%;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  font-size: 12.5px;
  color: var(--eagle-text-2);
  padding-top: 4px;
  border-top: 1px dashed var(--eagle-border);
}
.query-filter__reason {
  color: #4b5563;
}
.query-filter__cand-label {
  color: #7b8494;
}
.query-filter__resolution em {
  font-style: normal;
  color: #7b8494;
  font-weight: 400;
}
.query-filter__skus {
  color: #35508a;
  background: #eef2fb;
  border: 1px solid #dde6f7;
  border-radius: 4px;
  padding: 1px 8px;
}
.query-filter__hint {
  flex-basis: 100%;
  font-size: 12px;
  color: #8a93a3;
  line-height: 1.6;
}
</style>
