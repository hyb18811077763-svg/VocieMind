<template>
  <div>
    <el-alert type="info" :closable="false"
      title="按模板上传评论：去重键是「平台评论ID」，同一标识重复上传不会重复写入；失败行可修正后重试。" />
    <ChartPanel title="上传评论">
      <div class="upload-row">
        <el-upload drag :show-file-list="false" :auto-upload="false" accept=".xlsx"
          :on-change="pick" :disabled="busy">
          <div class="drop">
            <b>{{ file ? file.name : '点击或拖拽 .xlsx 到此处' }}</b>
            <span>{{ file ? '已选择，点击「开始导入」' : '请先用右侧「下载 Excel 模板」填写' }}</span>
          </div>
        </el-upload>
        <div class="options">
          <el-select v-model="platform" placeholder="平台（可选，表格内有则以表格为准）" clearable style="width: 100%">
            <el-option v-for="p in platforms" :key="p" :label="p" :value="p" />
          </el-select>
          <el-select v-model="datasetKey" style="width: 100%">
            <el-option label="用户导入数据（user）" value="user" />
            <el-option label="预置美妆样例（beauty-demo）" value="beauty-demo" />
          </el-select>
          <div class="actions">
            <el-button type="primary" :loading="busy" :disabled="!file" @click="submit">开始导入</el-button>
            <el-button @click="downloadTemplate">下载 Excel 模板</el-button>
          </div>
          <p class="note">必填列：平台评论ID、评论内容、商品SKU、发表时间。评分 1~5 可选，情感列可留空由识别服务推断。</p>
        </div>
      </div>
    </ChartPanel>

    <ChartPanel title="导入批次">
      <template #extra>
        <div class="tools">
          <el-button @click="load" :loading="loading">刷新</el-button>
        </div>
      </template>
      <el-table :data="batches" v-loading="loading" row-key="id" @row-click="openDetail">
        <el-table-column prop="batchNo" label="批次号" min-width="230" />
        <el-table-column prop="fileName" label="文件" min-width="150" show-overflow-tooltip />
        <el-table-column prop="platform" label="平台" width="90" />
        <el-table-column label="数据集" width="120">
          <template #default="{ row }">{{ row.datasetKey === 'beauty-demo' ? '预置样例' : '用户导入' }}</template>
        </el-table-column>
        <el-table-column label="状态" width="100">
          <template #default="{ row }">
            <el-tag :type="statusType(row.status)">{{ statusName(row.status) }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="成功 / 重复 / 失败" width="170">
          <template #default="{ row }">
            <b class="ok">{{ number(row.successRows) }}</b> /
            <span class="dup">{{ number(row.duplicateRows) }}</span> /
            <span class="bad">{{ number(row.failedRows) }}</span>
          </template>
        </el-table-column>
        <el-table-column label="时间" width="170">
          <template #default="{ row }">{{ time(row.createdAt) }}</template>
        </el-table-column>
        <el-table-column label="操作" width="290">
          <template #default="{ row }">
            <el-button link type="primary" @click.stop="openDetail(row)">查看明细</el-button>
            <el-button link @click.stop="downloadFile(row)">原文件</el-button>
            <el-button link type="primary" :disabled="!row.successRows" @click.stop="openBatchComments(row)">查评论</el-button>
            <el-button link type="danger" @click.stop="rollback(row)">回滚</el-button>
          </template>
        </el-table-column>
      </el-table>
      <el-pagination v-model:current-page="page" :total="total" :page-size="size"
        layout="total,prev,pager,next" @current-change="load" />
    </ChartPanel>

    <el-drawer v-model="detailOpen" size="720px" :title="`批次 ${current?.batchNo || ''}`">
      <template v-if="current">
        <div class="summary">
          <el-tag :type="statusType(current.status)">{{ statusName(current.status) }}</el-tag>
          <span>{{ current.message }}</span>
          <span class="note" v-if="current.retriedFromId">重试自批次 #{{ current.retriedFromId }}</span>
        </div>
        <div class="tools">
          <el-radio-group v-model="rowFilter" size="small" @change="loadDetail">
            <el-radio-button label="">全部</el-radio-button>
            <el-radio-button label="SUCCESS">成功</el-radio-button>
            <el-radio-button label="DUPLICATE">重复</el-radio-button>
            <el-radio-button label="FAILED">失败</el-radio-button>
          </el-radio-group>
          <el-button size="small" :disabled="!current.failedRows" :loading="busy" @click="retry">重试失败行</el-button>
          <el-button size="small" @click="downloadFile(current)">下载原文件</el-button>
        </div>
        <el-table :data="rows" size="small" max-height="520">
          <el-table-column prop="rowNo" label="行" width="60" />
          <el-table-column prop="platformCommentId" label="来源标识" width="140" show-overflow-tooltip />
          <el-table-column prop="sku" label="SKU" width="130" show-overflow-tooltip />
          <el-table-column prop="contentPreview" label="内容" min-width="180" show-overflow-tooltip />
          <el-table-column label="状态" width="90">
            <template #default="{ row }">
              <el-tag size="small" :type="statusType(row.status)">{{ statusName(row.status) }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="reason" label="原因" min-width="180" show-overflow-tooltip />
          <el-table-column label="评论" width="90">
            <template #default="{ row }">
              <el-button v-if="row.commentId" link type="primary" @click="openComment(row.commentId)">查看</el-button>
              <span v-else class="note">—</span>
            </template>
          </el-table-column>
        </el-table>
        <p class="note">「查看」打开这条评论的原文，用于验收「从导入点开同一条原评论」。</p>

        <el-dialog v-model="commentOpen" title="原评论" width="560px">
          <template v-if="comment">
            <p><b>{{ comment.sku }}</b> · {{ comment.sentimentLabel }} · {{ time(comment.publishTime) }}</p>
            <p class="comment-text">{{ comment.content }}</p>
            <p class="note">来源ID：{{ comment.platformCommentId }} · 批次：{{ comment.batchNo || '—' }}</p>
            <div class="tag-row">
              <el-tag v-for="t in comment.tags" :key="t" size="small" type="info">{{ t }}</el-tag>
            </div>
          </template>
        </el-dialog>
      </template>
    </el-drawer>
  </div>
</template>

<script setup>
import { onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import ChartPanel from '@/components/ChartPanel.vue'
import { reviewImportApi, dimensionApi } from '@/api'
import { ElMessageBox } from 'element-plus'
import { adminCredentials } from '@/api'

const batches = ref([])
const total = ref(0)
const page = ref(1)
const size = 10
const loading = ref(false)
const busy = ref(false)
const file = ref(null)
const platform = ref('')
const datasetKey = ref('user')
const platforms = ref([])
const detailOpen = ref(false)
const current = ref(null)
const rows = ref([])
const rowFilter = ref('')
const commentOpen = ref(false)
const comment = ref(null)

const number = (n) => (n == null ? 0 : Number(n).toLocaleString('zh-CN'))
const time = (v) => (v ? String(v).replace('T', ' ').slice(0, 19) : '—')
const statusName = (s) => ({ SUCCESS: '成功', PARTIAL: '部分成功', FAILED: '失败', DUPLICATE: '重复' }[s] || s)
const statusType = (s) => ({ SUCCESS: 'success', PARTIAL: 'warning', FAILED: 'danger', DUPLICATE: 'info' }[s] || 'info')

function pick(uploadFile) {
  const name = uploadFile?.name || ''
  if (!name.toLowerCase().endsWith('.xlsx')) {
    ElMessage.warning('只支持 .xlsx，请先下载模板')
    file.value = null
    return
  }
  file.value = uploadFile.raw
}

async function load() {
  loading.value = true
  try {
    const data = await reviewImportApi.list({ page: page.value, size })
    batches.value = data.records || []
    total.value = Number(data.total || 0)
  } finally {
    loading.value = false
  }
}

async function submit() {
  if (!file.value) return
  busy.value = true
  try {
    const data = await reviewImportApi.upload(file.value, platform.value, datasetKey.value)
    ElMessage.success(data?.batch?.message || '导入完成')
    file.value = null
    page.value = 1
    await load()
    if (data?.batch) openDetail(data.batch)
  } finally {
    busy.value = false
  }
}

async function openDetail(row) {
  current.value = row
  rowFilter.value = ''
  detailOpen.value = true
  await loadDetail()
}

async function loadDetail() {
  if (!current.value) return
  const data = await reviewImportApi.detail(current.value.id, rowFilter.value)
  current.value = data.batch
  rows.value = data.rows || []
}

async function retry() {
  busy.value = true
  try {
    const data = await reviewImportApi.retry(current.value.id)
    ElMessage.success('已按原文件重试失败行')
    await load()
    await openDetail(data.batch)
  } finally {
    busy.value = false
  }
}

function downloadTemplate() {
  window.open('/api/review-imports/template', '_blank')
}

function downloadFile(row) {
  window.open(`/api/review-imports/${row.id}/file`, '_blank')
}

const router = useRouter()

/** 同步完成后核对索引：按批次覆盖日期查覆盖凭据，再跳到该数据集的评论列表 */
async function openBatchComments(row) {
  const datasetKey = row.datasetKeyGlobal || row.datasetKey
  const params = { batchNo: row.batchNo }
  if (datasetKey) params.datasetKey = datasetKey
  if (row.coveredStart) params.startDate = row.coveredStart
  if (row.coveredEnd) params.endDate = row.coveredEnd
  router.push({ path: '/search', query: params })
}

async function rollback(row) {
  const ok = await ElMessageBox.confirm(
    `回滚批次 ${row.batchNo} 会删除该批已导入的评论并在索引里写入删除标记，确认继续？`,
    '回滚导入批次', { type: 'warning', confirmButtonText: '回滚', cancelButtonText: '取消' }
  ).catch(() => false)
  if (!ok) return
  if (!adminCredentials().token) {
    ElMessage.warning('请先在「基础配置 → 演示权限」填写管理员口令')
    return
  }
  busy.value = true
  try {
    const res = await reviewImportApi.rollback(row.id)
    ElMessage.success(`已回滚 ${res?.deleted ?? 0} 条评论，操作者 ${res?.operator || '—'}`)
    await load()
  } catch (e) {
    ElMessage.error(e.message || '回滚失败')
  } finally {
    busy.value = false
  }
}

async function openComment(commentId) {
  comment.value = await reviewImportApi.comment(commentId)
  commentOpen.value = true
}

onMounted(async () => {
  await load()
  try {
    platforms.value = (await dimensionApi.products()).map((p) => p.channelName).filter(Boolean)
    platforms.value = [...new Set(platforms.value)]
  } catch (e) {
    platforms.value = []
  }
})
</script>

<style scoped>
.upload-row { display: grid; grid-template-columns: minmax(0, 1.2fr) minmax(280px, 1fr); gap: 16px; }
.drop { padding: 26px 12px; display: flex; flex-direction: column; gap: 6px; }
.drop b { font-size: 14px; color: #2a3a52; }
.drop span { font-size: 12px; color: #8792a3; }
.options { display: flex; flex-direction: column; gap: 10px; }
.actions { display: flex; gap: 10px; }
.tools { display: flex; gap: 10px; align-items: center; flex-wrap: wrap; margin-bottom: 10px; }
.summary { display: flex; align-items: center; gap: 10px; margin-bottom: 10px; font-size: 13px; color: #455b76; }
.note { color: #7b8494; font-size: 12px; line-height: 1.7; }
.comment-text { padding: 12px; background: #f7f9fc; border-radius: 8px; line-height: 1.8; }
.tag-row { display: flex; gap: 6px; flex-wrap: wrap; }
.ok { color: #2dbd80; }
.dup { color: #b08900; }
.bad { color: #d94848; }
@media (max-width: 1100px) { .upload-row { grid-template-columns: 1fr; } }
</style>
