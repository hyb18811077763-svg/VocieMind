<template>
  <div>
    <div class="report-toolbar">
      <el-radio-group v-model="reportType" size="small" @change="onTypeChange">
        <el-radio-button label="DAILY">日报</el-radio-button>
        <el-radio-button label="WEEKLY">周报</el-radio-button>
      </el-radio-group>
      <el-button size="small" :loading="listLoading" @click="loadList">刷新列表</el-button>
      <span class="muted">共 {{ list.length }} 份已发布报告</span>
      <el-tag v-if="job" size="small" :type="jobTagType(job)" effect="plain" class="report-toolbar__job">
        {{ jobStatusText(job) }}
      </el-tag>
      <el-button type="primary" size="small" class="report-toolbar__gen" @click="openGenerate">
        生成{{ typeLabel }}
      </el-button>
    </div>

    <el-alert
      v-if="listError"
      :title="listError"
      :type="listDenied ? 'warning' : 'error'"
      :description="listDenied ? '这是服务端鉴权结论（越权 / 未登录），不是网络故障。身份由网关或演示配置提供，页面不提供绕过入口。' : ''"
      show-icon
      :closable="false"
      style="margin-bottom: 12px"
    />

    <div class="report-layout">
      <div class="eagle-card report-list">
        <div class="eagle-card__head">
          <div class="eagle-card__title">已发布报告</div>
        </div>
        <div class="eagle-card__body" style="padding: 8px 10px">
          <el-table
            :data="list"
            size="small"
            stripe
            v-loading="listLoading"
            highlight-current-row
            :current-row-key="currentRecordId"
            row-key="recordId"
            empty-text="没有已发布的报告"
            @row-click="selectRecord"
          >
            <el-table-column prop="bizDate" label="业务日期" width="102" />
            <el-table-column label="商品范围" min-width="90">
              <template #default="{ row }">{{ row.scopeSku || '全盘' }}</template>
            </el-table-column>
            <el-table-column label="版本" width="64" align="center">
              <template #default="{ row }">v{{ row.versionNo }}</template>
            </el-table-column>
            <el-table-column label="校验" width="96" align="center">
              <template #default="{ row }">
                <el-tag size="small" effect="plain" :type="validationMeta(row.validationStatus).type">
                  {{ validationMeta(row.validationStatus).label }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="发布时间" width="150">
              <template #default="{ row }">
                <span :title="fmtTimeFull(row.publishedAt)">{{ fmtTimeFull(row.publishedAt) }}</span>
              </template>
            </el-table-column>
          </el-table>
        </div>
      </div>

      <div class="eagle-card report-detail">
        <div class="eagle-card__head">
          <div class="eagle-card__title">报告正文</div>
          <div class="report-detail__actions">
            <el-select
              v-if="versions.length > 1"
              v-model="currentVersionId"
              size="small"
              style="width: 200px"
              @change="loadVersion"
            >
              <el-option
                v-for="v in versions"
                :key="v.versionId"
                :label="`v${v.versionNo} · ${modeLabel(v.mode)} · ${fmtTime(v.publishedAt)}`"
                :value="v.versionId"
              />
            </el-select>
            <el-tag v-if="detail" size="small" effect="plain" :type="fileMeta.type">{{ fileMeta.label }}</el-tag>
            <el-button size="small" :loading="fileBusy === 'preview'" :disabled="!detail" @click="preview">PDF 预览</el-button>
            <el-button size="small" :loading="fileBusy === 'download'" :disabled="!detail" @click="download">下载 PDF</el-button>
          </div>
        </div>
        <div class="eagle-card__body report-detail__body" v-loading="detailLoading">
          <el-alert
            v-if="detailError"
            :title="detailError"
            :type="detailDenied ? 'warning' : 'error'"
            show-icon
            :closable="false"
            style="margin-bottom: 12px"
          />
          <template v-if="detail">
            <div class="report-meta">
              <span class="report-meta__title">
                {{ reportTypeLabel(detail.reportType) }} · {{ scopeText }} · v{{ detail.versionNo }}
              </span>
              <el-tag size="small" effect="plain" :type="detail.mode === 'FULL' ? 'success' : 'warning'">
                {{ modeLabel(detail.mode) }}
              </el-tag>
              <el-tag size="small" effect="plain" :type="validationMeta(detail.validationStatus).type">
                {{ validationMeta(detail.validationStatus).label }}
              </el-tag>
              <span class="muted">周期 {{ periodText }}</span>
              <span class="muted">发布 {{ fmtTimeFull(detail.publishedAt) }}</span>
              <span class="muted">来源 {{ detail.source === 'legacy' ? '旧版本接口' : '报告交付接口' }}</span>
            </div>

            <el-alert
              v-if="degradedReason"
              type="warning"
              :title="`该版本按降级口径生成：${degradedReason}`"
              :closable="false"
              show-icon
              class="file-alert"
            />

            <el-alert
              v-if="detail.fileStatus !== 'READY'"
              :type="fileMeta.type"
              :title="`PDF 文件不可预览：${fileMeta.label}`"
              :description="detail.fileReason || fileHint"
              :closable="false"
              show-icon
              class="file-alert"
            />

            <div v-if="validationErrors.length" class="validation-errors">
              <div class="validation-errors__title">校验未通过项</div>
              <ul>
                <li v-for="(e, i) in validationErrors" :key="i" :title="e">{{ validationErrorLabel(e) }}</li>
              </ul>
            </div>

            <el-alert
              v-if="emptyReport"
              type="info"
              title="本期无有效评论"
              description="该版本范围内没有评论数据：占比类指标无法计算，结论与证据为空。"
              :closable="false"
              show-icon
              class="file-alert"
            />

            <div class="report-body">
              <h3 class="report-body__h">核心指标</h3>
              <div class="metric-grid">
                <div v-for="m in metricRows" :key="m.key" class="metric">
                  <div class="metric__label">{{ m.label }}</div>
                  <div class="metric__value">{{ m.value }}</div>
                  <div v-if="m.note" class="metric__note">{{ m.note }}</div>
                </div>
              </div>
              <p v-if="comparison.text" class="report-body__p muted-line">{{ comparison.text }}</p>

              <h3 class="report-body__h">趋势与主要问题</h3>
              <p v-if="analysis.trend" class="report-body__p">{{ analysis.trend }}</p>
              <el-table v-if="trend.length" :data="trend" size="small" class="trend-table">
                <el-table-column prop="period" label="日期" width="110" />
                <el-table-column prop="total" label="评论" width="80" />
                <el-table-column prop="badCount" label="负面" width="80" />
                <el-table-column prop="badRate" label="差评率" width="90" />
              </el-table>
              <div v-if="analysis.risks.length" class="risk-list">
                <div v-for="(r, i) in analysis.risks" :key="i" class="report-risk">
                  <el-tag size="small" effect="plain" :type="r.severity === 'high' ? 'danger' : r.severity === 'low' ? 'info' : 'warning'">
                    {{ severityLabel(r.severity) }}
                  </el-tag>
                  <b>{{ r.title }}</b>
                  <span>{{ r.detail }}</span>
                </div>
              </div>
              <p v-if="!analysis.trend && !trend.length && !analysis.risks.length" class="report-body__p muted-line">
                该版本没有趋势或问题记录。
              </p>

              <h3 class="report-body__h">结论与证据</h3>
              <p v-if="conclusion && !emptyReport" class="report-body__p">{{ conclusion }}</p>
              <p v-else-if="facts" class="report-body__p">{{ facts }}</p>
              <p v-else class="report-body__p muted-line">该版本没有结论正文。</p>
              <!-- 摘要常以事实句开头：剥掉重复的前缀再显示，避免同一句数字出现三遍 -->
              <p v-if="summaryText" class="report-body__p">{{ summaryText }}</p>
              <div v-if="analysis.suggestions.length">
                <div class="report-body__sub">建议</div>
                <ul class="report-body__ul">
                  <li v-for="(s, i) in analysis.suggestions" :key="i">{{ typeof s === 'string' ? s : (s.text || s.title) }}</li>
                </ul>
              </div>
              <div v-if="evidence.length">
                <div class="report-body__sub">证据评论（{{ evidence.length }} 条）</div>
                <div v-for="(e, i) in evidence" :key="i" class="evidence">
                  <el-tag size="small" effect="plain" :type="e.sentiment === '差评' ? 'danger' : 'info'">{{ e.sentiment }}</el-tag>
                  <span class="evidence__id">#{{ e.id }}</span>
                  <span class="evidence__text">{{ e.content }}</span>
                  <span v-if="e.date" class="muted">{{ e.date }}</span>
                </div>
              </div>
              <p v-if="!hasStructuredBody" class="report-body__p muted-line">
                该版本没有结构化正文，仅保留原文供查阅。
              </p>
              <el-collapse v-if="rawBody" style="margin-top: 8px">
                <el-collapse-item title="原始正文（JSON）" name="raw">
                  <pre class="raw-json">{{ rawBody }}</pre>
                </el-collapse-item>
              </el-collapse>
            </div>
          </template>
          <el-empty v-else description="选择左侧报告查看正文" :image-size="80" />
        </div>
      </div>
    </div>

    <!-- ① 日报送到 AI 助手预填，周报继续展示任务进度。 -->
    <el-dialog v-model="genOpen" :title="`生成${typeLabel}`" width="560px" :close-on-click-modal="false">
      <el-form label-width="92px" label-position="left">
        <el-form-item label="报告类型">
          <el-radio-group v-model="reportType" size="small" @change="onTypeChange">
            <el-radio-button label="DAILY">日报</el-radio-button>
            <el-radio-button label="WEEKLY">周报</el-radio-button>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="业务日期">
          <el-date-picker
            v-model="genDate"
            type="date"
            size="small"
            value-format="YYYY-MM-DD"
            placeholder="选择业务日期"
            :disabled-date="futureDate"
            style="width: 180px"
            @change="loadReadiness"
          />
        </el-form-item>
        <el-form-item label="商品范围">
          <el-select v-model="genSku" size="small" style="width: 260px" filterable @change="loadReadiness">
            <el-option label="全盘（不限商品）" value="ALL" />
            <el-option v-for="p in products" :key="p.sku" :label="`${p.sku} · ${p.title || '未命名商品'}`" :value="p.sku" />
          </el-select>
        </el-form-item>
      </el-form>

      <el-alert
        v-if="reportType === 'WEEKLY' && !readiness.ready"
        type="warning"
        :title="`周报暂不可用：${readiness.note || '需要周一至周日七个完整业务日'}`"
        :description="weeklyGapText"
        :closable="false"
        show-icon
        class="gen-alert"
      />
      <p v-else-if="reportType === 'WEEKLY' && readiness.ready" class="gen-hint">
        整周（{{ readiness.windowStart }} ~ 七天）数据已齐备，可直接生成。
      </p>

      <div v-if="reportType === 'WEEKLY' && job" class="gen-job">
        <div class="gen-job__head">
          <el-tag size="small" :type="jobTagType(job)" effect="plain">{{ jobStatusText(job) }}</el-tag>
          <span class="muted">任务 #{{ job.jobId }}</span>
        </div>
        <p v-if="job.status === 'WAITING_DATA'" class="gen-job__line">
          等待原因：{{ waitBlockText(job.blocking) }}
        </p>
        <p v-if="job.watermark" class="gen-job__line muted">实际数据水位：{{ watermarkText }}</p>
        <p v-if="job.status === 'FAILED'" class="gen-job__line gen-job__line--error">
          {{ job.errorCode || '生成失败' }} {{ job.errorMessage || '' }}
        </p>
        <p v-if="job.status === 'PUBLISHED'" class="gen-job__line">
          已发布 {{ modeLabel(job.mode) }} v{{ job.versionNo }}，右侧已定位到该版本。
        </p>
      </div>

      <el-alert v-if="genError" :title="genError" type="error" show-icon :closable="false" class="gen-alert" />

      <template #footer>
        <el-button size="small" @click="genOpen = false">关闭</el-button>
        <el-button v-if="reportType === 'WEEKLY' && job?.status === 'FAILED'" size="small" @click="retryGenerate">重试一轮</el-button>
        <el-button
          size="small"
          type="primary"
          :loading="genBusy || jobRunning"
          :disabled="!genDate || genBusy || jobRunning || (reportType === 'WEEKLY' && !readiness.ready)"
          @click="submitGenerate"
        >
          {{ reportType === 'DAILY' ? '去 AI 助手生成日报' : '生成周报' }}
        </el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="previewOpen" title="报告文件预览" width="80%" top="4vh" @closed="releasePreview">
      <iframe v-if="previewUrl" :src="previewUrl" class="preview-frame" />
      <el-empty v-else description="文件未就绪" :image-size="70" />
    </el-dialog>
  </div>
</template>

<script setup>
import { computed, inject, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { reportApi, fileStatusMeta, isAccessDenied } from '@/api/reportApi'
import { reportV2Api, dimensionApi } from '@/api'
import { useAskStore } from '@/composables/useAskStore'
import {
  reportTypeLabel,
  modeLabel,
  validationMeta,
  fileStateMeta,
  coreMetrics,
  conclusionOf,
  factsOf,
  analysisOf,
  severityLabel,
  trendRows,
  evidenceRows,
  comparisonOf,
  periodOf,
  scopeOf,
  degradedOf,
  isEmptyReport,
  validationErrorLabel,
  jobStatusText,
  jobTagType,
  waitBlockText
} from '@/utils/reportDisplay.mjs'

const route = useRoute()
const router = useRouter()
const askStore = useAskStore()
// 页头数据集切到哪，生成就落到哪：不传 scopeKey 服务端会落到「当前数据集」的用户域，报告进错库
const dataset = inject('dataset', ref(null))

const reportType = ref('DAILY')
// 导入的 reportTypeLabel 是函数：模板里直接写会打印函数体，这里包成计算属性
const typeLabel = computed(() => reportTypeLabel(reportType.value))
const list = ref([])
const listLoading = ref(false)
const listError = ref('')
const listDenied = ref(false)

const versions = ref([])
const currentRecordId = ref(null)
// 版本详情不带 bizDate：周期兜底要借列表行的业务日期，所以留住选中的那一行
const currentRow = ref(null)
const currentVersionId = ref(null)
const detail = ref(null)
const detailLoading = ref(false)
const detailError = ref('')
const detailDenied = ref(false)

const previewOpen = ref(false)
const previewUrl = ref('')
const fileBusy = ref('')

// ---- 生成表单 / 任务进度 ----
const genOpen = ref(false)
const genDate = ref('')
// 'ALL' 是「全盘」的哨兵：el-select 里空字符串会被当成「请选择」，选不中
const genSku = ref('ALL')
const genBusy = ref(false)
const genError = ref('')
const job = ref(null)
const products = ref([])
const readiness = ref({ ready: false, note: '', blocking: '', windowStart: '', coveredWindows: {} })
let pollTimer = null
// epoch 管列表请求竞态；lifeEpoch 只管「页面是否还在」——轮询不能被刷新列表误杀
let epoch = 0
let lifeEpoch = 0
let controller = null

const jobRunning = computed(() => reportType.value === 'WEEKLY' && Boolean(job.value && !['PUBLISHED', 'FAILED'].includes(job.value.status)))
const watermarkText = computed(() => (job.value?.watermark ? String(job.value.watermark).replace('T', ' ').slice(0, 19) : ''))
const weeklyGapText = computed(() => {
  const days = Object.entries(readiness.value.coveredWindows || {})
    .filter(([k, v]) => k.startsWith('day:') && v !== 'COVERED')
    .map(([k, v]) => `${k.slice(4)}（${v === 'MISSING' ? '缺数据' : v}）`)
  return days.length ? '缺失日：' + days.join('、') : ''
})

const fileMeta = computed(() => fileStateMeta(detail.value?.fileStatus))
const fileHint = computed(() => {
  if (detail.value?.source === 'legacy') {
    return 'L8 文件接口（/api/reports/versions/{id}/file）尚未就绪，前端无法确认文件是否已生成；正文仍可阅读。'
  }
  return '文件与正文是两份产物：文件还在生成或未排期时，正文可以先读；稍后刷新列表再试。'
})

const validationErrors = computed(() => {
  const v = detail.value?.validation
  if (!v) return []
  if (Array.isArray(v)) return v
  return Array.isArray(v.errors) ? v.errors : []
})

const body = computed(() => {
  const b = detail.value?.body
  if (!b) return {}
  if (typeof b === 'string') {
    try {
      return JSON.parse(b)
    } catch (e) {
      return { summary: b }
    }
  }
  return b
})

const metricRows = computed(() => coreMetrics(body.value))
const conclusion = computed(() => conclusionOf(body.value))
const facts = computed(() => factsOf(body.value))

const summaryText = computed(() => {
  const raw = analysis.value.summary
  if (!raw) return ''
  const f = facts.value
  const stripped = f && raw.startsWith(f) ? raw.slice(f.length).trim() : raw
  return stripped && stripped !== conclusion.value ? stripped : ''
})
const analysis = computed(() => analysisOf(body.value))
const trend = computed(() => trendRows(body.value))
const evidence = computed(() => evidenceRows(body.value))
const comparison = computed(() => comparisonOf(body.value))
const periodText = computed(() =>
  periodOf(body.value, { ...(detail.value || {}), bizDate: currentRow.value?.bizDate })
)
const scopeText = computed(() => scopeOf(detail.value, body.value))
const degradedReason = computed(() => degradedOf(body.value))
const emptyReport = computed(() => isEmptyReport(body.value))
const hasStructuredBody = computed(
  () => !!(conclusion.value || facts.value || analysis.value.summary || metricRows.value.some((m) => m.value !== '—'))
)
const rawBody = computed(() => {
  if (hasStructuredBody.value) return ''
  try {
    return JSON.stringify(body.value, null, 2)
  } catch (e) {
    return String(body.value)
  }
})

function fmtTime(v) {
  if (!v) return '—'
  return String(v).replace('T', ' ').slice(0, 16)
}

/** 发布时间要能看全：列表列宽 150 也放不下时用 title 兜底 */
function fmtTimeFull(v) {
  if (!v) return '—'
  return String(v).replace('T', ' ').slice(0, 19)
}

function futureDate(d) {
  const today = new Date()
  today.setHours(0, 0, 0, 0)
  return d.getTime() > today.getTime()
}

function yesterday() {
  const d = new Date()
  d.setDate(d.getDate() - 1)
  const m = String(d.getMonth() + 1).padStart(2, '0')
  const day = String(d.getDate()).padStart(2, '0')
  return `${d.getFullYear()}-${m}-${day}`
}

/** Blob URL 是内存句柄：换版本 / 关弹窗 / 卸载都要主动释放，否则每看一次都留一份 */
function releasePreview() {
  if (previewUrl.value && String(previewUrl.value).startsWith('blob:')) {
    URL.revokeObjectURL(previewUrl.value)
  }
  previewUrl.value = ''
}

async function loadList() {
  const my = ++epoch
  if (controller) controller.abort()
  controller = new AbortController()
  listLoading.value = true
  listError.value = ''
  listDenied.value = false
  try {
    const rows = await reportApi.list(reportType.value)
    if (my !== epoch) return
    list.value = Array.isArray(rows) ? rows : []
  } catch (e) {
    if (my !== epoch) return
    listError.value = e.message || '报告列表加载失败'
    listDenied.value = isAccessDenied(e)
    list.value = []
  } finally {
    if (my === epoch) listLoading.value = false
  }
}

async function selectRecord(row, preferVersionId) {
  if (!row?.recordId) return
  currentRecordId.value = row.recordId
  currentRow.value = row
  detail.value = null
  detailError.value = ''
  detailDenied.value = false
  versions.value = []
  try {
    const list = await reportApi.versions(row.recordId)
    versions.value = Array.isArray(list) ? list : []
    const picked = versions.value.find((v) => v.versionId === (preferVersionId || row.versionId)) || versions.value[0]
    currentVersionId.value = picked?.versionId || row.versionId
    if (currentVersionId.value) await loadVersion(currentVersionId.value)
  } catch (e) {
    detailError.value = e.message || '版本列表加载失败'
    detailDenied.value = isAccessDenied(e)
  }
}

let versionLoadId = 0

async function loadVersion(versionId) {
  const id = versionId || currentVersionId.value
  if (!id) return
  const loadId = ++versionLoadId
  detailLoading.value = true
  detailError.value = ''
  detailDenied.value = false
  releasePreview()
  try {
    const version = await reportApi.version(id)
    if (loadId === versionLoadId) detail.value = version
  } catch (e) {
    if (loadId !== versionLoadId) return
    detail.value = null
    // 403 把后端给的具体原因（哪个数据集、哪个 SKU）原样展示，不降级成「网络错误」
    detailError.value = e.message || '版本详情加载失败'
    detailDenied.value = isAccessDenied(e)
  } finally {
    if (loadId === versionLoadId) detailLoading.value = false
  }
}

/** 预览：带身份取字节 → Blob URL 给 iframe；失败展示后端给的原因 */
async function preview() {
  if (!detail.value) return
  fileBusy.value = 'preview'
  try {
    const state = String(detail.value.fileStatus || '').toUpperCase()
    if (state !== 'READY') {
      detailError.value = `文件不可预览：${detail.value.fileReason || '文件未就绪'}`
      return
    }
    // 不再把身份塞进 URL：同源 fetch 带 X-User / X-Admin-Token，拿到字节再交给 iframe
    const blob = await reportApi.fetchPdf(detail.value.versionId)
    releasePreview()
    previewUrl.value = URL.createObjectURL(blob)
    detailError.value = ''
    previewOpen.value = true
  } catch (e) {
    previewOpen.value = false
    detailError.value = `文件不可预览：${e?.message || '状态未知'}`
    detailDenied.value = isAccessDenied(e)
  } finally {
    fileBusy.value = ''
  }
}

async function download() {
  if (!detail.value) return
  fileBusy.value = 'download'
  try {
    const state = String(detail.value.fileStatus || '').toUpperCase()
    if (state !== 'READY') {
      detailError.value = `文件不可下载：${detail.value.fileReason || '文件未就绪'}`
      return
    }
    detailError.value = ''
    // 同样走鉴权字节请求再存盘：window.open 会丢掉请求头变成 401
    await reportApi.download(detail.value.versionId)
  } catch (e) {
    detailError.value = `下载失败：${e?.message || e}`
  } finally {
    fileBusy.value = ''
  }
}

// ---------------------------------------------------------------- 生成

const JOB_KEY = (type) => `eagle-report-job-${type}`

function onTypeChange() {
  lifeEpoch += 1
  stopPolling()
  loadReadiness()
  job.value = null
  genError.value = ''
  releasePreview()
  detail.value = null
  currentRecordId.value = null
  versions.value = []
  loadList()
  resumeSavedJob()
  // 类型跟着标签走：深链接里的类型也要同步掉，避免刷新后又跳回旧类型
  if (route.query.type) {
    router.replace({ path: '/reports', query: { ...route.query, type: reportType.value } })
  }
}

async function loadProducts() {
  try {
    const rows = await dimensionApi.products()
    products.value = Array.isArray(rows) ? rows.filter((p) => p?.sku) : []
  } catch (e) {
    products.value = []
  }
}

function openGenerate() {
  genError.value = ''
  // 不清 job：上次失败/等待中的任务要能在弹窗里继续看，并给「重试」入口
  genDate.value = genDate.value || yesterday()
  // 深链接带来的商品范围优先；否则沿用当前选中报告的范围，避免「看着 SKU 9601，生成的是全盘」
  if (route.query.sku) genSku.value = String(route.query.sku)
  else if (detail.value?.scopeDetail?.sku) genSku.value = String(detail.value.scopeDetail.sku)
  else genSku.value = 'ALL'
  genOpen.value = true
  loadReadiness()
}

async function loadReadiness() {
  if (reportType.value !== 'WEEKLY' || !genDate.value) {
    readiness.value = { ready: true, note: '', blocking: '', windowStart: '', coveredWindows: {} }
    return
  }
  const day = genDate.value
  try {
    const data = await reportV2Api.readiness({
      type: 'WEEKLY',
      date: day,
      ...(genSku.value !== 'ALL' ? { sku: genSku.value } : {}),
      ...(dataset.value?.datasetKey ? { scopeKey: dataset.value.datasetKey } : {})
    })
    // 快速改日期时旧预检回来不能覆盖新日期的结论
    if (day !== genDate.value) return
    readiness.value = {
      ready: !!data?.ready,
      // 后端 note 前面挂着「官方数据集未就绪（NOT_READY）：」，前面的码对用户没用，去掉
      note: String(data?.note || '').replace(/^[^：]{0,30}（[A-Z_]+）：/, ''),
      blocking: data?.blocking || '',
      windowStart: data?.windowStart || '',
      coveredWindows: data?.coveredWindows || {}
    }
  } catch (e) {
    if (day !== genDate.value) return
    readiness.value = { ready: false, note: '就绪预检失败：' + (e?.message || ''), blocking: '', windowStart: '', coveredWindows: {} }
  }
}

async function submitGenerate() {
  if (!genDate.value || genBusy.value || jobRunning.value) return
  if (reportType.value === 'DAILY') {
    const date = genDate.value
    // ② 冻结选中的单日与商品，由用户在统一 AI 助手确认发送。
    askStore.openWith('请按选定范围生成日报并保存。', {
      source: 'REPORT_CENTER',
      datasetKey: dataset.value?.datasetKey,
      sku: genSku.value === 'ALL' ? null : genSku.value,
      date,
      from: date,
      to: date,
      label: `${date} · 按需日报`
    })
    genOpen.value = false
    return
  }
  if (!readiness.value.ready) return
  genBusy.value = true
  genError.value = ''
  const type = reportType.value
  try {
    const view = await reportV2Api.submit({
      type,
      date: genDate.value,
      ...(genSku.value !== 'ALL' ? { sku: genSku.value } : {}),
      ...(dataset.value?.datasetKey ? { scopeKey: dataset.value.datasetKey } : {}),
      refresh: false
    })
    job.value = view
    localStorage.setItem(JOB_KEY(type), String(view.jobId))
    if (view.status === 'PUBLISHED') {
      await onPublished(view)
    } else if (view.status !== 'FAILED') {
      poll(view.jobId)
    }
  } catch (e) {
    genError.value = e?.message || '提交失败'
  } finally {
    genBusy.value = false
  }
}

function stopPolling() {
  if (pollTimer) {
    clearTimeout(pollTimer)
    pollTimer = null
  }
}

function poll(jobId, interval = 1500) {
  stopPolling()
  const my = lifeEpoch
  pollTimer = setTimeout(async () => {
    try {
      const view = await reportV2Api.job(jobId)
      if (my !== lifeEpoch) return
      job.value = view
      if (view.status === 'PUBLISHED') {
        await onPublished(view)
        return
      }
      if (view.status === 'FAILED') {
        localStorage.removeItem(JOB_KEY(view.type || reportType.value))
        return
      }
      // 等上游数据时没必要 1.5 秒一次
      poll(jobId, view.status === 'WAITING_DATA' ? 10000 : 1500)
    } catch (e) {
      genError.value = e?.message || '进度查询失败'
    }
  }, interval)
}

/** 发布后刷新列表并定位实际发布版本，不是只弹一句「成功」 */
function scopeSkuOf(scopeKey) {
  const key = String(scopeKey || '')
  const m = key.match(/\|sku:([^|]+)/)
  return m ? m[1] : ''
}

async function onPublished(view) {
  localStorage.removeItem(JOB_KEY(view?.type || reportType.value))
  genDate.value = view?.bizDate || genDate.value
  await loadList()
  // ProgressView 只有 versionId / bizDate / scopeKey，没有 recordId：
  // 先按版本对，再退回「同业务日 + 同范围」，否则发布成功也定位不到列表行
  const row =
    list.value.find((r) => view?.versionId && String(r.versionId) === String(view.versionId)) ||
    list.value.find(
      (r) => r.bizDate === view?.bizDate && String(r.scopeSku || '') === String(scopeSkuOf(view?.scopeKey))
    )
  if (row) {
    await selectRecord(row, view?.versionId)
    genOpen.value = false
    ElMessage.success(`已发布 ${modeLabel(view?.mode)} v${view?.versionNo}`)
  } else {
    // 列表里暂时找不到（权限或刷新延迟）：保留进度提示，不假装已定位
    genError.value = '报告已发布，但当前列表没有这份记录（可能无权限或列表未刷新）'
  }
}

/** 重进页面继续查已有任务：离开页面只停本地轮询，服务端任务照常跑 */
async function resumeSavedJob() {
  if (reportType.value !== 'WEEKLY') {
    job.value = null
    return
  }
  const saved = localStorage.getItem(JOB_KEY(reportType.value))
  if (!saved) return
  try {
    const view = await reportV2Api.job(saved)
    if (view.status === 'PUBLISHED') {
      localStorage.removeItem(JOB_KEY(reportType.value))
      job.value = view
      return
    }
    // 失败的任务留着：下次进来仍能看到「上次生成失败」并重试，而不是当作没发生过
    job.value = view
    if (view.status === 'FAILED') return
    poll(view.jobId)
  } catch (e) {
    localStorage.removeItem(JOB_KEY(reportType.value))
  }
}

async function retryGenerate() {
  if (reportType.value !== 'WEEKLY' || !job.value) return
  try {
    const view = await reportV2Api.retry(job.value.jobId)
    job.value = view
    localStorage.setItem(JOB_KEY(reportType.value), String(view.jobId))
    if (view.status === 'PUBLISHED') await onPublished(view)
    else poll(view.jobId)
  } catch (e) {
    genError.value = e?.message || '重试失败'
  }
}

async function openLinkedVersion(versionId) {
  if (!versionId) return
  // ① 先读授权后的版本，再定位报告记录。旧版本和不在首页的记录也可打开。
  genOpen.value = false
  currentRow.value = null
  currentRecordId.value = null
  currentVersionId.value = Number(versionId)
  versions.value = []
  await loadVersion(versionId)
  const selected = detail.value
  if (!selected?.recordId || String(route.query.versionId) !== String(versionId)) return
  if (['DAILY', 'WEEKLY'].includes(selected.reportType)) reportType.value = selected.reportType
  currentRecordId.value = selected.recordId
  await loadList()
  if (String(route.query.versionId) !== String(versionId)) return
  currentRow.value = list.value.find(row => String(row.recordId) === String(selected.recordId)) || null
  try {
    const rows = await reportApi.versions(selected.recordId)
    if (String(route.query.versionId) === String(versionId)) versions.value = rows
  } catch (error) {
    if (String(route.query.versionId) === String(versionId)) detailError.value = error.message || '版本列表加载失败'
  }
}

watch(() => route.query.versionId, openLinkedVersion)

/** 深链接：/reports?type=WEEKLY&date=2026-11-17&sku=9601 打开即预填，确认后提交 */
function applyDeepLink() {
  const q = route.query
  if (q.type && ['DAILY', 'WEEKLY'].includes(String(q.type).toUpperCase())) {
    reportType.value = String(q.type).toUpperCase()
  }
  if (q.date) genDate.value = String(q.date)
  if (q.sku) genSku.value = String(q.sku)
  return Boolean(q.date || q.sku || q.type)
}

/**
 * 站内跳转（研判中心 → 报告中心）只改 hash，不会重新挂载组件：
 * 只靠 onMounted 读 query 的话，第二次点「到报告中心生成」就没反应。
 */
watch(
  () => [route.query.type, route.query.date, route.query.sku],
  ([t, d, s]) => {
    if (!t && !d && !s) return
    const nextType = t ? String(t).toUpperCase() : ''
    if (nextType && nextType !== reportType.value && ['DAILY', 'WEEKLY'].includes(nextType)) {
      reportType.value = nextType
      loadList()
      resumeSavedJob()
    }
    if (d) genDate.value = String(d)
    if (s) genSku.value = String(s)
    if (!genOpen.value) {
      genOpen.value = true
      loadReadiness()
    }
  }
)

onMounted(async () => {
  if (route.query.versionId) {
    await Promise.all([openLinkedVersion(route.query.versionId), loadProducts()])
    return
  }
  const deep = applyDeepLink()
  await Promise.all([loadList(), loadProducts()])
  await resumeSavedJob()
  if (deep) {
    genOpen.value = true
    await loadReadiness()
  }
})

onBeforeUnmount(() => {
  // 离开页面停本地轮询；任务状态在服务端，回来用 resumeSavedJob 继续查
  epoch += 1
  lifeEpoch += 1
  stopPolling()
  if (controller) controller.abort()
  controller = null
  releasePreview()
})
</script>

<style scoped>
.report-toolbar {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 12px;
}
.report-toolbar__job {
  margin-left: 4px;
}
.report-toolbar__gen {
  margin-left: auto;
}
.report-layout {
  display: grid;
  grid-template-columns: minmax(0, 460px) minmax(0, 1fr);
  gap: 14px;
  align-items: start;
}
@media (max-width: 1200px) {
  .report-layout {
    grid-template-columns: 1fr;
  }
}
.report-list {
  max-height: calc(100vh - 200px);
  overflow: auto;
}
.report-detail__actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.report-detail__body {
  max-height: calc(100vh - 200px);
  overflow: auto;
}
.report-meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
  margin-bottom: 12px;
}
.report-meta__title {
  font-size: 15px;
  font-weight: 600;
}
.file-alert {
  margin-bottom: 12px;
}
.validation-errors {
  background: #fff7ed;
  border: 1px solid #fed7aa;
  border-radius: 8px;
  padding: 10px 14px;
  margin-bottom: 12px;
  font-size: 13px;
  color: #b45309;
}
.validation-errors__title {
  font-weight: 600;
  margin-bottom: 4px;
}
.validation-errors ul {
  margin: 0;
  padding-left: 18px;
  line-height: 1.7;
}
.metric-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(130px, 1fr));
  gap: 10px;
  margin-bottom: 10px;
}
.metric {
  border: 1px solid var(--eagle-border, #e5e7eb);
  border-radius: 8px;
  padding: 10px 12px;
  background: #fafbfd;
}
.metric__label {
  font-size: 12px;
  color: #6b7280;
}
.metric__value {
  font-size: 20px;
  font-weight: 600;
  line-height: 1.4;
  color: #111827;
}
.metric__note {
  font-size: 11px;
  color: #9ca3af;
  line-height: 1.5;
}
.muted-line {
  color: #6b7280;
  font-size: 12px;
}
.report-body__h {
  font-size: 14px;
  margin: 18px 0 8px;
  color: #1f2937;
}
.report-body__h:first-child {
  margin-top: 0;
}
.report-body__sub {
  font-size: 13px;
  font-weight: 600;
  color: #374151;
  margin: 10px 0 4px;
}
.report-body__p {
  margin: 0 0 8px;
  line-height: 1.9;
  color: #374151;
  white-space: pre-wrap;
}
.report-body__ul {
  margin: 0 0 8px;
  padding-left: 20px;
  line-height: 1.9;
  color: #374151;
}
.trend-table {
  margin-bottom: 10px;
}
.risk-list {
  margin-top: 4px;
}
.report-risk {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  padding: 8px 0;
  border-bottom: 1px dashed var(--eagle-border);
  font-size: 13px;
  color: #4b5563;
}
.evidence {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 8px;
  padding: 6px 0;
  border-bottom: 1px dashed var(--eagle-border);
  font-size: 13px;
  color: #374151;
}
.evidence__id {
  color: #9ca3af;
  font-size: 12px;
}
.evidence__text {
  flex: 1;
  min-width: 200px;
}
.raw-json {
  max-height: 320px;
  overflow: auto;
  background: #f7f9fc;
  border-radius: 6px;
  padding: 10px;
  font-size: 12px;
  line-height: 1.6;
}
.gen-alert {
  margin-top: 8px;
}
.gen-hint {
  margin: 8px 0 0;
  font-size: 12px;
  color: #6b7280;
}
.gen-job {
  margin-top: 10px;
  padding: 10px 12px;
  border: 1px solid var(--eagle-border, #e5e7eb);
  border-radius: 8px;
  background: #fafbfd;
}
.gen-job__head {
  display: flex;
  align-items: center;
  gap: 8px;
}
.gen-job__line {
  margin: 6px 0 0;
  font-size: 12px;
  color: #4b5563;
  line-height: 1.6;
}
.gen-job__line--error {
  color: #b91c1c;
}
.preview-frame {
  width: 100%;
  height: 72vh;
  border: 1px solid var(--eagle-border);
  border-radius: 8px;
}
.muted {
  color: #8a93a3;
  font-size: 12px;
}
</style>
