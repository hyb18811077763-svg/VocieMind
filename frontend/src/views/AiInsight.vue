<template>
  <div>
    <div class="page-note ai-note">
      模拟数据 / AI 生成，不代表真实消费者调查或功效结论。
    </div>

    <!-- 研判中心主路径：页头（日期 / 历史 / 生成）→ 当日总揽 → 完整排行 → 选中详情 → 预置问题 -->
    <div class="ai-toolbar">
      <el-radio-group v-model="reportType" size="small" @change="onTypeChange">
        <el-radio-button label="DAILY">日报</el-radio-button>
        <el-radio-button label="WEEKLY">周报</el-radio-button>
      </el-radio-group>
      <el-date-picker
        v-model="date"
        type="date"
        size="small"
        value-format="YYYY-MM-DD"
        placeholder="报告日期"
        :disabled-date="outOfRange"
        style="width: 150px"
        @change="onDateChange"
      />
      <span v-if="historyRecords.length" class="hist">
        已生成{{ reportTypeLabel }}（按报告记录选，记录下再切版本）：
        <el-tooltip v-for="r in historyRecords" :key="r.recordId" :content="recordTip(r)" placement="bottom">
          <el-button
            link
            size="small"
            :type="r.recordId === currentRecordId ? 'primary' : 'default'"
            :class="{ 'is-active': r.recordId === currentRecordId }"
            @click="pickRecord(r)"
          >{{ r.bizDate }}<span v-if="r.scopeSku" class="hist__scope"> · {{ r.scopeSku }}</span></el-button>
        </el-tooltip>
      </span>
      <template v-if="v2Enabled">
        <!-- 生成主入口已搬到报告中心：这里带类型/日期/商品跳过去预填，不在两处各建一份任务 -->
        <el-button size="small" type="primary" @click="goReportCenter">
          到报告中心{{ report ? '重新生成' : '生成' }}{{ reportTypeLabel }}
        </el-button>
      </template>
    </div>
    <!-- 周报缺日：必须写在页面上，不能只藏在按钮 tooltip 里 -->
    <el-alert v-if="reportType === 'WEEKLY' && v2Enabled && !weeklyReadiness.ready"
              class="weekly-gap" type="warning" :closable="false" show-icon
              :title="weeklyReadiness.note || '周报需要周一至周日七个完整业务日'"
              :description="weeklyGapText" />
    <p class="muted ai-hint">
      选择历史日期可查看已发布日报和版本。
      排行与数字全部来自统计接口，模型只写说明。
    </p>

    <div v-if="v2Analysis" class="v2-panel">
      <div class="v2-panel__head">
        <b>V2 解读</b>
        <el-tag size="small" :type="v2Analysis.mode === 'FULL' ? 'success' : 'warning'" effect="plain">
          {{ v2Analysis.mode === 'FULL' ? '完整版' : '基础版（解读未通过校验）' }}
        </el-tag>
        <span class="muted">
          快照 {{ (v2Analysis.snapshotId || '').slice(0, 8) }} · 版本 v{{ v2Analysis.versionNo }}
          <span v-if="currentRecordId" class="muted">· 记录 {{ currentRecordId }}</span>
          <span v-if="v2VersionId" class="muted">· 版本 ID {{ v2VersionId }}</span>
        </span>
        <el-select
          v-if="v2Versions.length > 1"
          v-model="v2VersionId"
          size="small"
          style="width: 190px"
          @change="loadV2Version"
        >
          <el-option
            v-for="v in v2Versions"
            :key="v.versionId"
            :label="`v${v.versionNo} · ${v.mode} · ${fmtTime(v.publishedAt)}`"
            :value="v.versionId"
          />
        </el-select>
      </div>
      <p v-if="v2Analysis.mode !== 'FULL' && v2Analysis.degradedReason" class="v2-panel__degraded">
        降级原因：{{ v2Analysis.degradedReason }}
      </p>
      <p v-if="v2Analysis.summary" class="v2-panel__summary">{{ v2Analysis.summary }}</p>
      <p v-if="v2Analysis.trend" class="v2-panel__trend">{{ v2Analysis.trend }}</p>
      <div v-if="v2Analysis.risks && v2Analysis.risks.length" class="v2-risks">
        <div v-for="(r, i) in v2Analysis.risks" :key="i" class="v2-risk">
          <el-tag
            size="small"
            :type="r.severity === 'high' ? 'danger' : r.severity === 'low' ? 'info' : 'warning'"
            effect="plain"
          >{{ r.severity }}</el-tag>
          <b>{{ r.title }}</b>
          <span>{{ r.detail }}</span>
        </div>
      </div>
      <div v-if="v2Suggestions.length" class="v2-suggest">
        <span class="muted">建议：</span>{{ v2Suggestions.join('；') }}
      </div>
      <div v-if="v2Analysis.validationErrors && v2Analysis.validationErrors.length" class="v2-errors">
        <span class="muted">校验未通过项：</span>{{ v2Analysis.validationErrors.join('，') }}
      </div>
    </div>

    <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" style="margin-bottom: 12px" />
    <el-alert
      v-if="locateMiss"
      :title="`未找到对应舆情（${locateMiss}），已停留在总揽顶部。`"
      type="warning"
      show-icon
      :closable="false"
      style="margin-bottom: 12px"
    />

    <div v-loading="loading || rankingLoading" class="ai-body">
      <!-- 1. 当日总揽：指标只出现一次 -->
      <div class="ai-headline">
        <h2>{{ heading }}</h2>
        <div class="ai-headline__tags">
          <el-tag v-if="report" type="info" effect="plain" size="small">{{ report.cached ? '已缓存' : '新生成' }}</el-tag>
          <el-tag v-else effect="plain" size="small">尚未生成日报</el-tag>
          <el-tag v-if="report?.status === 'MODEL_UNAVAILABLE'" type="danger" effect="plain" size="small">模型不可用，仅展示接口数字</el-tag>
          <el-tag v-else-if="report?.corrected" type="warning" effect="plain" size="small">说明文字已按统计结果校正</el-tag>
        </div>
        <span v-if="report?.generatedAt" class="muted ai-headline__time">生成于 {{ fmtTime(report.generatedAt) }}</span>
      </div>

      <div class="metric-strip">
        <div class="metric-strip__item">
          <span>评论量</span>
          <b>{{ fmtInt(overview.totalComments) }}</b>
          <em>{{ prevText('totalComments', 'int') }}</em>
        </div>
        <div class="metric-strip__item">
          <span>情感指数 PSI</span>
          <b>{{ fmtNum(overview.psi) }}</b>
          <em>{{ prevText('psi', 'num') }}</em>
        </div>
        <div class="metric-strip__item">
          <span>好评率</span>
          <b>{{ fmtRate(overview.goodRate) }}</b>
          <em>{{ prevText('goodRate', 'rate') }}</em>
        </div>
        <div class="metric-strip__item">
          <span>差评率</span>
          <b>{{ fmtRate(overview.badRate) }}</b>
          <em>{{ prevText('badRate', 'rate') }}</em>
        </div>
        <div class="metric-strip__note">{{ prevLabel }}</div>
      </div>

      <section class="summary">
        <h3>总揽说明</h3>
        <p v-if="aiSummary">{{ aiSummary }}</p>
        <div v-else class="summary__empty">
          该日尚未生成日报，以下是统计接口给出的当日排行；需要一段 AI 总揽说明时，点上方「生成日报」。
        </div>
      </section>

      <!-- 2. 当日舆情排行：顺序与首页前三同一接口 -->
      <section class="rank">
        <div class="rank__head">
          <h3>当日舆情排行</h3>
          <span class="muted">按差评率降序、差评量破并列；与首页前三条同源，前端不重排。</span>
        </div>

        <el-table
          :data="rankingItems"
          size="small"
          stripe
          highlight-current-row
          :row-class-name="rankRowClass"
          :row-key="itemKey"
          empty-text="当日没有可排行的舆情"
          @row-click="selectRow"
        >
          <el-table-column label="名次" width="64" align="center">
            <template #default="{ row }">
              <span class="rank__no" :class="{ 'is-high': row.severity === 'HIGH' }">{{ row.rank }}</span>
            </template>
          </el-table-column>
          <el-table-column label="商品" min-width="200">
            <template #default="{ row }">
              <span class="rank__sku">{{ row.sku }}</span>
              <el-tag v-if="isLocated(row)" type="primary" effect="plain" size="small" class="rank__locate">
                从看板进入 · 已定位此舆情
              </el-tag>
              <el-tag v-if="row.sampleOk === false" type="warning" effect="plain" size="small" class="rank__locate">
                样本不足 {{ row.total }} 条
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="主要差评点" min-width="150">
            <template #default="{ row }">
              <el-tag v-if="row.dispersed" size="small" type="info" effect="plain">差评点分散</el-tag>
              <span v-else-if="!issues(row).length" class="muted">—</span>
              <el-tag v-for="i in issues(row)" :key="i.tagName" size="small" type="info" effect="plain" class="rank__issue">
                {{ i.tagName }} {{ fmtInt(i.negativeCount) }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="评论量" width="86" align="right">
            <template #default="{ row }">{{ fmtInt(row.total) }}</template>
          </el-table-column>
          <el-table-column label="差评率" width="94" align="right">
            <template #default="{ row }">{{ fmtRate(row.badRate) }}</template>
          </el-table-column>
          <el-table-column label="差评量" width="86" align="right">
            <template #default="{ row }">{{ fmtInt(row.badCount) }}</template>
          </el-table-column>
          <el-table-column label="级别" width="80">
            <template #default="{ row }">
              <el-tag size="small" :type="severityType(row.severity)" :effect="row.severity === 'HIGH' ? 'dark' : 'plain'">
                {{ row.severityLabel }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="相关预警" width="96">
            <template #default="{ row }">
              <span v-if="!row.alertStatus" class="muted">—</span>
              <el-tag v-else size="small" :type="row.alertStatus === 'RESOLVED' ? 'success' : 'warning'" effect="plain">
                {{ statusLabel(row.alertStatus) }}
              </el-tag>
            </template>
          </el-table-column>
        </el-table>

      </section>

      <!-- 3. 选中项详情：点行或从首页定位后自动展开 -->
      <section v-if="selected" class="detail">
        <div class="detail__head">
          <h3>
            第 {{ selected.rank }} 名 · {{ selected.sku }}
            <el-tag size="small" :type="severityType(selected.severity)" :effect="selected.severity === 'HIGH' ? 'dark' : 'plain'">
              {{ selected.severityLabel }}
            </el-tag>
          </h3>
          <el-button link size="small" @click="clearSelection">收起</el-button>
        </div>

        <div class="detail__facts">
          <span>评论量 <b>{{ fmtInt(selected.total) }}</b></span>
          <span>差评量 <b>{{ fmtInt(selected.badCount) }}</b></span>
          <span>差评率 <b>{{ fmtRate(selected.badRate) }}</b></span>
          <span>PSI <b>{{ fmtNum(selected.psi) }}</b></span>
          <span>样本 <b>{{ selected.sampleOk ? '达标' : '不足 20 条' }}</b></span>
          <span v-if="selected.alertStatus">预警 <b>{{ statusLabel(selected.alertStatus) }}</b></span>
        </div>

        <div class="detail__block">
          <span class="detail__label">主要差评点</span>
          <el-tag v-if="selected.dispersed" size="small" type="info" effect="plain">差评点分散，不宜单点归因</el-tag>
          <span v-else-if="!issues(selected).length" class="muted">当日没有可用的负向标签，不编标签。</span>
          <el-tag v-for="i in issues(selected)" :key="i.tagName" size="small" type="info" effect="plain" class="rank__issue">
            {{ i.tagName }} · {{ fmtInt(i.negativeCount) }} 条
          </el-tag>
        </div>

        <div class="detail__block detail__ai">
          <span class="detail__label">AI 说明</span>
          <p v-if="itemAnswer">{{ itemAnswer }}</p>
          <p v-else-if="selected.rank === 1 && report?.insights?.priority?.body" class="detail__text">
            {{ lead(report.insights.priority.body, report.insights.priority.title) }}
          </p>
          <p v-else class="muted">
            点下方「继续追问」，由 AI 分析师基于该商品当日数据解释；进入页面不会自动打模型。
          </p>
        </div>

        <div class="grid grid-2" style="margin-top: 12px">
          <ChartPanel title="对应原话">
            <div v-if="!selectedQuotes.length" class="muted">
              {{ report ? '该商品当日没有可用原话。' : '该日尚未生成日报，原话随日报生成。' }}
            </div>
            <div v-for="q in selectedQuotes" :key="q.id" class="quote-item">
              <div class="quote-item__head">
                <span class="quote-item__id">#{{ q.id }}</span>
                <el-tag size="small" :type="q.sentimentLabel === '差评' ? 'danger' : q.sentimentLabel === '好评' ? 'success' : 'info'" effect="plain">
                  {{ q.sentimentLabel || '—' }}
                </el-tag>
              </div>
              <div class="quote-item__content">{{ q.content }}</div>
            </div>
            <div class="chart-note">评论 ID 可在「评论搜索」回查，均来自同一日期窗口。</div>
          </ChartPanel>

          <ChartPanel title="相关预警">
            <el-table :data="selectedAlerts" size="small" stripe empty-text="该商品当日无预警记录">
              <el-table-column prop="metricName" label="指标" min-width="110" />
              <el-table-column label="值 / 阈值" width="120" align="right">
                <template #default="{ row }">{{ fmtNum(row.metricValue) }} / {{ fmtNum(row.threshold) }}</template>
              </el-table-column>
              <el-table-column label="状态" width="90">
                <template #default="{ row }">
                  <el-tag size="small" :type="row.status === 'RESOLVED' ? 'success' : 'warning'" effect="plain">
                    {{ statusLabel(row.status) }}
                  </el-tag>
                </template>
              </el-table-column>
            </el-table>
            <div class="chart-note">状态为接口原值；「已解决」表示该条预警已处理，不是待办。</div>
          </ChartPanel>
        </div>

        <div class="detail__ops">
          <el-button type="primary" plain size="small" :loading="nlLoading" @click="askItem">继续追问</el-button>
          <el-button size="small" @click="gotoSku">查看该商品差评</el-button>
          <el-button size="small" @click="$router.push('/warning')">打开预警中心</el-button>
        </div>
      </section>

      <!-- 4. 预置问题：紧贴回答区，默认展开第一道有缓存的题 -->
      <section ref="askRef" class="ask">
        <div class="ask__head">
          <h3>针对这份日报继续问</h3>
          <span class="muted">点问题会打开 AI 分析师并带上当前商品、数据集和日期，回答只有一条链路。</span>
        </div>
        <div class="ask__presets">
          <button
            v-for="p in PRESETS"
            :key="p.id"
            type="button"
            class="ask__preset"
            @click="askPreset(p)"
          >{{ p.text }}</button>
        </div>

        <div class="ask__panel">
          <div class="ask__empty">
            提问统一在右下角「AI 分析师」里完成：面板会带上面板日期、当前商品与数据集，
            回答里能看到实际统计窗口和数据源。这里不再单独生成第二份答案。
          </div>
        </div>
      </section>

      <details v-if="report?.sources?.length" class="ai-sources">
        <summary>取数来源（收起）</summary>
        <div v-for="(s, i) in report.sources" :key="i" class="ai-source-item">
          <code>{{ s.api }}</code>
          <span>{{ queryText(s.query) }}</span>
        </div>
      </details>
    </div>
  </div>
</template>

<script setup>
import { computed, inject, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import ChartPanel from '@/components/ChartPanel.vue'
import { aiApi, dashboardApi, reportV2Api } from '@/api'
import { statusLabel } from '@/utils/display.mjs'
import { useAskStore } from '@/composables/useAskStore'

// 全站唯一问答入口：研判中心的追问与预置问题都开同一个浮窗，不另起一条链路
const askStore = useAskStore()

/** 预置问题：文案以后端为准，页面只引用 id 与原文。 */
const PRESETS = [
  { id: 'Q1', text: '哪个商品最该优先处理' },
  { id: 'Q2', text: '保湿差评在抱怨什么' },
  { id: 'Q3', text: '11-12 预警该怎么跟' },
  { id: 'Q4', text: '口红差评主要在抱怨什么' }
]

const route = useRoute()
const router = useRouter()
const dataset = inject('dataset', ref(null))

const date = ref('')
const report = ref(null)
const ranking = ref(null)
const loading = ref(false)
const rankingLoading = ref(false)
const error = ref('')
const dates = ref([])
/** 当前报告类型：生成、重新生成、就绪预检、历史与回看都用它，不再固定 DAILY。 */
const reportType = ref(route.query.rtype === 'WEEKLY' ? 'WEEKLY' : 'DAILY')
const reportTypeLabel = computed(() => (reportType.value === 'WEEKLY' ? '周报' : '日报'))

/**
 * 生成入口在报告中心：把当前类型/日期/商品范围带过去预填。
 * 不能只跳 /reports 了事——研判时看的通常是某个单品某一天，跳过去还得再选一遍，等于白跳。
 */
function goReportCenter() {
  const query = { type: reportType.value }
  if (date.value) query.date = date.value
  if (currentRecordSku.value) query.sku = String(currentRecordSku.value)
  router.push({ path: '/reports', query })
}
/** 历史以 recordId 为键：同一天可能有全盘和单商品两份，不能只按日期选。 */
const historyRecords = ref([])
const currentRecordId = ref(null)
const currentRecordSku = ref(null)
const recordTip = (r) => `${r.bizDate} · ${r.reportType === 'WEEKLY' ? '周报' : '日报'} · ${r.scopeSku ? `商品 ${r.scopeSku}` : '全盘'} · 报告记录 #${r.recordId}`
const briefKey = ref('')
const rankingKey = ref('')
const locateMiss = ref('')

const selectedId = ref('')
const locatedId = ref('')
const itemAnswer = ref('')
const askRef = ref(null)

const qaId = ref('')
const qa = ref(null)
const qaLoading = ref(false)
const nlLoading = ref(false)

const rankingItems = computed(() => ranking.value?.items || [])
/** 总揽指标优先用当日统计（日报未生成也有数字）；日报生成后两者口径一致。 */
const overview = computed(() => {
  if (ranking.value?.overview) return ranking.value.overview
  return report.value?.metrics || {}
})
const heading = computed(() => {
  if (!date.value) return '当日总揽'
  return `${date.value} 当日总揽`
})
const aiSummary = computed(() => {
  const r = report.value
  if (!r) return ''
  const c = r.insights?.change?.body || ''
  const p = r.insights?.priority?.body || ''
  return firstSentence(r.headline || c || p, 140)
})
const selected = computed(() => rankingItems.value.find((i) => itemKey(i) === selectedId.value) || null)
const selectedQuotes = computed(() => {
  const sku = selected.value?.sku
  if (!sku) return []
  return (report.value?.quotes || []).filter((q) => q.productTitle === sku)
})
const selectedAlerts = computed(() => {
  const sku = selected.value?.sku
  if (!sku) return []
  return (report.value?.alerts || []).filter((a) => a.targetName === sku)
})

const prevLabel = computed(() => {
  if (!report.value) return '尚未生成日报，暂无对比期数字'
  const c = report.value.comparison
  if (!c) return ''
  return c.available && c.previousDate ? `对比期：${c.previousDate}` : '数据集内没有可用的对比期'
})

// 旧字段（goodCount/midCount/badCount）继续展示：后端已让它们与 POSITIVE/NEUTRAL/NEGATIVE 同源同值；
// 新增 unconfirmedCount，把「未确认」从「中评」里拆出来单列
const QA_METRIC_KEYS = ['totalComments', 'goodCount', 'midCount', 'badCount', 'unconfirmedCount', 'badRate', 'goodRate', 'psi', 'threshold', 'negativeCount']
const qaMetrics = computed(() => {
  const m = qa.value?.metrics
  if (!m || typeof m !== 'object') return []
  // 只展示有中文标签的已知指标，避免把内部字段名（如 priorityTotalComments）直接铺到页面上
  return QA_METRIC_KEYS.filter((key) => m[key] !== null && m[key] !== undefined && m[key] !== '')
    .map((key) => {
      const raw = m[key]
      const n = Number(raw)
      let value
      if (raw === 'unknown') value = '—' // 契约算不出来时后端写 unknown，不能显示成 0
      else if (/Rate$/.test(key)) value = fmtRate(raw)
      else if (Number.isFinite(n)) value = Number.isInteger(n) ? fmtInt(n) : fmtNum(n)
      else value = String(raw)
      return { key, label: metricLabel(key), value }
    })
})

function firstSentence(text, max = 120) {
  const raw = String(text || '').trim()
  if (!raw) return ''
  const idx = raw.search(/[。！？]/)
  const s = idx >= 0 ? raw.slice(0, idx + 1) : raw
  return s.length > max ? `${s.slice(0, max)}…` : s
}
function lead(body, title) {
  if (!body) return ''
  let t = String(body).trim()
  if (title && t.startsWith(String(title))) t = t.slice(String(title).length)
  return t.replace(/^[：:，,、。.\s]+/, '')
}
function metricLabel(key) {
  return {
    totalComments: '评论量',
    goodCount: '好评',
    midCount: '中评',
    badCount: '差评',
    unconfirmedCount: '未确认情感',
    badRate: '差评率',
    goodRate: '好评率',
    psi: 'PSI',
    threshold: '阈值',
    negativeCount: '负向条数'
  }[key] || key
}
function fmtRate(v) {
  if (v === null || v === undefined || v === '') return '—'
  const n = Number(v)
  if (!Number.isFinite(n)) return '—'
  const p = Math.abs(n) <= 1 && n !== 0 ? n * 100 : n
  return `${p.toFixed(2)}%`
}
function fmtNum(v) {
  if (v === null || v === undefined || v === '') return '—'
  const n = Number(v)
  if (!Number.isFinite(n)) return '—'
  return n.toFixed(2)
}
function fmtInt(v) {
  if (v === null || v === undefined || v === '') return '—'
  return Number(v).toLocaleString()
}
function fmtTime(v) {
  if (!v) return ''
  return String(v).replace('T', ' ').slice(0, 19)
}
function prevText(key, type) {
  const prev = report.value?.comparison?.previous
  if (!prev) return '对比期无数据'
  const v = prev[key]
  if (v === null || v === undefined) return '对比期无数据'
  const text = type === 'rate' ? fmtRate(v) : type === 'int' ? fmtInt(v) : fmtNum(v)
  return `对比期 ${text}`
}
function queryText(q) {
  if (!q) return ''
  return Object.entries(q).map(([k, v]) => `${k}=${v}`).join('&')
}
function severityType(s) {
  return s === 'HIGH' ? 'danger' : s === 'WATCH' ? 'warning' : 'info'
}
function issues(row) {
  return row?.topIssues || []
}
/** item 用 productId，缺失时退回 sku；参数名固定 item。 */
function itemKey(row) {
  return row?.productId != null ? String(row.productId) : String(row?.sku || '')
}
function isLocated(row) {
  return locatedId.value && itemKey(row) === locatedId.value
}

function rankRowClass({ row }) {
  const classes = ['rank-row']
  if (row.severity === 'HIGH') classes.push('rank-row--high')
  if (itemKey(row) === selectedId.value) classes.push('rank-row--focus')
  return classes.join(' ')
}

function selectRow(row) {
  selectedId.value = itemKey(row)
  itemAnswer.value = ''
  // 保持 URL 可回放：点行同样写 item，刷新后还能定位
  router.replace({ path: '/ai', query: { ...route.query, date: date.value, item: selectedId.value } })
  scrollToSelected()
}

function clearSelection() {
  selectedId.value = ''
  itemAnswer.value = ''
  const q = { ...route.query }
  delete q.item
  router.replace({ path: '/ai', query: q })
}

function scrollToSelected() {
  nextTick(() => {
    const el = document.querySelector('.rank-row--focus')
    if (el) el.scrollIntoView({ block: 'center', behavior: 'smooth' })
  })
}

function outOfRange(d) {
  const start = dataset.value?.startDate
  const end = dataset.value?.endDate
  if (!start || !end) return false
  const s = new Date(`${start}T00:00:00`)
  const e = new Date(`${end}T00:00:00`)
  return d < s || d > e
}

/** 历史：按当前报告类型取已发布记录，保留 recordId 与商品范围（同一天可能两份）。 */
async function loadDates() {
  try {
    const records = await reportV2Api.records({ type: reportType.value })
    historyRecords.value = (records || []).filter((r) => r.recordId)
    dates.value = [...new Set(historyRecords.value.map((r) => r.bizDate).filter(Boolean))]
  } catch (e) {
    historyRecords.value = []
    dates.value = []
  }
}

/** 切换日报/周报：清空当前报告状态，按新类型重取历史、已发布版本与就绪预检。 */
async function onTypeChange() {
  resetV2()
  report.value = null
  currentRecordId.value = null
  currentRecordSku.value = null
  await loadDates()
  await loadCached()
  await loadWeeklyReadiness()
}

/** 按报告记录打开：同一天的全盘与单商品日报不会互换。 */
async function pickRecord(record) {
  if (!record) return
  reportEpoch += 1
  error.value = ''
  if (record.bizDate && record.bizDate !== date.value) date.value = record.bizDate
  const epoch = reportEpoch
  loading.value = true
  try {
    const detail = await reportV2Api.record(record.recordId)
    if (epoch !== reportEpoch) return
    currentRecordId.value = record.recordId
    currentRecordSku.value = detail?.scopeDetail?.sku || record.scopeSku || null
    report.value = null
    if (detail) {
      applyReportVersion(detail)
      await loadReportVersions(record.recordId, epoch)
    }
  } catch (e) {
    if (epoch === reportEpoch) error.value = e.message || '读取报告记录失败。'
  } finally {
    if (epoch === reportEpoch) loading.value = false
  }
  if (epoch === reportEpoch) loadRanking()
}

// ---------------------------------------------------------------- 日报 V2
// 提交后只拿 jobId，轮询到终态；发布后按版本读取完整报告，版本可切换。
const v2Enabled = ref(false)
const v2Analysis = ref(null)
const v2Versions = ref([])
const v2VersionId = ref(null)
let reportEpoch = 0
const v2Suggestions = computed(() =>
  (v2Analysis.value?.suggestions || []).map((item) => String(item).replace(/[。；;]$/, ''))
)

/** 周报就绪预检：与任务执行同一个判定，页面不猜。 */
const weeklyReadiness = ref({ ready: false, note: '', blocking: '', windowStart: '', windowEndExclusive: '', coveredWindows: {} })
// 缺哪几天：把预检里的 MISSING / FAILED 日直接列出来，等待原因和缺日一起出现在页面上
const weeklyGapText = computed(() => {
  const days = Object.entries(weeklyReadiness.value.coveredWindows || {})
    .filter(([k, v]) => k.startsWith('day:') && v !== 'COVERED')
    .map(([k, v]) => `${k.slice(4)}（${v === 'MISSING' ? '缺数据' : v}）`)
  return days.length ? '缺失日：' + days.join('、') : ''
})
const weeklyTip = computed(() => weeklyReadiness.value.note
  ? `周报暂不可用：${weeklyReadiness.value.note}`
  : '周报需要整周数据齐备后才可生成')

async function loadWeeklyReadiness() {
  if (!v2Enabled.value || !date.value) return
  const epoch = reportEpoch
  const day = date.value
  try {
    const data = await reportV2Api.readiness({ type: 'WEEKLY', date: day })
    // 快速切日期时旧预检回来不能覆盖当前日期的结论
    if (epoch !== reportEpoch || day !== date.value) return
    weeklyReadiness.value = {
      ready: !!data?.ready,
      note: data?.note || '',
      blocking: data?.blocking || '',
      windowStart: data?.windowStart || '',
      windowEndExclusive: data?.windowEndExclusive || '',
      coveredWindows: data?.coveredWindows || {}
    }
  } catch (e) {
    if (epoch !== reportEpoch || day !== date.value) return
    weeklyReadiness.value = { ready: false, note: '就绪预检失败：' + (e.message || ''), blocking: '', windowStart: '', windowEndExclusive: '' }
  }
}

async function loadV2Config() {
  try {
    const config = await reportV2Api.config()
    v2Enabled.value = !!config?.enabled
  } catch (e) {
    v2Enabled.value = false
  }
  await loadWeeklyReadiness()
}

function resetV2() {
  reportEpoch += 1
  currentRecordId.value = null
  currentRecordSku.value = null
  v2Analysis.value = null
  v2Versions.value = []
  v2VersionId.value = null
}

async function loadReportVersions(recordId, epoch) {
  if (!recordId) return
  const versions = await reportV2Api.recordVersions(recordId).catch(() => [])
  if (epoch === reportEpoch) v2Versions.value = versions
}

async function loadV2Version(versionId) {
  if (!versionId) return
  const epoch = reportEpoch
  try {
    const detail = await reportV2Api.version(versionId)
    if (epoch !== reportEpoch) return
    applyReportVersion(detail)
    return detail
  } catch (e) {
    if (epoch === reportEpoch) error.value = e.message || '读取日报版本失败。'
  }
}

function applyReportVersion(detail) {
  const payload = detail.report || {}
  report.value = payload.report || null
  const analysis = payload.analysis || {}
  v2Analysis.value = {
    summary: analysis.summary || '',
    trend: analysis.trend || '',
    risks: analysis.risks || [],
    suggestions: analysis.suggestions || [],
    evidenceIds: analysis.evidenceIds || [],
    mode: payload.mode || detail.mode,
    snapshotId: payload.snapshotId || detail.snapshotId,
    versionNo: detail.versionNo,
    validationErrors: payload.validation?.errors || [],
    dataNote: payload.dataNote || '',
    // 降级原因来自版本快照；生成任务已经搬到报告中心，研判页不再持有 job
    degradedReason: payload.degradedReason || ''
  }
  v2VersionId.value = detail.versionId
}

watch(date, resetV2, { flush: 'sync' })
onBeforeUnmount(resetV2)

/** 当日排行：只读统计，日报未生成也能看。 */
async function loadRanking() {
  if (!date.value) return
  const key = `RANK|${date.value}`
  if (rankingKey.value === key) return
  rankingKey.value = key
  rankingLoading.value = true
  try {
    ranking.value = await dashboardApi.opinionRanking({ date: date.value })
  } catch (e) {
    ranking.value = null
    rankingKey.value = ''
  } finally {
    rankingLoading.value = false
  }
  applyItemFromRoute()
}

/** 读取当前日期的已发布版本。 */
async function loadCached() {
  if (!date.value) return
  const day = date.value
  if (briefKey.value === day) return
  briefKey.value = day
  const epoch = reportEpoch
  loading.value = true
  error.value = ''
  try {
    const detail = await reportV2Api.records({ type: reportType.value, date: day })
    if (epoch !== reportEpoch) return
    report.value = null
    if (detail) {
      applyReportVersion(detail)
      currentRecordId.value = detail.recordId || null
      currentRecordSku.value = detail.scopeDetail?.sku || null
      await loadReportVersions(detail.recordId, epoch)
    }
  } catch (e) {
    if (epoch !== reportEpoch) return
    report.value = null
    briefKey.value = ''
    error.value = e.message || '读取已发布日报失败。'
  } finally {
    if (epoch === reportEpoch) loading.value = false
  }
  if (epoch === reportEpoch) await defaultQa()
}

function resetTransient() {
  qa.value = null
  qaId.value = ''
  itemAnswer.value = ''
  nlAnswerClear()
  briefKey.value = ''
  rankingKey.value = ''
  selectedId.value = ''
  locatedId.value = ''
  locateMiss.value = ''
}
function nlAnswerClear() {
  itemAnswer.value = ''
}

function pickDate(d) {
  const record = historyRecords.value.find((r) => r.bizDate === d)
  if (record) return pickRecord(record)
  if (d === date.value) return
  date.value = d
  report.value = null
  resetTransient()
  loadRanking()
  loadCached()
}

function onDateChange() {
  report.value = null
  currentRecordId.value = null
  currentRecordSku.value = null
  resetTransient()
  loadRanking()
  loadCached()
  loadWeeklyReadiness()
}

/** 预置问题：先 GET 缓存，没有才 POST 生成；Q3 的日期由后端固定。 */
async function chooseQa(id, { silent = false } = {}) {
  if (!id || !date.value) return
  qaId.value = id
  qaLoading.value = true
  try {
    let data = await aiApi.getQa({ questionId: id, date: date.value })
    if (!data && !silent) {
      data = await aiApi.ask({ questionId: id, date: date.value })
      await loadDates()
    }
    qa.value = data
  } catch (e) {
    qa.value = null
    error.value = e.message || '读取问答缓存失败。'
  } finally {
    qaLoading.value = false
  }
}

/**
 * 进入页面默认展开一道已有缓存的题：优先第一题，Q1 未生成则按 Q2→Q4 找第一个有缓存的。
 * 只 GET，不为了「看起来有内容」自动打模型；都没有缓存时保留空态与按钮。
 */
async function defaultQa() {
  const wanted = String(route.query.question || '').toUpperCase()
  if (PRESETS.some((p) => p.id === wanted)) {
    if (qaId.value !== wanted || !qa.value) await chooseQa(wanted, { silent: true })
    return
  }
  if (qaId.value && qa.value) return
  for (const p of PRESETS) {
    const cached = await aiApi.getQa({ questionId: p.id, date: date.value }).catch(() => null)
    if (cached) {
      qaId.value = p.id
      qa.value = cached
      return
    }
  }
  qaId.value = ''
  qa.value = null
}

/**
 * 选中项「继续追问」：只带该商品 / 日期 / 名次，不把历史消息交给模型。
 * 回答直接显示在详情里，不再跳转。
 */
/** 条目追问：不再就地打接口，统一开 AI 分析师并预填，保证只有一条提问路径。 */
function askItem() {
  if (!selected.value || !date.value) return
  const s = selected.value
  askStore.openWith(`为什么${s.sku}在 ${date.value} 的舆情排行里排第 ${s.rank}？`, {
    source: 'OPINION_RANKING',
    refId: `${date.value}:${itemKey(s)}`,
    sku: s.sku,
    datasetKey: dataset.value?.datasetKey,
    date: date.value,
    label: `${date.value} 舆情排行 · 第 ${s.rank} 名 ${s.sku}`
  })
}

/** 预置问题：同样开面板预填，把商品/数据集/日期一起带过去。 */
function askPreset(preset) {
  if (!preset) return
  askStore.openWith(preset.text, {
    source: 'AI_INSIGHT',
    refId: `${date.value}:${preset.id}`,
    sku: selected.value?.sku || null,
    datasetKey: dataset.value?.datasetKey,
    date: date.value,
    label: `${date.value || ''} 研判中心 · ${preset.text}`
  })
}

function gotoSku() {
  const sku = selected.value?.sku
  if (!sku) return
  router.push({
    path: '/search',
    query: { sku, sentiment: '差评', startDate: date.value, endDate: date.value }
  })
}

/** 读取 route.query.item 并定位排行行；找不到时停在总揽顶部并明确提示。 */
function applyItemFromRoute() {
  const wanted = route.query.item ? String(route.query.item) : ''
  if (!wanted) {
    // 「查看当日总揽」进来时不强制高亮：清掉上一次同页留下的选中态
    locatedId.value = ''
    locateMiss.value = ''
    selectedId.value = ''
    itemAnswer.value = ''
    return
  }
  if (!rankingItems.value.length) return
  const hit = rankingItems.value.find((i) => itemKey(i) === wanted || String(i.sku) === wanted)
  if (!hit) {
    locatedId.value = ''
    locateMiss.value = wanted
    return
  }
  locateMiss.value = ''
  locatedId.value = itemKey(hit)
  selectedId.value = itemKey(hit)
  nextTick(scrollToSelected)
}

function applyRoute() {
  const q = route.query
  const wanted = q.date ? String(q.date) : ''
  const fallback = dataset.value?.defaultScanDate || dataset.value?.defaultEndDate || ''
  const next = wanted || date.value || fallback
  if (!next) return
  if (next !== date.value) {
    date.value = next
    report.value = null
    briefKey.value = ''
    rankingKey.value = ''
    selectedId.value = ''
    locatedId.value = ''
  }
  loadRanking()
  loadCached()
}

watch(() => route.query, () => {
  // 同页从看板再跳入（只换 query）时重新定位该条舆情
  applyRoute()
  applyItemFromRoute()
  if (locatedId.value) nextTick(scrollToSelected)
}, { deep: true })

watch(dataset, () => {
  if (!date.value) applyRoute()
}, { deep: true })

onMounted(async () => {
  await loadDates()
  loadV2Config()
  applyRoute()
})
</script>

<style scoped>
.hist__scope { color: var(--eagle-text-2, #7b8494); font-size: 12px; }
.v2-wait__reason,
.v2-wait__meta {
  margin: 4px 0 0;
  font-size: 12px;
}
.v2-panel__degraded {
  margin: 4px 0 8px;
  font-size: 12px;
  color: var(--el-color-warning);
}
.ai-note {
  margin-bottom: 10px;
}
.ai-hint {
  margin: -4px 0 12px;
}
.v2-panel {
  border: 1px solid #e5e7eb;
  border-radius: 8px;
  padding: 10px 12px;
  margin-bottom: 12px;
  background: #fafbfc;
}
.v2-panel__head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 6px;
}
.v2-panel__summary {
  margin: 4px 0;
  font-size: 13px;
  line-height: 1.6;
}
.v2-panel__trend {
  margin: 4px 0;
  font-size: 13px;
  line-height: 1.6;
  color: #374151;
}
.v2-risks {
  margin: 6px 0;
}
.v2-risk {
  display: flex;
  align-items: baseline;
  gap: 8px;
  font-size: 12px;
  margin: 3px 0;
}
.v2-risk b {
  white-space: nowrap;
}
.v2-suggest,
.v2-errors {
  font-size: 12px;
  color: #4b5563;
  margin-top: 4px;
}
.ai-toolbar {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 8px;
}
.hist {
  font-size: 12px;
  color: #6b7280;
}
.hist .is-active {
  font-weight: 700;
}
.muted {
  font-size: 12px;
  color: #7b8494;
}
.ai-headline {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 10px;
}
.ai-headline h2 {
  margin: 0;
  font-size: 17px;
  color: var(--eagle-navy, #080d17);
}
.ai-headline__tags {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
}
.ai-headline__time {
  margin-left: auto;
}
.metric-strip {
  display: flex;
  align-items: stretch;
  flex-wrap: wrap;
  background: #fff;
  border: 1px solid #e6eaf2;
  border-radius: 10px;
  padding: 12px 6px;
  margin: 12px 0 14px;
}
.metric-strip__item {
  display: flex;
  flex-direction: column;
  gap: 2px;
  flex: 1 1 140px;
  min-width: 0;
  padding: 0 14px;
  border-right: 1px dashed #eef2f6;
}
.metric-strip__item:nth-of-type(4) {
  border-right: none;
}
.metric-strip__item span {
  font-size: 12px;
  color: #6b7280;
}
.metric-strip__item b {
  font-size: 21px;
  line-height: 1.2;
  color: #111827;
  letter-spacing: -0.3px;
}
.metric-strip__item em {
  font-style: normal;
  font-size: 12px;
  color: #9aa3b2;
}
.metric-strip__note {
  flex: 0 0 100%;
  padding: 8px 14px 0;
  font-size: 12px;
  color: #9aa3b2;
}
.summary {
  background: #fff;
  border: 1px solid #e6eaf2;
  border-radius: 10px;
  padding: 10px 16px 12px;
  margin-bottom: 14px;
}
.summary h3 {
  margin: 0 0 6px;
  font-size: 14px;
  color: #111827;
}
.summary p {
  margin: 0;
  font-size: 13px;
  line-height: 1.7;
  color: #4b5563;
}
.summary__empty {
  font-size: 13px;
  line-height: 1.7;
  color: #8a93a3;
}
.rank {
  background: #fff;
  border: 1px solid #e6eaf2;
  border-radius: 10px;
  padding: 10px 14px 12px;
  margin-bottom: 14px;
}
.rank__head {
  display: flex;
  align-items: baseline;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 8px;
}
.rank__head h3 {
  margin: 0;
  font-size: 14px;
  color: #111827;
}
.rank__no {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 22px;
  height: 22px;
  border-radius: 50%;
  background: rgba(49, 93, 218, 0.1);
  color: var(--eagle-primary, #315dda);
  font-size: 12px;
  font-weight: 700;
}
.rank__no.is-high {
  background: #d93025;
  color: #fff;
}
.rank__sku {
  font-weight: 600;
  color: #1f2937;
}
.rank__locate {
  margin-left: 6px;
}
.rank__issue {
  margin-right: 4px;
}
.detail {
  background: #fff;
  border: 1px solid var(--eagle-primary, #315dda);
  box-shadow: 0 0 0 2px rgba(49, 93, 218, 0.1);
  border-radius: 10px;
  padding: 12px 16px 14px;
  margin-bottom: 14px;
}
.detail__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}
.detail__head h3 {
  margin: 0;
  font-size: 14px;
  color: #111827;
  display: flex;
  align-items: center;
  gap: 8px;
}
.detail__facts {
  display: flex;
  gap: 16px;
  flex-wrap: wrap;
  font-size: 12.5px;
  color: #6b7280;
  margin: 8px 0;
}
.detail__facts b {
  color: #111827;
}
.detail__block {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin: 8px 0;
}
.detail__label {
  font-size: 12.5px;
  font-weight: 700;
  color: #374151;
}
.detail__ai {
  display: block;
}
.detail__ai p {
  margin: 4px 0 0;
  font-size: 13px;
  line-height: 1.7;
  color: #4b5563;
}
.detail__ops {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  margin-top: 8px;
}
.ask {
  margin-top: 14px;
  background: #fff;
  border: 1px solid #e6eaf2;
  border-radius: 10px;
  padding: 12px 16px 14px;
}
.ask__head {
  display: flex;
  align-items: baseline;
  gap: 10px;
  flex-wrap: wrap;
}
.ask__head h3 {
  margin: 0;
  font-size: 14px;
  color: #111827;
}
.ask__presets {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  margin: 10px 0;
}
.ask__preset {
  border: 1px solid #dfe5ef;
  background: #fbfcfe;
  color: #334155;
  border-radius: 14px;
  padding: 5px 12px;
  font-size: 12px;
  cursor: pointer;
}
.ask__preset:hover {
  border-color: var(--eagle-primary, #315dda);
  color: var(--eagle-primary, #315dda);
}
.ask__preset.is-active {
  border-color: var(--eagle-primary, #315dda);
  color: var(--eagle-primary, #315dda);
  background: rgba(49, 93, 218, 0.06);
}
.ask__panel {
  min-height: 96px;
  border-top: 1px dashed #e8edf5;
  padding-top: 10px;
}
.ask__meta {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  font-size: 12px;
}
.ask__q {
  font-weight: 700;
  color: #111827;
}
.ask__answer {
  margin: 8px 0;
  font-size: 13px;
  line-height: 1.7;
  color: #374151;
  white-space: pre-wrap;
}
.ask__metrics {
  display: flex;
  gap: 14px;
  flex-wrap: wrap;
  font-size: 12px;
  color: #6b7280;
  margin: 8px 0;
}
.ask__metrics b {
  color: #111827;
}
.ask__note {
  margin: 8px 0 0;
  font-size: 11px;
  color: #9aa3b2;
}
.ask__empty {
  font-size: 13px;
  color: #8a93a3;
  padding: 12px 0;
}
.quote-item {
  padding: 10px 0;
  border-bottom: 1px dashed #eef2f6;
}
.quote-item:last-child {
  border-bottom: none;
}
.quote-item__head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 5px;
}
.quote-item__id {
  font-size: 12px;
  color: #315dda;
  font-weight: 600;
}
.quote-item__content {
  font-size: 13px;
  line-height: 1.7;
  color: #374151;
}
.ai-sources {
  margin-top: 14px;
  font-size: 12.5px;
  color: #6b7280;
}
.ai-sources summary {
  cursor: pointer;
  color: #315dda;
}
.ai-source-item {
  display: flex;
  gap: 10px;
  flex-wrap: wrap;
  padding: 4px 0;
  border-bottom: 1px dashed #eef2f6;
}
.ai-source-item code {
  color: #1f2937;
}
:deep(.rank-row) {
  cursor: pointer;
}
:deep(.rank-row--high) {
  background: #fff7f7 !important;
}
:deep(.rank-row--focus) {
  background: #eef5ff !important;
  box-shadow: inset 3px 0 0 var(--eagle-primary, #315dda);
}
.chart-note {
  font-size: 11.5px;
  color: #9ca3af;
  margin-top: 10px;
  line-height: 1.7;
}
</style>
