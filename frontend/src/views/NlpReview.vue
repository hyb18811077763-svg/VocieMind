<template>
  <div>
    <el-alert type="warning" :closable="false"
      title="真实来源未就绪：合格记录停在「等待百度配置」，不写中性/空标签，也不整批转 DeepSeek。">
      <template #default>
        <span class="alert-inline">
          百度开关关闭时维持待处理；DeepSeek 凭证缺失只记「待联调」。
          <InfoTip text="百度账号未申请期间百度开关默认关闭：合格记录停在「等待百度配置」，不会写成中性/空标签，也不会整批转 DeepSeek。DeepSeek 凭证缺失时同样只记「待联调」。" />
        </span>
      </template>
    </el-alert>

    <el-tabs v-model="tab" class="mt">
      <el-tab-pane label="NLP 复核记录" name="tasks">
        <ChartPanel title="任务与复核状态">
          <div class="toolbar">
            <el-select v-model="query.status" placeholder="全部状态" clearable style="width: 150px" @change="load">
              <el-option v-for="s in statuses" :key="s" :label="s" :value="s" />
            </el-select>
            <el-select v-model="query.kind" placeholder="全部来源" clearable style="width: 130px" @change="load">
              <el-option label="正式 PROD" value="PROD" />
              <el-option label="测试 TEST" value="TEST" />
            </el-select>
            <el-input v-model="query.q" placeholder="评论 ID / 内容关键字" clearable style="width: 220px" @keyup.enter="load" />
            <el-button type="primary" @click="load">查询</el-button>
            <el-button :loading="running" @click="runOnce">立即调度一轮</el-button>
            <span class="counts">
              <el-tag v-for="(v, k) in counts" :key="k" :type="tagType(k)" class="mr">{{ k }} {{ v }}</el-tag>
            </span>
          </div>

          <el-table :data="items" v-loading="loading" size="small" stripe>
            <el-table-column prop="id" label="ID" width="70" />
            <el-table-column prop="sourceCommentId" label="评论 ID" width="150" />
            <el-table-column prop="sku" label="SKU" width="90" />
            <el-table-column prop="content" label="原文" min-width="240" show-overflow-tooltip />
            <el-table-column label="来源" width="90">
              <template #default="{ row }">
                <el-tag size="small" :type="row.sourceKind === 'TEST' ? 'warning' : 'info'">{{ row.sourceKind }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="百度初判" width="150">
              <template #default="{ row }">
                <span v-if="row.baiduSentiment">{{ row.baiduSentiment }} / {{ row.baiduConfidence }}</span>
                <span v-else class="muted">未调用</span>
              </template>
            </el-table-column>
            <el-table-column prop="gateReason" label="待复核原因" width="150" show-overflow-tooltip />
            <el-table-column label="状态" width="130">
              <template #default="{ row }">
                <el-tag size="small" :type="tagType(row.status)">{{ row.status }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="90" fixed="right">
              <template #default="{ row }">
                <el-button link type="primary" @click="openDetail(row.id)">详情</el-button>
              </template>
            </el-table-column>
          </el-table>
          <el-pagination class="mt" layout="total, prev, pager, next" :total="total" :page-size="query.size"
            :current-page="query.page + 1" @current-change="p => { query.page = p - 1; load() }" />
        </ChartPanel>
      </el-tab-pane>

      <el-tab-pane label="脱敏测试任务" name="test">
        <ChartPanel title="联调一条测试复核任务">
          <div class="panel-hint">
            测试任务标 TEST，落隔离数据集，不进正式检索口径
            <InfoTip text="测试任务走同一套门禁、校验与保存逻辑，标记 TEST，落在隔离数据集，不冒充百度初判，也不进正式检索口径。" />
          </div>
          <el-form label-width="90px">
            <el-form-item label="评论原文">
              <el-input v-model="testForm.content" type="textarea" :rows="3"
                placeholder="例如：手机用了一周，发热明显，充电慢" />
            </el-form-item>
            <el-form-item label="SKU">
              <el-input v-model="testForm.sku" style="width: 200px" placeholder="可留空" />
            </el-form-item>
            <el-button type="primary" @click="createTest">创建并标记 TEST</el-button>
          </el-form>
        </ChartPanel>
      </el-tab-pane>
    </el-tabs>

    <el-drawer v-model="drawer" title="复核文档" size="720px">
      <!-- 版本展示与首页卡片共用同一个组件：两边说法不一致就是错数 -->
      <NlpReviewDocViewer
        :detail="detail"
        :loading="detailLoading"
        :error="detailError"
        :forbidden="detailForbidden"
        :read-only="false"
      />
      <template v-if="detail">

        <el-divider />
        <h4>人工结论</h4>
        <div class="panel-hint">
          人工结论只追加一版，历史版本与审计保留
          <InfoTip text="人工结论只追加一版文档并推进任务状态，之前的复核文档与审计记录都保留。" />
        </div>
        <el-form label-width="90px">
          <el-form-item label="结论">
            <el-radio-group v-model="decision.action">
              <el-radio value="PASS">通过并发布</el-radio>
              <el-radio value="NEED_HUMAN">仍需人工处理</el-radio>
            </el-radio-group>
          </el-form-item>
          <el-form-item label="情感">
            <el-select v-model="decision.sentiment" style="width: 160px" clearable>
              <el-option label="好评" value="好评" />
              <el-option label="中评" value="中评" />
              <el-option label="差评" value="差评" />
            </el-select>
          </el-form-item>
          <el-form-item label="标签">
            <el-select v-model="decision.tags" multiple filterable style="width: 100%">
              <el-option v-for="t in taxonomy" :key="t" :label="t" :value="t" />
            </el-select>
          </el-form-item>
          <el-form-item label="备注">
            <el-input v-model="decision.note" type="textarea" :rows="2" />
          </el-form-item>
          <el-button type="primary" :loading="deciding" @click="submitDecision">提交结论</el-button>
        </el-form>
      </template>
    </el-drawer>
  </div>
</template>

<script setup>
import { inject, onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import ChartPanel from '@/components/ChartPanel.vue'
import InfoTip from '@/components/InfoTip.vue'
import NlpReviewDocViewer from '@/components/NlpReviewDocViewer.vue'
import { nlpApi } from '@/api'

// 详情按页头数据集校验：不传 datasetKey 服务端按默认数据集判定，官方页打开必然 403
const dataset = inject('dataset', ref(null))
const tab = ref('tasks')
const loading = ref(false)
const running = ref(false)
const deciding = ref(false)
const items = ref([])
const total = ref(0)
const counts = ref({})
const taxonomy = ref([])
const drawer = ref(false)
const detail = ref(null)
// 打开详情失败要在抽屉里说清楚：403（数据集/SKU 越权）和网络错误不能都只弹个 toast
const detailLoading = ref(false)
const detailError = ref('')
const detailForbidden = ref(false)
const statuses = ['PENDING', 'WAITING_BAIDU', 'WAITING_MODEL', 'REVIEWING', 'PASSED', 'NEED_HUMAN', 'PUBLISHED', 'PUBLISH_PENDING', 'FAILED']
const query = reactive({ status: '', kind: '', q: '', page: 0, size: 10 })
const testForm = reactive({ content: '', sku: '' })
const decision = reactive({ action: 'PASS', sentiment: '', tags: [], note: '' })

function tagType(status) {
  if (!status) return 'info'
  if (status === 'PUBLISHED' || status === 'PASSED') return 'success'
  if (status === 'NEED_HUMAN' || status === 'FAILED') return 'danger'
  if (status.startsWith('WAITING')) return 'warning'
  return 'info'
}

async function load() {
  loading.value = true
  try {
    const [page, status] = await Promise.all([nlpApi.tasks(query), nlpApi.status()])
    items.value = page.items || []
    total.value = page.total || 0
    counts.value = status.counts || {}
    taxonomy.value = status.taxonomyTags || []
  } catch (e) {
    ElMessage.error(e?.response?.data?.message || e.message)
  } finally {
    loading.value = false
  }
}

async function runOnce() {
  running.value = true
  try {
    const res = await nlpApi.run()
    ElMessage.success(`本轮：${JSON.stringify(res)}`)
    await load()
  } catch (e) {
    ElMessage.error(e?.response?.data?.message || e.message)
  } finally {
    running.value = false
  }
}

async function openDetail(id) {
  detail.value = null
  detailError.value = ''
  detailForbidden.value = false
  detailLoading.value = true
  drawer.value = true
  try {
    detail.value = await nlpApi.detail(id, { datasetKey: dataset.value?.datasetKey })
    decision.action = 'PASS'
    decision.sentiment = detail.value.baiduSentiment || ''
    decision.tags = detail.value.tags ? detail.value.tags.split(',') : []
    decision.note = ''
  } catch (e) {
    detailError.value = e?.response?.data?.message || e.message || '复核文档加载失败'
    detailForbidden.value = e?.response?.status === 403
  } finally {
    detailLoading.value = false
  }
}

async function submitDecision() {
  deciding.value = true
  try {
    const res = await nlpApi.decide(detail.value.id, { ...decision })
    ElMessage.success(`已保存结论，状态 ${res.status}${res.mongoDocId ? '，已发布' : ''}`)
    drawer.value = false
    await load()
  } catch (e) {
    ElMessage.error(e?.response?.data?.message || e.message)
  } finally {
    deciding.value = false
  }
}

async function createTest() {
  if (!testForm.content.trim()) {
    ElMessage.warning('先填评论原文')
    return
  }
  try {
    const res = await nlpApi.testTask({ ...testForm })
    ElMessage.success(`已创建测试任务 #${res.taskId}`)
    testForm.content = ''
    await load()
  } catch (e) {
    ElMessage.error(e?.response?.data?.message || e.message)
  }
}

function pretty(obj) {
  try {
    return JSON.stringify(obj, null, 2)
  } catch (e) {
    return String(obj)
  }
}

onMounted(load)
</script>

<style scoped>
.toolbar { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; margin-bottom: 12px; }
.counts { margin-left: auto; display: flex; gap: 6px; flex-wrap: wrap; }
.mr { margin-right: 4px; }
.mb { margin-bottom: 8px; }
.mt { margin-top: 12px; }
.muted { color: var(--el-text-color-secondary); font-size: 12px; }
.json { background: var(--el-fill-color-light); padding: 10px; border-radius: 4px; font-size: 12px; white-space: pre-wrap; }
</style>
