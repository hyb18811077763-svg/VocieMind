<template>
  <section
    class="ai-entry"
    v-loading="loading"
    @mouseenter="pause"
    @mouseleave="resume"
    @focusin="pause"
    @focusout="resume"
    @touchstart.passive="pause"
    @touchend.passive="resume"
  >
    <header class="ai-entry__head">
      <span class="ai-entry__label">当日舆情排行 · {{ dateLabel }}</span>
      <span class="ai-entry__cache">该日数据，不是当前筛选全区间的总结</span>
      <el-tag v-if="highCount" size="small" type="danger" effect="plain">{{ highCount }} 条严重</el-tag>
    </header>

    <div v-if="!slides.length" class="ai-entry__empty">
      <span>{{ dateLabel }} 暂无舆情排行。</span>
      <el-button size="small" type="primary" plain :disabled="!date" @click="openCenter()">去研判中心</el-button>
    </div>

    <!-- 一次只显示一条：滚动的是当日不同商品的舆情，不是三条建议；减少动态效果时只关自动轮播 -->
    <div v-else class="ai-entry__body">
      <button class="ai-entry__arrow" type="button" aria-label="上一条舆情" @click="prev">‹</button>

      <div
        class="ai-entry__slide"
        :class="{ 'is-high': slide.severity === 'HIGH' }"
        role="link"
        tabindex="0"
        @click="openItem(slide)"
        @keydown.enter="openItem(slide)"
      >
        <span class="ai-entry__rank" :class="{ 'is-high': slide.severity === 'HIGH' }">{{ slide.rank }}</span>
        <div class="ai-entry__texts">
          <div class="ai-entry__title">
            {{ slide.sku }}
            <span v-if="issueText(slide)" class="ai-entry__issue">· {{ issueText(slide) }}</span>
            <el-tag v-if="slide.severity === 'HIGH'" size="small" type="danger" effect="dark" class="ai-entry__tag">严重</el-tag>
            <el-tag v-else-if="slide.severity === 'WATCH'" size="small" type="warning" effect="plain" class="ai-entry__tag">关注</el-tag>
          </div>
          <div class="ai-entry__desc">
            差评率 {{ fmtRate(slide.badRate) }}（{{ fmtInt(slide.badCount) }}/{{ fmtInt(slide.total) }}）
            <span v-if="slide.alertStatus" class="ai-entry__alert">· 预警 {{ statusLabel(slide.alertStatus) }}</span>
            <span v-if="slide.sampleOk === false" class="ai-entry__alert">· 样本不足，不宜作为唯一结论</span>
          </div>
        </div>
        <span class="ai-entry__go">进入该条 ›</span>
      </div>

      <button class="ai-entry__arrow" type="button" aria-label="下一条舆情" @click="next">›</button>
      <el-button class="ai-entry__full" size="small" @click="openCenter()">查看当日总揽</el-button>

      <div class="ai-entry__foot">
        <span class="ai-entry__dots" role="tablist">
          <button
            v-for="(s, i) in slides"
            :key="s.productId || s.sku"
            type="button"
            class="ai-entry__dot"
            :class="{ 'is-active': i === active }"
            :aria-label="`第 ${i + 1} 名舆情`"
            :aria-selected="i === active"
            role="tab"
            @click="go(i)"
          />
        </span>
      </div>
    </div>
  </section>
</template>

<script setup>
import { computed, inject, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { dashboardApi } from '@/api'
import { statusLabel } from '@/utils/display.mjs'

const ROTATE_MS = 4000

const router = useRouter()
const dataset = inject('dataset', ref(null))
const ranking = ref(null)
const loading = ref(false)
const date = ref('')
const active = ref(0)
const paused = ref(false)
const reducedMotion = ref(false)
let loadedFor = ''
let timer = null
let mediaQuery = null

const dateLabel = computed(() => date.value || '—')
/** 首页只看前 3 名；完整列表在研判中心，顺序来自同一个接口，前端不重排。 */
const slides = computed(() => (ranking.value?.items || []).slice(0, 3))
const highCount = computed(() => slides.value.filter((s) => s.severity === 'HIGH').length)
const slide = computed(() => slides.value[active.value] || {})

function fmtRate(v) {
  if (v === null || v === undefined || v === '') return '—'
  const n = Number(v)
  return Number.isFinite(n) ? `${n.toFixed(2)}%` : '—'
}
function fmtInt(v) {
  if (v === null || v === undefined || v === '') return '—'
  return Number(v).toLocaleString()
}
/** 差评点只显示后端给出的负向标签名，不自己编标签。 */
function issueText(item) {
  return (item?.topIssues || []).map((i) => i.tagName).filter(Boolean).join(' / ')
}

function go(i) {
  const n = slides.value.length
  if (!n) return
  active.value = ((i % n) + n) % n
  restartTimer()
}
function prev() {
  go(active.value - 1)
}
function next() {
  go(active.value + 1)
}

function openCenter() {
  router.push({ path: '/ai', query: date.value ? { date: date.value } : {} })
}

/** item 用 productId，缺失时退回 sku 名称；参数名固定 item。 */
function itemKey(item) {
  return item?.productId != null ? String(item.productId) : String(item?.sku || '')
}

function openItem(item) {
  if (!item) return openCenter()
  router.push({ path: '/ai', query: { date: date.value, item: itemKey(item) } })
}

function pause() {
  paused.value = true
}
function resume() {
  paused.value = false
}

function stopTimer() {
  if (timer) {
    clearInterval(timer)
    timer = null
  }
}
function restartTimer() {
  stopTimer()
  if (reducedMotion.value || slides.value.length < 2) return
  timer = setInterval(() => {
    if (paused.value || document.hidden) return
    active.value = (active.value + 1) % slides.value.length
  }, ROTATE_MS)
}

/**
 * 只读排行：进入首页只 GET，不 generate、不 scan、不跟看板筛选。
 * 排行是统计结果，即使该日日报未生成也能展示。
 */
async function load() {
  if (!date.value || loadedFor === date.value) return
  loadedFor = date.value
  loading.value = true
  try {
    ranking.value = await dashboardApi.opinionRanking({ date: date.value })
  } catch (e) {
    ranking.value = null
    loadedFor = ''
  } finally {
    loading.value = false
  }
}

function applyDataset() {
  const d = dataset.value
  if (!d) return
  const nextDate = d.defaultScanDate || d.defaultEndDate
  if (nextDate === date.value) return
  date.value = nextDate || ''
  active.value = 0
  load()
}

watch(dataset, applyDataset, { deep: true })
watch(slides, () => {
  active.value = 0
  restartTimer()
})

function onMotionChange(e) {
  reducedMotion.value = e.matches
  restartTimer()
}

/** 后台标签页会冻结定时器：切走停表，回来续上。 */
function onVisibilityChange() {
  if (document.hidden) stopTimer()
  else restartTimer()
}

onMounted(() => {
  mediaQuery = window.matchMedia('(prefers-reduced-motion: reduce)')
  reducedMotion.value = mediaQuery.matches
  mediaQuery.addEventListener('change', onMotionChange)
  document.addEventListener('visibilitychange', onVisibilityChange)
  applyDataset()
  restartTimer()
})

onBeforeUnmount(() => {
  stopTimer()
  document.removeEventListener('visibilitychange', onVisibilityChange)
  if (mediaQuery) mediaQuery.removeEventListener('change', onMotionChange)
})
</script>

<style scoped>
.ai-entry {
  background: #fff;
  border: 1px solid #e6eaf2;
  border-radius: 10px;
  padding: 10px 14px 8px;
  margin-bottom: 14px;
  box-shadow: 0 1px 2px rgba(16, 24, 40, 0.04);
}
.ai-entry__head {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 4px;
}
.ai-entry__label {
  font-size: 13px;
  font-weight: 700;
  color: #111827;
  white-space: nowrap;
}
.ai-entry__cache {
  font-size: 11px;
  color: #8a93a3;
}
.ai-entry__body {
  display: grid;
  grid-template-columns: 24px minmax(0, 1fr) 24px auto;
  align-items: center;
  gap: 6px;
}
.ai-entry__arrow {
  width: 24px;
  height: 24px;
  border: 1px solid #e2e8f0;
  border-radius: 50%;
  background: #fff;
  color: #5b6577;
  line-height: 1;
  cursor: pointer;
  padding: 0;
}
.ai-entry__arrow:hover {
  border-color: var(--eagle-primary, #315dda);
  color: var(--eagle-primary, #315dda);
}
.ai-entry__slide {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
  padding: 5px 8px;
  border-radius: 8px;
  cursor: pointer;
  border: 1px solid transparent;
}
.ai-entry__slide:hover {
  background: #f6f9ff;
}
.ai-entry__slide.is-high {
  background: #fff7f7;
  border-color: #ffd6d6;
}
.ai-entry__rank {
  flex: none;
  width: 22px;
  height: 22px;
  border-radius: 50%;
  background: rgba(49, 93, 218, 0.1);
  color: var(--eagle-primary, #315dda);
  font-size: 12px;
  font-weight: 700;
  display: inline-flex;
  align-items: center;
  justify-content: center;
}
.ai-entry__rank.is-high {
  background: #d93025;
  color: #fff;
}
.ai-entry__texts {
  min-width: 0;
  flex: 1 1 auto;
}
.ai-entry__title {
  font-size: 13px;
  font-weight: 700;
  color: #1f2937;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.ai-entry__issue {
  font-weight: 500;
  color: #6b7280;
}
.ai-entry__tag {
  margin-left: 6px;
}
.ai-entry__desc {
  font-size: 12px;
  color: #5b6577;
  line-height: 1.5;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.ai-entry__alert {
  color: #b45309;
}
.ai-entry__go {
  flex: none;
  font-size: 12px;
  color: var(--eagle-primary, #315dda);
}
.ai-entry__full {
  flex: none;
}
.ai-entry__foot {
  grid-column: 1 / -1;
  display: flex;
  align-items: center;
  gap: 10px;
}
.ai-entry__dots {
  display: inline-flex;
  gap: 6px;
  align-items: center;
}
.ai-entry__dot {
  width: 6px;
  height: 6px;
  padding: 0;
  border: 0;
  border-radius: 50%;
  background: #d6dde8;
  cursor: pointer;
}
.ai-entry__dot.is-active {
  width: 14px;
  border-radius: 3px;
  background: var(--eagle-primary, #315dda);
}
.ai-entry__empty {
  display: flex;
  align-items: center;
  gap: 12px;
  font-size: 13px;
  color: #8a93a3;
  padding: 6px 2px;
}
</style>
