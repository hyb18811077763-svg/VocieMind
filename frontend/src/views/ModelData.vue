<template>
  <div>
    <div class="review-switch">
      <el-radio-group v-model="tab" size="small" @change="syncTab">
        <el-radio-button label="config">基础配置（授权入口）</el-radio-button>
        <el-radio-button label="imports">评论导入</el-radio-button>
        <el-radio-button label="sync">索引同步</el-radio-button>
      </el-radio-group>
    </div>

    <component :is="currentPane" v-if="tab !== 'sync'" :key="tab" />

    <div v-else class="sync-panel">
      <div class="eagle-card">
        <div class="eagle-card__head">
          <div class="eagle-card__title">索引同步状态</div>
          <div>
            <span>{{ dataset?.datasetKey || '未选择数据集' }}</span>
            <el-date-picker v-model="dates" type="daterange" value-format="YYYY-MM-DD"
              start-placeholder="开始日期" end-placeholder="结束日期" size="small" @change="loadSync" />
            <el-button size="small" :loading="loading" @click="loadSync">刷新</el-button>
            <el-button size="small" type="primary" :loading="rebuilding" :disabled="!scope || !adminConfigured || loading" @click="rebuild">重建 / 重放</el-button>
          </div>
        </div>
        <div class="eagle-card__body">
          <el-alert v-if="syncError" :title="syncError" type="error" show-icon :closable="false" style="margin-bottom: 12px" />
          <p v-if="!adminConfigured">重建索引需要在基础配置中设置管理员口令。</p>
          <pre v-if="status" class="json-box">{{ pretty(status) }}</pre>
          <el-empty v-else description="暂无状态（接口未返回）" :image-size="70" />
        </div>
      </div>
      <div class="eagle-card" style="margin-top: 14px">
        <div class="eagle-card__head"><div class="eagle-card__title">覆盖凭据</div></div>
        <div class="eagle-card__body">
          <el-alert v-if="coverageError" :title="coverageError" type="error" :closable="false" />
          <pre v-else-if="coverage?.length" class="json-box">{{ pretty(coverage) }}</pre>
          <el-empty v-else description="暂无覆盖数据" :image-size="70" />
        </div>
      </div>
    </div>
  </div>
</template>

<script setup>
import { computed, defineAsyncComponent, inject, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { adminCredentials, reviewSyncApi } from '@/api'

const route = useRoute()
const router = useRouter()

const panes = {
  config: defineAsyncComponent(() => import('@/views/Admin.vue')),
  imports: defineAsyncComponent(() => import('@/views/ReviewImports.vue'))
}

const valid = ['config', 'imports', 'sync']
const tab = ref(valid.includes(String(route.query.tab)) ? String(route.query.tab) : 'config')
const currentPane = computed(() => panes[tab.value] || panes.config)

const dataset = inject('dataset', ref(null))
const dates = ref([])
const coverageError = ref('')
const adminConfigured = ref(false)
let loadId = 0
const scope = computed(() => {
  const [start, last] = dates.value || []
  if (!dataset.value?.datasetKey || !start || !last) return null
  // ① 日期控件结束日包含当天，索引接口使用排他的结束边界。
  const end = new Date(`${last}T00:00:00Z`)
  end.setUTCDate(end.getUTCDate() + 1)
  return { datasetKey: dataset.value.datasetKey, start, end: end.toISOString().slice(0, 10) }
})
const status = ref(null)
const coverage = ref(null)
const loading = ref(false)
const rebuilding = ref(false)
const syncError = ref('')

function pretty(v) {
  try {
    return JSON.stringify(v, null, 2)
  } catch (e) {
    return String(v)
  }
}

function syncTab() {
  router.replace({ path: '/model-data', query: { ...route.query, tab: tab.value } })
  if (tab.value === 'sync') loadSync()
}

async function loadSync() {
  const id = ++loadId
  const range = scope.value
  adminConfigured.value = Boolean(adminCredentials().token)
  loading.value = true
  coverage.value = null
  coverageError.value = ''
  syncError.value = ''
  const [state, result] = await Promise.allSettled([
    reviewSyncApi.status(),
    range ? reviewSyncApi.coverage(range) : Promise.resolve(null)
  ])
  if (id !== loadId) return
  status.value = state.status === 'fulfilled' ? state.value : null
  if (state.status === 'rejected') syncError.value = state.reason?.message || '索引状态查询失败'
  coverage.value = result.status === 'fulfilled' ? result.value : null
  if (result.status === 'rejected') coverageError.value = result.reason?.message || '覆盖率查询失败'
  loading.value = false
}

async function rebuild() {
  if (!scope.value || !adminConfigured.value) return
  rebuilding.value = true
  syncError.value = ''
  try {
    await reviewSyncApi.rebuild(scope.value)
    ElMessage.success('已提交重建，稍后刷新状态')
    await loadSync()
  } catch (e) {
    syncError.value = e.message || '重建失败（写操作需要管理员口令，见基础配置）'
  } finally {
    rebuilding.value = false
  }
}

watch(
  () => route.query.tab,
  (v) => {
    const next = valid.includes(String(v)) ? String(v) : 'config'
    if (next !== tab.value) {
      tab.value = next
      if (next === 'sync') loadSync()
    }
  }
)

watch(() => [dataset.value?.datasetKey, dataset.value?.defaultStartDate, dataset.value?.defaultEndDate],
  ([key, start, end]) => {
    if (!key || !start || !end) return
    dates.value = [start, end]
    if (tab.value === 'sync') loadSync()
  }, { immediate: true })

onMounted(() => {
  if (tab.value === 'sync' && !loading.value && !status.value) loadSync()
})
</script>

<style scoped>
.review-switch {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 12px;
}
.json-box {
  margin: 0;
  max-height: 380px;
  overflow: auto;
  background: #f7f9fc;
  border-radius: 6px;
  padding: 12px;
  font-size: 12px;
  line-height: 1.6;
}
</style>
