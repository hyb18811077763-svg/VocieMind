<template>
  <div>
    <el-tabs v-model="tab" class="mt">
      <el-tab-pane label="治理记录" name="records">
        <ChartPanel
          title="最新治理版本"
          title-tip="治理进度以「已核验归档」为锚点，不由评论发布时间筛选；人工确认 SKU 会写回商品维表，并把该归档标记为待重算，下一轮 Spark 读到结论后重新治理。"
        >
          <div class="toolbar">
            <el-select v-model="gate" clearable placeholder="全部门禁" style="width: 176px" @change="loadRecords">
              <!-- label 换中文，value 保持英文枚举，筛请求体不变 -->
              <el-option label="已通过（PASS）" value="PASS" />
              <el-option label="待复核（REVIEW）" value="REVIEW" />
              <el-option label="未通过（REJECT）" value="REJECT" />
              <el-option label="重复记录（DUP）" value="DUP" />
            </el-select>
            <el-button @click="loadRecords">刷新</el-button>
            <span class="muted">版本 {{ govVersion || '-' }}</span>
          </div>
          <el-table :data="records" v-loading="loadingRecords" size="small" stripe>
            <el-table-column prop="sourceCommentId" label="评论 ID" width="150" />
            <el-table-column prop="sku" label="SKU" width="90" />
            <el-table-column prop="content" label="原文" min-width="260" show-overflow-tooltip />
            <el-table-column label="门禁" width="104">
              <template #default="{ row }">
                <el-tag size="small" :type="gateTagType(row.gate)">{{ gateLabel(row.gate) }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="去重" width="120">
              <template #default="{ row }">
                <span :class="{ muted: row.dedupeStatus === 'UNIQUE' }">{{ dedupeLabel(row.dedupeStatus) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="风险原因" width="220" show-overflow-tooltip>
              <template #default="{ row }">{{ riskFlagsLabel(row.riskFlags) }}</template>
            </el-table-column>
            <el-table-column prop="publishTime" label="发布时间" width="170" />
          </el-table>
        </ChartPanel>
      </el-tab-pane>

      <el-tab-pane label="人工复核" name="reviews">
        <ChartPanel title="待处理风险">
          <div class="toolbar">
            <el-select v-model="status" clearable placeholder="全部状态" style="width: 176px" @change="loadReviews">
              <el-option label="待处理（PENDING）" value="PENDING" />
              <el-option label="已确认（CONFIRMED）" value="CONFIRMED" />
              <el-option label="已回流（APPLIED）" value="APPLIED" />
              <el-option label="已被替代（SUPERSEDED）" value="SUPERSEDED" />
            </el-select>
            <el-button @click="loadReviews">刷新</el-button>
            <el-tag type="warning" class="ml">待处理 {{ pending }}</el-tag>
          </div>
          <el-table :data="reviews" v-loading="loadingReviews" size="small" stripe>
            <el-table-column prop="id" label="ID" width="70" />
            <el-table-column prop="sourceCommentId" label="评论 ID" width="150" />
            <el-table-column prop="content" label="原文" min-width="240" show-overflow-tooltip />
            <el-table-column label="风险原因" width="200" show-overflow-tooltip>
              <template #default="{ row }">{{ riskFlagsLabel(row.riskFlags) }}</template>
            </el-table-column>
            <el-table-column prop="sku" label="SKU" width="90" />
            <el-table-column label="状态" width="110">
              <template #default="{ row }">
                <el-tag size="small" :type="row.status === 'PENDING' ? 'warning' : (row.status === 'APPLIED' ? 'success' : 'info')"
                  :title="row.status">
                  {{ reviewStatusLabel(row.status) }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="decidedBy" label="处理人" width="100" />
            <el-table-column label="操作" width="90" fixed="right">
              <template #default="{ row }">
                <el-button link type="primary" :disabled="row.status === 'APPLIED'" @click="openConfirm(row)">确认</el-button>
              </template>
            </el-table-column>
          </el-table>
        </ChartPanel>
      </el-tab-pane>
    </el-tabs>

    <el-dialog v-model="dialog" title="人工确认" width="520px">
      <el-descriptions v-if="current" :column="1" border size="small">
        <el-descriptions-item label="评论 ID">{{ current.sourceCommentId }}</el-descriptions-item>
        <el-descriptions-item label="原文">{{ current.content }}</el-descriptions-item>
        <el-descriptions-item label="风险原因">{{ riskFlagsLabel(current.riskFlags) }}</el-descriptions-item>
        <el-descriptions-item label="归档键">{{ current.archiveKey }}</el-descriptions-item>
      </el-descriptions>
      <el-form label-width="90px" class="mt">
        <el-form-item label="确认 SKU">
          <el-input v-model="form.sku" placeholder="标准 SKU，例如 7002" />
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="form.note" type="textarea" :rows="2" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialog = false">取消</el-button>
        <div class="dialog-note">确认会写回商品维表，并把该归档标记为待重算。</div>
        <el-button type="primary" :loading="saving" @click="submit">确认并标记回流</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import ChartPanel from '@/components/ChartPanel.vue'
import { govApi } from '@/api'
import { gateLabel, gateTagType, dedupeLabel, riskFlagsLabel, reviewStatusLabel } from '@/utils/collectDisplay.mjs'

const tab = ref('records')
const gate = ref('')
const status = ref('PENDING')
const records = ref([])
const reviews = ref([])
const govVersion = ref(null)
const pending = ref(0)
const loadingRecords = ref(false)
const loadingReviews = ref(false)
const dialog = ref(false)
const saving = ref(false)
const current = ref(null)
const form = reactive({ sku: '', note: '' })

async function loadRecords() {
  loadingRecords.value = true
  try {
    const res = await govApi.records({ gate: gate.value || undefined, limit: 100 })
    records.value = res.items || []
    govVersion.value = res.govVersion
  } catch (e) {
    ElMessage.error(e?.response?.data?.message || e.message)
  } finally {
    loadingRecords.value = false
  }
}

async function loadReviews() {
  loadingReviews.value = true
  try {
    const res = await govApi.reviews({ status: status.value || undefined, size: 50 })
    reviews.value = res.items || []
    pending.value = res.pending || 0
  } catch (e) {
    ElMessage.error(e?.response?.data?.message || e.message)
  } finally {
    loadingReviews.value = false
  }
}

function openConfirm(row) {
  current.value = row
  form.sku = row.decisionSku || row.sku || ''
  form.note = ''
  dialog.value = true
}

async function submit() {
  saving.value = true
  try {
    const res = await govApi.confirm(current.value.id, { ...form })
    ElMessage.success(`已确认，SKU=${res.sku || '-'}；${res.nextStep}`)
    dialog.value = false
    await loadReviews()
  } catch (e) {
    ElMessage.error(e?.response?.data?.message || e.message)
  } finally {
    saving.value = false
  }
}

onMounted(() => {
  loadRecords()
  loadReviews()
})
</script>

<style scoped>
.toolbar { display: flex; gap: 8px; align-items: center; margin-bottom: 12px; }
.mt { margin-top: 12px; }
.ml { margin-left: auto; }
.muted { color: var(--el-text-color-secondary); font-size: 12px; }
</style>
