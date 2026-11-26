<template>
  <ChartPanel
    title="NLP 大模型复核"
    title-tip="只列百度没把握、真正走了 DeepSeek 兜底的记录；按复核时间排序，不触发模型调用。原评论、完整模型文档、历史版本与审计在「查看文档」里。"
    body-padding="10px 18px 14px"
  >
    <template #extra>
      <el-button link type="primary" size="small" @click="goAll">查看全部</el-button>
    </template>

    <!-- 筛选：数据集随首页联动，SKU / 日期可在卡片内单独收窄 -->
    <div class="nlp-card__filters">
      <el-tag size="small" type="info" effect="plain" class="nlp-card__dataset" :title="datasetKey">
        数据集 {{ datasetKey || '默认' }}
      </el-tag>
      <el-input
        v-model="skuInput"
        size="small"
        clearable
        placeholder="SKU（留空 = 全部）"
        style="width: 160px"
        @change="reload"
        @keyup.enter="reload"
      />
      <el-date-picker
        v-model="range"
        size="small"
        type="daterange"
        value-format="YYYY-MM-DD"
        unlink-panels
        start-placeholder="复核起始"
        end-placeholder="复核截止（不含）"
        style="width: 250px"
        @change="reload"
      />
      <el-button size="small" :loading="loading" @click="reload">刷新</el-button>
      <span class="nlp-card__basis" :title="timeBasis">按复核时间</span>
    </div>

    <!-- 四种状态分开：加载 / 无权限 / 接口错误 / 空 -->
    <div v-if="forbidden" class="nlp-card__state">
      <el-empty description="无权限查看 NLP 复核文档（不是「没有数据」）" />
    </div>

    <div v-else-if="error" class="nlp-card__state">
      <el-alert :title="error" type="error" show-icon :closable="false">
        <template #default>
          <span class="muted">接口错误，不代表没有复核记录；可点「刷新」重试。</span>
        </template>
      </el-alert>
    </div>

    <div v-else-if="loading && !items.length" class="nlp-card__state">
      <el-skeleton :rows="3" animated />
    </div>

    <div v-else-if="!items.length" class="nlp-card__state">
      <el-empty description="当前范围没有 DeepSeek 复核记录（百度已明确判定的评论直接发布，不生成复核文档）" />
    </div>

    <template v-else>
      <el-table :data="items" size="small" v-loading="loading" stripe :row-key="(r) => r.taskId">
        <el-table-column label="复核时间" width="140">
          <template #default="{ row }">{{ fmtTime(row.reviewedAt) }}</template>
        </el-table-column>
        <el-table-column label="SKU" width="100">
          <template #default="{ row }">
            <span>{{ row.sku || '全盘' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="平台" width="90">
          <template #default="{ row }">{{ row.platform || '—' }}</template>
        </el-table-column>
        <el-table-column label="触发原因" min-width="180">
          <template #default="{ row }">
            <el-tooltip :content="`${row.triggerReason || 'UNKNOWN'}`" placement="top">
              <span>{{ row.triggerLabel || row.triggerReason || '—' }}</span>
            </el-tooltip>
          </template>
        </el-table-column>
        <el-table-column label="状态" width="120">
          <template #default="{ row }">
            <el-tag size="small" :type="statusType(row.status)">{{ row.status || '—' }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="版本" width="110">
          <template #default="{ row }">
            <span>v{{ row.docVersion }}</span>
            <el-tag size="small" effect="plain" :type="sourceType(row.source)" class="nlp-card__source">
              {{ sourceText(row.source) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="96" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="openDoc(row)">查看文档</el-button>
          </template>
        </el-table-column>
      </el-table>

      <div class="nlp-card__foot">
        <span>
          共 {{ summary.total ?? items.length }} 条{{ summary.truncated ? `，仅显示最近 ${items.length} 条` : '' }}
        </span>
        <span class="muted">{{ items.length < (summary.total ?? 0) ? '按复核时间倒序' : '' }}</span>
      </div>
    </template>

    <!-- 只读详情：与审核页共用同一个详情接口与同一套版本展示 -->
    <el-drawer v-model="drawer" title="复核文档（只读）" size="720px" :destroy-on-close="true">
      <NlpReviewDocViewer
        :detail="detail"
        :loading="detailLoading"
        :error="detailError"
        :forbidden="detailForbidden"
      />
    </el-drawer>
  </ChartPanel>
</template>

<script setup>
import { onBeforeUnmount, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import ChartPanel from '@/components/ChartPanel.vue'
import NlpReviewDocViewer from '@/components/NlpReviewDocViewer.vue'
import { nlpReadApi } from '@/api/nlpReadApi'

/**
 * 首页「NLP 大模型复核」卡片。
 *
 * <p>为什么单独一个组件：
 * <ul>
 *   <li>首页只该被「插一块」，不该把请求序号、AbortController、四种状态都塞进 Dashboard；</li>
 *   <li>卡片自带 SKU / 日期筛选，改筛选必须<b>取消旧请求</b>，否则慢响应会盖掉新结果
 *       （首页上最典型的错数：切到 SKU-B 却看到 SKU-A 的复核记录）。</li>
 * </ul>
 */
const props = defineProps({
  datasetKey: { type: String, default: '' },
  sku: { type: String, default: '' },
  from: { type: String, default: '' },
  to: { type: String, default: '' },
  limit: { type: Number, default: 5 }
})

const router = useRouter()
const items = ref([])
const summary = ref({})
const loading = ref(false)
const error = ref('')
const forbidden = ref(false)
const skuInput = ref(props.sku || '')
const range = ref([props.from || '', props.to || ''].filter(Boolean).length === 2 ? [props.from, props.to] : null)
const drawer = ref(false)
const detail = ref(null)
const detailLoading = ref(false)
const detailError = ref('')
const detailForbidden = ref(false)
const timeBasis = ref('复核时间 = 复核文档版本创建时间，左闭右开 [起始, 截止)')

// 请求序号 + AbortController：旧响应一律丢弃（不是「先到先得」，也不是「后到覆盖」）
let epoch = 0
let controller = null

function fmtTime(v) {
  if (!v) return '—'
  return String(v).replace('T', ' ').slice(0, 16)
}

function statusType(status) {
  if (!status) return 'info'
  if (status === 'PUBLISHED' || status === 'PASSED') return 'success'
  if (status === 'NEED_HUMAN' || status === 'FAILED') return 'danger'
  if (String(status).startsWith('WAITING')) return 'warning'
  return 'info'
}

function sourceType(source) {
  if (source === 'HUMAN') return 'success'
  if (source === 'DEEPSEEK_REVIEW') return 'primary'
  return 'info'
}

function sourceText(source) {
  if (source === 'HUMAN') return '人工定稿'
  if (source === 'DEEPSEEK_REVIEW') return 'DeepSeek'
  if (source === 'BAIDU_FIRST') return '百度直判'
  return source || '—'
}

async function load() {
  const my = ++epoch
  if (controller) controller.abort()
  controller = new AbortController()
  loading.value = true
  error.value = ''
  forbidden.value = false
  try {
    const data = await nlpReadApi.summary(
      {
        datasetKey: props.datasetKey || undefined,
        sku: (skuInput.value || '').trim() || undefined,
        from: range.value?.[0] || undefined,
        to: range.value?.[1] || undefined,
        limit: props.limit
      },
      { signal: controller.signal }
    )
    if (my !== epoch) return
    summary.value = data || {}
    items.value = Array.isArray(data?.items) ? data.items : []
    if (data?.timeBasis) timeBasis.value = data.timeBasis
  } catch (e) {
    if (my !== epoch || e?.canceled) return
    summary.value = {}
    items.value = []
    if (e?.status === 401 || e?.status === 403) {
      forbidden.value = true
    } else {
      error.value = e?.message || '复核数据加载失败'
    }
  } finally {
    if (my === epoch) loading.value = false
  }
}

function reload() {
  load()
}

async function openDoc(row) {
  drawer.value = true
  detail.value = null
  detailError.value = ''
  detailForbidden.value = false
  detailLoading.value = true
  try {
    const data = await nlpReadApi.detail(row.taskId, {
      datasetKey: props.datasetKey || undefined,
      sku: row.sku || undefined
    })
    detail.value = data || null
  } catch (e) {
    if (e?.canceled) return
    if (e?.status === 401 || e?.status === 403) detailForbidden.value = true
    else detailError.value = e?.message || '复核文档加载失败'
  } finally {
    detailLoading.value = false
  }
}

function goAll() {
  router.push({ path: '/review', query: { tab: 'nlp' } })
}

// 首页数据集 / SKU / 日期变化 → 重新拉取（load 内部会 abort 旧请求）
watch(
  () => [props.datasetKey, props.sku, props.from, props.to],
  () => {
    skuInput.value = props.sku || ''
    range.value = props.from && props.to ? [props.from, props.to] : null
    load()
  },
  { immediate: true }
)

onBeforeUnmount(() => {
  if (controller) controller.abort()
})
</script>

<style scoped>
.nlp-card__head {
  display: flex;
  align-items: center;
  gap: 10px;
}
.nlp-card__filters {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin-bottom: 10px;
}
.nlp-card__dataset {
  max-width: 220px;
  overflow: hidden;
  text-overflow: ellipsis;
}
.nlp-card__basis {
  font-size: 12px;
  color: var(--el-text-color-secondary);
  flex: 1 1 100%;
}
.nlp-card__state {
  padding: 4px 0;
}
.nlp-card__source {
  margin-left: 6px;
}
.nlp-card__foot {
  display: flex;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  margin-top: 8px;
  font-size: 12px;
  color: var(--el-text-color-regular);
}
.muted {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
</style>
