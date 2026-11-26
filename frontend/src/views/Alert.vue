<template>
  <div>
    <el-alert title="预警用于核查线索，不等于已确认产品缺陷。当前演示未接入登录，处理人由操作者填写并留痕。" type="info" :closable="false" />
    <div class="window-strip">
      <span>待处理 {{ pending }} 条，作为站内通知入口</span>
      <span>通知方式仅演示「站内」；邮件/短信选项不会显示发送成功</span>
    </div>
    <div class="tools">
      <el-date-picker v-model="scanDate" type="date" value-format="YYYY-MM-DD" placeholder="扫描日期" style="width:160px" />
      <el-button type="primary" :loading="scanning" @click="scan">扫描已配置规则</el-button>
      <el-select v-model="status" clearable placeholder="全部状态" style="width:160px" @change="page=1;load()">
        <el-option v-for="(v,k) in labels" :key="k" :value="k" :label="v" />
      </el-select>
      <el-button @click="load">刷新</el-button>
      <span class="muted" v-if="scanHint">{{ scanHint }}</span>
    </div>
    <el-alert v-if="error" :title="error" type="error" :closable="false" style="margin-bottom:12px" />
    <div :style="explainOpen ? 'padding-right: 442px' : ''">
    <ChartPanel title="预警处置队列">
      <el-table :data="rows" v-loading="loading" @row-click="open" empty-text="暂无预警">
        <el-table-column label="等级" width="90"><template #default="{row}">{{ levelLabel(row.level) }}</template></el-table-column>
        <el-table-column prop="targetName" label="对象" min-width="150" />
        <el-table-column prop="message" label="触发原因" min-width="300" show-overflow-tooltip />
        <el-table-column label="发生时间" width="180"><template #default="{row}">{{ formatDateTime(row.createdAt) }}</template></el-table-column>
        <el-table-column prop="owner" label="负责人" width="110" />
        <el-table-column label="状态" width="110"><template #default="{row}"><el-tag>{{ text(row.status) }}</el-tag></template></el-table-column>
        <el-table-column label="操作" width="148">
          <template #default="{row}">
            <el-button link type="primary" @click.stop="openExplain(row)">AI 解读</el-button>
            <el-button link @click.stop="open(row)">核查处置</el-button>
          </template>
        </el-table-column>
      </el-table>
      <el-pagination layout="total,prev,pager,next" :total="total" :page-size="20" v-model:current-page="page" @current-change="load" />
    </ChartPanel>
    </div>

    <!-- AI 解读：与「核查处置」并存，不改原处置流程 -->
    <AiExplainDrawer
      v-model="explainOpen"
      target-type="ALERT"
      :target-id="explainTarget.id"
      :sku="explainTarget.sku"
      :date="explainTarget.date"
      :object-label="explainTarget.label"
      @ask="onExplainAsk"
    />
    <el-drawer v-model="visible" title="预警详情与处理轨迹" size="600px" v-loading="saving">
      <template v-if="selected.record">
        <h2>{{ selected.record.targetName }} <el-tag>{{ text(selected.record.status) }}</el-tag></h2>
        <p>{{ selected.record.message }}</p>
        <h3>触发事实（历史快照）</h3>
        <p class="snapshot">{{ selected.record.factSnapshot || '历史记录没有保存完整触发快照；不以当前数据补写历史事实。' }}</p>
        <p>{{ selected.record.windowStart || '—' }} — {{ selected.record.windowEnd || '—' }}</p>
        <h3>命中规则（触发时快照）</h3>
        <p class="snapshot">{{ selected.record.ruleSnapshot || `历史规则：${selected.record.ruleName||'—'}；阈值：${selected.record.threshold??'—'}` }}</p>
        <h3>命中指标与评论证据</h3>
        <div v-if="evidence" class="evidence">
          <p class="evidence__metric">
            {{ evidence.metricName || '指标' }}：<b>{{ evidence.metricValue ?? '—' }}</b>
            · 阈值：{{ evidence.threshold ?? '—' }}
            · 窗口：{{ evidence.window?.start || '—' }} — {{ evidence.window?.end || '—' }}
          </p>
          <div v-if="evidence.samples?.length" class="evidence__list">
            <p v-for="c in evidence.samples" :key="c.id" class="evidence__item">
              <span class="evidence__tag">{{ c.sentimentLabel }}</span>
              {{ c.content }}
            </p>
            <p class="muted">证据评论绑定该预警记录的范围，不受当前筛选影响。</p>
          </div>
          <p v-else class="muted">该预警范围内没有可取回的评论证据。</p>
        </div>
        <p v-else class="muted">正在读取证据…</p>
        <el-button type="primary" plain @click="analysis">查看商品分析 →</el-button>
        <el-divider />
        <el-form label-position="top">
          <el-form-item label="处理人（演示填写项）"><el-input v-model="form.operator" maxlength="64" /></el-form-item>
          <el-form-item label="负责人"><el-input v-model="form.owner" maxlength="64" /></el-form-item>
          <el-form-item label="处理说明"><el-input type="textarea" :rows="3" v-model="form.note" maxlength="512" show-word-limit /></el-form-item>
        </el-form>
        <div class="tools">
          <el-button v-if="normalized==='NEW'" type="primary" @click="transition('PROCESSING')" :loading="saving">确认并处理</el-button>
          <el-button v-if="normalized==='PROCESSING'" type="success" @click="transition('RESOLVED')" :loading="saving">标记已解决</el-button>
          <el-button v-if="['NEW','PROCESSING'].includes(normalized)" @click="transition('DISMISSED')" :loading="saving">误报关闭</el-button>
        </div>
        <h3>处理轨迹</h3>
        <el-timeline>
          <el-timeline-item :timestamp="formatDateTime(selected.record.createdAt)">预警生成</el-timeline-item>
          <el-timeline-item v-for="h in selected.history" :key="h.id" :timestamp="formatDateTime(h.createdAt)">
            <b>{{ h.operator }}：{{ text(h.previousStatus) }} → {{ text(h.nextStatus) }}</b>
            <p>{{ h.note }}</p>
          </el-timeline-item>
        </el-timeline>
      </template>
    </el-drawer>
  </div>
</template>
<script setup>
import { computed, inject, onMounted, reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import ChartPanel from '@/components/ChartPanel.vue'
import AiExplainDrawer from '@/components/AiExplainDrawer.vue'
import { alertApi, warningApi, caseApi } from '@/api'
import { formatDateTime, levelLabel, toNumber } from '@/utils/display.mjs'
import { useAskStore } from '@/composables/useAskStore'

// 全站唯一问答入口（与 /chat、右下角浮窗共用同一次请求）
const askStore = useAskStore()

const router = useRouter()
const dataset = inject('dataset', ref(null))
const status = ref('')
const rows = ref([])
const total = ref(0)
const page = ref(1)
const pending = ref(0)
const loading = ref(false)
const visible = ref(false)
const saving = ref(false)
const scanning = ref(false)
const selected = ref({})
const evidence = ref(null)
const error = ref('')
const scanHint = ref('')
const scanDate = ref('')
const form = reactive({ operator: '', owner: '', note: '' })
// AI 解读：独立状态，不动核查处置的 selected / visible
const explainOpen = ref(false)
const explainTarget = reactive({ id: null, sku: '', label: '', date: '' })
const labels = { NEW: '待核查', PROCESSING: '处理中', RESOLVED: '已解决', DISMISSED: '误报关闭' }
const norm = (s) => (s === 'ACK' ? 'PROCESSING' : s === 'CLOSED' ? 'RESOLVED' : s)
const text = (s) => labels[norm(s)] || s
const normalized = computed(() => norm(selected.value.record?.status))

async function load() {
  loading.value = true
  error.value = ''
  try {
    const d = await caseApi.list({ status: status.value, page: page.value, size: 20 })
    rows.value = d.records
    total.value = d.total
    pending.value = toNumber(await alertApi.pendingCount(), 0) || 0
  } catch (e) {
    error.value = e.message || '预警列表加载失败'
  } finally {
    loading.value = false
  }
}

function openExplain(row) {
  if (!row) return
  explainTarget.id = row.id
  explainTarget.sku = row.targetName || ''
  explainTarget.label = row.targetName || ''
  // 解读口径用触发窗口的结束日；旧记录没有窗口时退回扫描日
  explainTarget.date = row.windowEnd || row.createdAt?.slice(0, 10) || scanDate.value || dataset.value?.defaultScanDate || ''
  explainOpen.value = true
}

function onExplainAsk(context) {
  explainOpen.value = false
  askStore.openWith('', context)
}

async function open(row) {
  selected.value = await caseApi.detail(row.id)
  Object.assign(form, { operator: '', owner: row.owner || '', note: '' })
  visible.value = true
  // 证据单独拉：取不到不影响处置，历史记录没有窗口时后端会按目标兜底。
  evidence.value = null
  try {
    evidence.value = await warningApi.evidence(row.id)
  } catch (e) {
    evidence.value = null
  }
}

async function transition(next) {
  if (!form.operator.trim() || !form.note.trim() || (next === 'PROCESSING' && !form.owner.trim())) {
    return ElMessage.warning('请填写处理人、说明和负责人')
  }
  saving.value = true
  try {
    await caseApi.transition(selected.value.record.id, {
      ...form,
      status: next,
      expectedVersion: selected.value.record.version
    })
    selected.value = await caseApi.detail(selected.value.record.id)
    form.note = ''
    await load()
    ElMessage.success('已记录处理轨迹')
  } finally {
    saving.value = false
  }
}

function analysis() {
  const r = selected.value.record
  const q = { startDate: r.windowStart, endDate: r.windowEnd }
  if (r.dimension === 'SKU') q.sku = r.targetName
  router.push({ path: '/analysis', query: q })
}

async function scan() {
  scanning.value = true
  scanHint.value = ''
  try {
    const body = scanDate.value ? { scanDate: scanDate.value } : {}
    const res = await alertApi.scan(body)
    scanHint.value = `${res.scanDate}：新增 ${res.created}，已存在 ${res.existing}`
    await load()
  } finally {
    scanning.value = false
  }
}

watch(dataset, (d) => {
  if (d?.defaultScanDate && !scanDate.value) scanDate.value = d.defaultScanDate
}, { immediate: true, deep: true })

onMounted(load)
</script>
<style scoped>
.tools { display: flex; gap: 12px; align-items: center; flex-wrap: wrap; margin: 16px 0; }
.snapshot { white-space: pre-wrap; padding: 14px; background: #f2f6fc; border-radius: 8px; line-height: 1.8; }
.window-strip { display: flex; gap: 18px; flex-wrap: wrap; margin: 12px 0; font-size: 13px; color: #4b5563; }
.muted { color: #7b8494; }
.evidence { font-size: 13px; color: #455b76; }
.evidence__metric { line-height: 1.9; }
.evidence__list { margin-top: 6px; }
.evidence__item { display: flex; gap: 8px; align-items: baseline; padding: 8px 10px; background: #f7f9fc; border-radius: 8px; margin: 6px 0; line-height: 1.7; }
.evidence__tag { flex: none; font-size: 12px; color: #d94848; background: #fdeceb; border-radius: 4px; padding: 1px 6px; }
</style>
