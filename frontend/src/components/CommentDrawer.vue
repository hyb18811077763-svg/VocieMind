<template>
  <!--
    原评论抽屉：看板三个入口（重点变化 / 趋势选中日期 / 负面问题行）共用。
    范围来自**最后一次成功查询**的看板请求，抽屉自己不读页面表单，避免「表单改了但图没变」时看错范围。
  -->
  <el-drawer
    :model-value="modelValue"
    direction="rtl"
    size="min(560px, 100%)"
    :close-on-press-escape="false"
    :destroy-on-close="false"
    class="comment-drawer"
    :modal-class="modelValue ? 'comment-drawer-modal is-open' : 'comment-drawer-modal is-closed'"
    @update:model-value="(v) => emit('update:modelValue', v)"
    @open="onOpen"
  >
    <template #header>
      <div class="cd-head">
        <b class="cd-head__title">原评论</b>
        <span class="cd-head__count">{{ loading && !items.length ? '加载中…' : `共 ${total === null ? '—' : total} 条` }}</span>
      </div>
    </template>

    <div class="cd-chips">
      <el-tag v-for="c in chips" :key="c.key" size="small" effect="plain" :type="c.key === 'sentiment' && scope?.negativeOnly !== false ? 'danger' : 'info'">
        {{ c.label }}：{{ c.value }}
      </el-tag>
      <span class="cd-chips__hint">按看板上次成功查询的范围取数</span>
    </div>

    <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" class="cd-alert">
      <template #default>
        <div class="cd-alert__row">
          <span>{{ errorHint }}</span>
          <el-button size="small" type="primary" plain @click="reload">重试</el-button>
        </div>
      </template>
    </el-alert>

    <div v-if="loading && !items.length" class="cd-skeleton">
      <div v-for="n in 3" :key="n" class="cd-skeleton__row" />
    </div>

    <el-empty v-else-if="!error && !items.length" :description="emptyText" :image-size="72" />

    <div v-else class="cd-list">
      <article v-for="item in items" :key="item.commentId || item.officialKey" class="cd-item">
        <div class="cd-item__head">
          <span :class="['cd-sent', sentClass(item.sentiment)]">{{ item.sentimentLabel || '未确认' }}</span>
          <span class="cd-item__sku">{{ item.sku || '—' }}</span>
          <span class="cd-item__meta">{{ item.source || item.platform || '—' }}</span>
          <span class="cd-item__time">{{ fmtTime(item.publishTime) }}</span>
        </div>
        <p :class="['cd-item__text', { 'is-clamped': longText(item) && !expanded.has(itemKey(item)) }]">
          {{ item.content || '（正文为空）' }}
        </p>
        <div v-if="longText(item)" class="cd-item__more">
          <el-button link type="primary" size="small" @click="toggle(item)">
            {{ expanded.has(itemKey(item)) ? '收起' : '展开全文' }}
          </el-button>
        </div>
        <div v-if="tagNames(item).length" class="cd-item__tags">
          <el-tag v-for="t in tagNames(item)" :key="t" size="small" effect="plain" type="info">{{ t }}</el-tag>
        </div>
      </article>
    </div>

    <div v-if="items.length && items.length < total" class="cd-more">
      <el-button size="small" :loading="loadingMore" @click="loadMore">加载更多（已显示 {{ items.length }} / {{ total }}）</el-button>
    </div>

    <template #footer>
      <div class="cd-foot">
        <!-- 失败时不报数字：「共 — 条 · 已显示 0 条」会被读成真的没有评论 -->
        <span v-if="!error" class="cd-foot__sum">
          共 {{ total === null ? '—' : total }} 条 · 已显示 {{ items.length }} 条
          <span v-if="truncated" class="cd-foot__warn">（首批最多 {{ pageSize }} 条，继续加载可看更多）</span>
        </span>
        <span v-else class="cd-foot__sum">加载失败，未取到评论数</span>
        <span class="cd-foot__actions">
          <el-button size="small" @click="close">关闭</el-button>
          <el-button size="small" type="primary" :disabled="!total" @click="openSearch">在评论搜索中查看全部</el-button>
        </span>
      </div>
    </template>
  </el-drawer>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import queryApi from '@/api/queryApi'
import { buildEvidenceRequest, buildSearchQuery, drawerErrorMessage, scopeChips } from '@/utils/commentScope.mjs'

const props = defineProps({
  modelValue: { type: Boolean, default: false },
  scope: { type: Object, default: null }
})
const emit = defineEmits(['update:modelValue'])
const router = useRouter()

const pageSize = 20
const items = ref([])
const total = ref(null)
const loading = ref(false)
const loadingMore = ref(false)
const error = ref('')
const errorHint = ref('')
const expanded = ref(new Set())
let controller = null
// 请求代号：快速切换入口时，迟到的响应不许覆盖当前抽屉
let epoch = 0

const chips = computed(() => (props.scope ? scopeChips(props.scope) : []))
const emptyText = computed(() => (props.scope?.negativeOnly === false ? '该范围没有评论' : '该范围没有确认负面评论'))
const truncated = computed(() => items.value.length < (total.value ?? 0))
const sentClass = (s) => (s === -1 ? 'is-neg' : s === 1 ? 'is-pos' : s === 0 ? 'is-mid' : 'is-unknown')

const itemKey = (item) => item.commentId || item.officialKey
const longText = (item) => String(item.content || '').length > 120
function toggle(item) {
  const key = itemKey(item)
  const next = new Set(expanded.value)
  next.has(key) ? next.delete(key) : next.add(key)
  expanded.value = next
}
function tagNames(item) {
  const tags = item.tags || []
  return tags.map((t) => (typeof t === 'string' ? t : t?.name || t?.path)).filter(Boolean).slice(0, 4)
}
function fmtTime(v) {
  if (!v) return '—'
  const d = new Date(v)
  if (Number.isNaN(d.getTime())) return String(v)
  const pad = (n) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`
}

async function fetchPage(page) {
  const mine = ++epoch
  if (controller) controller.abort()
  controller = new AbortController()
  page === 1 ? (loading.value = true) : (loadingMore.value = true)
  error.value = ''
  try {
    const data = await queryApi.evidence(buildEvidenceRequest(props.scope, { page, size: pageSize }), { signal: controller.signal })
    if (mine !== epoch) return
    const rows = data?.items || []
    items.value = page === 1 ? rows : [...items.value, ...rows]
    total.value = Number(data?.total ?? rows.length)
  } catch (e) {
    if (mine !== epoch || e?.canceled) return
    items.value = page === 1 ? [] : items.value
    total.value = null
    // 文案映射抽到 commentScope，403 / 断网 / 其他各有断言；失败绝不写成「0 条」
    error.value = drawerErrorMessage(e)
    errorHint.value = e?.status === 403
      ? '当前身份不在该数据集的授权名单里，换用有权限的账号再试。'
      : '失败不会被当成「0 条」：图表范围没变，可以重试。'
  } finally {
    if (mine === epoch) {
      loading.value = false
      loadingMore.value = false
    }
  }
}

function onOpen() {
  if (!props.scope) return
  expanded.value = new Set()
  items.value = []
  total.value = null
  fetchPage(1)
}
function reload() {
  fetchPage(1)
}
function loadMore() {
  const page = Math.floor(items.value.length / pageSize) + 1
  fetchPage(page)
}
function close() {
  emit('update:modelValue', false)
}

function openSearch() {
  const query = buildSearchQuery(props.scope)
  const params = Object.fromEntries(Object.entries(query).filter(([, v]) => v !== undefined && v !== null && v !== ''))
  router.push({ path: '/search', query: params })
  emit('update:modelValue', false)
}

// 换入口（同一个抽屉开着但 range 变了）也要重新取数
watch(() => props.scope, (next, prev) => {
  if (props.modelValue && next && JSON.stringify(next) !== JSON.stringify(prev)) onOpen()
})

/**
 * Esc 自己兜一层：el-drawer 的 close-on-press-escape 依赖焦点在抽屉内，
 * 从图表按钮点开、请求还没回来时焦点还在 body 上，Esc 会没反应。
 */
function onKeydown(e) {
  if (e.key !== 'Escape' || !props.modelValue) return
  // 下拉/弹层自己要先吃 Esc，别一起关掉
  if (e.target?.closest?.('.el-select-dropdown, .el-popper')) return
  // Esc 只走这一条路径（close-on-press-escape=false）：el-drawer 自带的 Esc 依赖焦点在抽屉内，
  // 加载中焦点还在图表按钮上就按不灵；两条路径同时关又会把淡出过渡卡住、遮罩留在页面上。
  e.preventDefault()
  close()
}

onMounted(() => {
  window.addEventListener('keydown', onKeydown, true)
  if (props.modelValue) onOpen()
})
onBeforeUnmount(() => {
  window.removeEventListener('keydown', onKeydown, true)
  if (controller) controller.abort()
})
</script>

<style>
/* 抽屉必须盖住右下角「AI 分析师」浮窗（它的 z-index 高于 el-drawer 默认值），
   否则浮窗正好压在底部「在评论搜索中查看全部」上，点不到。 */
.comment-drawer-modal { z-index: 3000 !important; }
/* 兜底：抽屉关闭时遮罩层必须不可见。
   实测 el-drawer 的淡入/淡出过渡在后台标签页（rAF 被节流）会卡在 enter-from/leave-active，
   遮罩留在页面上把整页点不动；这里按开关状态直接兜住，不依赖过渡回调。 */
.comment-drawer-modal.is-closed { display: none !important; }
</style>

<style scoped>
.cd-head { display: flex; align-items: baseline; gap: 10px; }
.cd-head__title { font-size: 15px; color: var(--eagle-text, #111827); }
.cd-head__count { font-size: 12px; color: var(--eagle-text-2, #6b7280); }
.cd-chips { display: flex; flex-wrap: wrap; gap: 6px; align-items: center; margin-bottom: 10px; }
.cd-chips__hint { font-size: 11.5px; color: #9ca3af; }
.cd-alert { margin-bottom: 10px; }
.cd-alert__row { display: flex; align-items: center; justify-content: space-between; gap: 12px; }
.cd-skeleton { display: flex; flex-direction: column; gap: 10px; }
.cd-skeleton__row { height: 62px; border-radius: 8px; background: linear-gradient(90deg, #f3f4f6 25%, #eceff3 37%, #f3f4f6 63%); background-size: 400% 100%; animation: cd-shine 1.2s ease infinite; }
@keyframes cd-shine { 0% { background-position: 100% 50%; } 100% { background-position: 0 50%; } }
.cd-list { display: flex; flex-direction: column; }
.cd-item { padding: 12px 0; border-bottom: 1px solid var(--eagle-border, #eef0f4); }
.cd-item:last-child { border-bottom: none; }
.cd-item__head { display: flex; align-items: center; gap: 8px; font-size: 12px; color: var(--eagle-text-2, #6b7280); }
.cd-sent { padding: 0 6px; border-radius: 4px; font-weight: 600; }
.cd-sent.is-neg { background: rgba(220, 38, 38, 0.1); color: #dc2626; }
.cd-sent.is-pos { background: rgba(22, 163, 74, 0.1); color: #16a34a; }
.cd-sent.is-mid { background: rgba(217, 119, 6, 0.12); color: #d97706; }
.cd-sent.is-unknown { background: rgba(124, 138, 165, 0.12); color: #7c8aa5; }
.cd-item__sku { font-weight: 600; color: var(--eagle-text, #111827); }
.cd-item__time { margin-left: auto; }
.cd-item__text { margin: 8px 0 0; font-size: 13px; line-height: 1.75; color: #374151; white-space: pre-wrap; word-break: break-word; }
.cd-item__text.is-clamped { display: -webkit-box; -webkit-line-clamp: 3; -webkit-box-orient: vertical; overflow: hidden; }
.cd-item__more { margin-top: 2px; }
.cd-item__tags { margin-top: 6px; display: flex; flex-wrap: wrap; gap: 6px; }
.cd-more { padding: 10px 0 4px; text-align: center; }
.cd-foot { display: flex; align-items: center; justify-content: space-between; gap: 12px; width: 100%; }
.cd-foot__sum { font-size: 12px; color: var(--eagle-text-2, #6b7280); }
.cd-foot__warn { color: #b45309; }
.cd-foot__actions { display: flex; gap: 8px; }
</style>
