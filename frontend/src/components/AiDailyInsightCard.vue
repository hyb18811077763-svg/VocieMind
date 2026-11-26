<template>
  <section class="brief" v-loading="loading">
    <div class="brief__head">
      <div class="brief__title">
        <span class="brief__mark">研</span>
        <h3>今日舆情研判</h3>
        <span v-if="insight" :class="['brief__risk', riskClass]">风险：{{ riskText }}</span>
        <span v-if="insight" class="brief__date">统计日期 {{ insight.date }}</span>
        <el-tag v-if="modelDown" size="small" type="warning" effect="plain">模型不可用，数字为接口值</el-tag>
      </div>
      <div class="brief__ops">
        <el-button size="small" text :disabled="!insight" @click="askInsight">追问这条研判</el-button>
        <el-button size="small" :disabled="!insight" @click="openFull">查看完整研判</el-button>
        <el-button v-if="insight" size="small" type="primary" plain :loading="generating" @click="generate(true)">
          重新生成
        </el-button>
        <el-button v-else size="small" type="primary" :loading="generating" :disabled="!date || !!error" @click="generate(false)">
          生成今日研判
        </el-button>
      </div>
    </div>

    <div v-if="error" class="brief__empty">
      <p>{{ error }}</p>
      <el-button size="small" @click="load">重试读取</el-button>
    </div>

    <div v-else-if="!insight && !loading" class="brief__empty">
      <p>尚未生成 {{ date }} 的今日舆情研判。</p>
      <p class="brief__hint">研判口径为该日全盘商品，不跟看板筛选。点「生成今日研判」才会请求模型。</p>
    </div>

    <template v-else-if="insight">
      <p class="brief__lead">
        <strong>{{ lead[0] }}</strong>{{ lead[1] }}
      </p>

      <div v-if="topSkus.length" class="brief__top">
        <div v-for="item in topSkus" :key="item.sku" :class="['top-card', { 'is-focus': item.focus }]">
          <div class="top-card__head">
            <span :class="['top-card__no', `no-${item.rank}`]">{{ item.rank }}</span>
            <span class="top-card__name" :title="item.sku">{{ shortName(item.sku) }}</span>
            <span :class="['brief__risk', 'is-sm', riskClassOf(item.riskLevel)]">{{ riskTextOf(item.riskLevel) }}</span>
          </div>
          <div class="top-card__metrics">
            <span>{{ item.totalComments ?? '—' }} 评论</span>
            <span>{{ item.badCount ?? '—' }} 差评</span>
            <span>{{ pct(item.badRate) }}</span>
            <span>PSI {{ fmt(item.psi) }}</span>
          </div>
          <p v-if="item.reason" class="top-card__reason">{{ item.reason }}</p>
          <p v-if="item.sampleOk === false" class="top-card__warn">样本不足，不作优先结论</p>
        </div>
      </div>

      <div v-if="layers.length" class="brief__actions">
        <div class="brief__actions-head">
          建议跟进
          <span>（规则库入选 {{ totalActions }} 条 · 客服仅为其中一类执行部门）</span>
        </div>
        <div class="brief__layers">
          <div v-for="layer in layers" :key="layer.key" class="layer">
            <div class="layer__title">{{ layer.label }}<small>{{ layer.hint }}</small></div>
            <ul>
              <li v-for="action in layer.items" :key="action.actionId || action.text">
                <b>{{ action.priority || '—' }}</b>
                <span>{{ action.owner }}：{{ action.title || action.text }}</span>
              </li>
            </ul>
          </div>
        </div>
      </div>

      <div class="brief__foot">
        生成于 {{ shanghai(insight.generatedAt) }} · 统计日期 {{ insight.date }} · {{ insight.disclaimer || 'AI 研判，仅供参考 · 模拟数据' }}
      </div>
    </template>

    <el-dialog v-model="fullVisible" title="今日舆情研判" width="760px" append-to-body class="brief-full">
      <template v-if="insight">
        <div class="full__meta">
          <span :class="['brief__risk', riskClass]">风险：{{ riskText }}</span>
          <span>统计日期 {{ insight.date }}</span>
          <span v-if="insight.status && insight.status !== 'OK'">{{ insight.status }}</span>
        </div>
        <section class="full__sec">
          <h4>结论</h4>
          <p>{{ insight.summary }}</p>
        </section>
        <section class="full__sec">
          <h4>证据</h4>
          <ul v-if="points.length">
            <li v-for="(point, i) in points" :key="i">{{ point }}</li>
          </ul>
          <AnswerEvidence
            :evidence="insight.evidence"
            :sku-name="topSkus[0]?.sku || ''"
            :window-start="insight.date"
            :window-end="insight.date"
            @jump="onJump"
          />
        </section>
        <section class="full__sec">
          <h4>影响</h4>
          <p>{{ insight.impact || '—' }}</p>
        </section>
        <section class="full__sec">
          <h4>建议</h4>
          <ul>
            <li v-for="action in flatActions" :key="action.actionId || action.text">
              <b>{{ action.priority }}</b> {{ action.owner }} · {{ action.title || action.text }}
            </li>
          </ul>
          <p class="full__note">{{ insight.adviceDisclaimer || 'AI 建议，仅供参考，不替代人工决策。' }}</p>
        </section>
      </template>
      <template #footer>
        <el-button @click="fullVisible = false">关闭</el-button>
        <el-button type="primary" @click="askInsight">追问这条研判</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<script setup>
import { computed, inject, onMounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { aiApi } from '@/api'
import { useAskStore } from '@/composables/useAskStore'
import AnswerEvidence from '@/components/assistant/AnswerEvidence.vue'

// 全站唯一问答入口（与 /chat、右下角浮窗共用同一次请求）
const askStore = useAskStore()

/**
 * 今日舆情研判卡：首页主动洞察入口。
 *
 * 关键边界（实施文档 2.1 / 6.1）：
 * - 进入页面只 GET 缓存，不自动 generate、不 hidden prefetch；
 * - 日期固定 defaultScanDate，不跟看板筛选（品类 / 品牌 / 渠道 / 周期）；
 * - 只有「生成 / 重新生成」才 POST，refresh=true 才覆盖缓存。
 */
/** 可选 date：研判中心按历史日期只读展示；不传时用扫描日 */
const props = defineProps({ date: { type: String, default: '' } })
const dataset = inject('dataset', ref(null))
askStore // 确保问答状态与数据集初始化顺序一致
const insight = ref(null)
const loading = ref(false)
const generating = ref(false)
const error = ref('')
const fullVisible = ref(false)

const date = computed(() => insight.value?.date || props.date || dataset.value?.defaultScanDate || '')
const modelDown = computed(() => ['MODEL_UNAVAILABLE', 'ERROR'].includes(insight.value?.status) && !!insight.value)
const riskText = computed(() => riskTextOf(insight.value?.riskLevel))
const riskClass = computed(() => riskClassOf(insight.value?.riskLevel))
const topSkus = computed(() => insight.value?.topSkus || [])
const points = computed(() => insight.value?.evidence?.points || [])

/** 首句加粗：预览里「2026-11-12，需要优先处理的是 X。」单独加粗 */
const lead = computed(() => {
  const text = String(insight.value?.summary || '')
  const idx = text.indexOf('。')
  if (idx < 0) return [text, '']
  return [text.slice(0, idx + 1), text.slice(idx + 1)]
})

const LAYER_META = [
  { key: 'immediate', label: '立即处理', hint: '24 小时内' },
  { key: 'short_term', label: '短期优化', hint: '1～2 周' },
  { key: 'watch', label: '持续观察', hint: '3 天 / 2 周' }
]

const layers = computed(() => {
  const actions = insight.value?.actions || []
  return LAYER_META.map((meta) => ({
    ...meta,
    items: actions.filter((a) => (a.layer || 'immediate') === meta.key).slice(0, 2)
  })).filter((layer) => layer.items.length)
})
const flatActions = computed(() => insight.value?.actions || [])
const totalActions = computed(() => flatActions.value.length)

function riskTextOf(level) {
  if (level === 'high') return '高'
  if (level === 'medium') return '中'
  if (level === 'low') return '低'
  return '—'
}

function riskClassOf(level) {
  if (level === 'high') return 'is-high'
  if (level === 'medium') return 'is-mid'
  if (level === 'low') return 'is-low'
  return 'is-none'
}

function shortName(name) {
  return String(name || '').replace(/^演示/, '')
}

function pct(value) {
  return value === null || value === undefined ? '—' : `${Math.round(value * 100) / 100}%`
}

function fmt(value) {
  if (value === null || value === undefined) return '—'
  return Number.isInteger(value) ? String(value) : String(Math.round(value * 100) / 100)
}

/** 后端用 Asia/Shanghai 生成时间；这里只做展示裁剪，不做时区换算 */
function shanghai(value) {
  if (!value) return '—'
  return String(value).replace('T', ' ').slice(0, 16)
}

async function load() {
  loading.value = true
  error.value = ''
  try {
    insight.value = await aiApi.getDailyInsight(date.value ? { date: date.value } : {})
  } catch (e) {
    error.value = e?.message || '读取今日研判失败'
  } finally {
    loading.value = false
  }
}

async function generate(refresh) {
  generating.value = true
  error.value = ''
  try {
    insight.value = await aiApi.generateDailyInsight({ date: date.value || undefined, refresh: refresh === true })
    if (refresh) ElMessage.success('研判已重新生成')
  } catch (e) {
    error.value = e?.message || '生成研判失败'
  } finally {
    generating.value = false
  }
}

function openFull() {
  if (!insight.value) return
  fullVisible.value = true
}

/** 追问：只带 context（补商品 / 日期 + 引用条），不把历史消息传给模型 */
function askInsight() {
  if (!insight.value) return
  const first = topSkus.value[0]
  fullVisible.value = false
  askStore.openWith('', {
    source: 'DAILY_INSIGHT',
    refId: insight.value.date,
    sku: first?.sku || null,
    date: insight.value.date,
    label: `${insight.value.date} 今日舆情研判`,
    riskLevel: insight.value.riskLevel
  })
}

/** 证据块里的跳转沿用 App 级处理：交给看板 query，不在这里另造路由 */
function onJump(link) {
  if (!link) return
  fullVisible.value = false
  window.dispatchEvent(new CustomEvent('eagle:ai-jump', { detail: link }))
}

// 数据集还没就绪时不发请求，避免先发一次无日期 GET 再发一次带日期 GET
onMounted(() => {
  if (date.value) load()
})
watch(() => props.date, () => load())
watch(() => dataset.value?.defaultScanDate, (value, previous) => {
  if (value && value !== previous) load()
})
</script>

<style scoped>
.brief {
  background: #fff;
  border: 1px solid var(--eagle-border, #e3e8f0);
  border-radius: 12px;
  padding: 16px 18px;
  margin: 14px 0 16px;
  box-shadow: 0 1px 2px rgba(10, 29, 56, 0.04);
}

.brief__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.brief__title {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.brief__title h3 {
  margin: 0;
  font-size: 16px;
  color: var(--eagle-navy, #080d17);
}

.brief__mark {
  width: 22px;
  height: 22px;
  border-radius: 6px;
  background: rgba(49, 93, 218, 0.12);
  color: var(--eagle-primary, #315dda);
  font-size: 12px;
  font-weight: 700;
  display: inline-flex;
  align-items: center;
  justify-content: center;
}

.brief__risk {
  font-size: 12px;
  padding: 1px 8px;
  border-radius: 10px;
  border: 1px solid transparent;
}

.brief__risk.is-sm { font-size: 11px; }
.brief__risk.is-high { color: #c0392b; background: #fdecea; border-color: #f5c6c0; }
.brief__risk.is-mid { color: #b7791f; background: #fdf6e3; border-color: #f2e0b0; }
.brief__risk.is-low { color: #1b7a5a; background: #eaf7f1; border-color: #c3e8d6; }
.brief__risk.is-none { color: #64748b; background: #f1f5f9; border-color: #e2e8f0; }

.brief__date {
  font-size: 12px;
  color: var(--eagle-muted, #64748b);
}

.brief__ops {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}

.brief__empty {
  padding: 12px 0 4px;
  color: var(--eagle-muted, #64748b);
  font-size: 13px;
}

.brief__hint { font-size: 12px; }

.brief__lead {
  margin: 12px 0 14px;
  font-size: 14px;
  line-height: 1.7;
  color: var(--eagle-navy, #080d17);
}

.brief__top {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 10px;
}

.top-card {
  border: 1px solid var(--eagle-border, #e3e8f0);
  border-radius: 10px;
  padding: 10px 12px;
  background: #fafcff;
}

.top-card.is-focus {
  background: #fff7f5;
  border-color: #f5c6c0;
}

.top-card__head {
  display: flex;
  align-items: center;
  gap: 6px;
}

.top-card__no {
  width: 18px;
  height: 18px;
  border-radius: 50%;
  color: #fff;
  font-size: 11px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  background: #94a3b8;
}

.top-card__no.no-1 { background: #f97316; }
.top-card__no.no-2 { background: #eab308; }
.top-card__no.no-3 { background: #3b82f6; }

.top-card__name {
  font-weight: 600;
  font-size: 13px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.top-card__metrics {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 10px;
  margin-top: 6px;
  font-size: 12px;
  color: var(--eagle-muted, #475569);
}

.top-card__reason {
  margin: 6px 0 0;
  font-size: 12px;
  line-height: 1.55;
  color: #475569;
}

.top-card__warn {
  margin: 4px 0 0;
  font-size: 11px;
  color: #b7791f;
}

.brief__actions { margin-top: 14px; }

.brief__actions-head {
  font-size: 13px;
  font-weight: 600;
  color: var(--eagle-navy, #080d17);
}

.brief__actions-head span {
  font-weight: 400;
  font-size: 12px;
  color: var(--eagle-muted, #64748b);
}

.brief__layers {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 10px;
  margin-top: 8px;
}

.layer {
  border: 1px dashed var(--eagle-border, #e3e8f0);
  border-radius: 10px;
  padding: 8px 10px;
}

.layer__title {
  font-size: 12px;
  font-weight: 600;
  color: var(--eagle-primary, #315dda);
}

.layer__title small {
  margin-left: 6px;
  font-weight: 400;
  color: var(--eagle-muted, #94a3b8);
}

.layer ul {
  margin: 6px 0 0;
  padding-left: 0;
  list-style: none;
}

.layer li {
  font-size: 12px;
  line-height: 1.6;
  color: #334155;
}

.layer li b {
  color: #c0392b;
  margin-right: 4px;
}

.brief__foot {
  margin-top: 12px;
  font-size: 11px;
  color: var(--eagle-muted, #94a3b8);
}

.full__meta {
  display: flex;
  gap: 12px;
  align-items: center;
  font-size: 12px;
  color: var(--eagle-muted, #64748b);
  margin-bottom: 8px;
}

.full__sec { margin-bottom: 14px; }
.full__sec h4 { margin: 0 0 6px; font-size: 13px; color: var(--eagle-navy, #080d17); }
.full__sec p { margin: 0; font-size: 13px; line-height: 1.7; }
.full__sec ul { margin: 0; padding-left: 18px; font-size: 13px; line-height: 1.75; }
.full__note { margin-top: 6px; font-size: 11px; color: #94a3b8; }

@media (max-width: 1279.98px) {
  .brief__top,
  .brief__layers { grid-template-columns: 1fr; }
}
</style>
