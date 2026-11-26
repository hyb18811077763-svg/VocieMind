<template>
  <teleport to="body">
    <transition name="drawer">
      <div v-if="modelValue" class="explain-mask" @click.self="close">
        <aside class="explain" role="dialog" aria-label="AI 解读">
          <header class="explain__head">
            <div class="explain__title">{{ title }}</div>
            <button class="explain__close" type="button" @click="close">关闭</button>
          </header>
          <div class="explain__meta">
            <span>对象：{{ objectName }}</span>
            <span>统计日期：{{ statDate }}</span>
            <span v-if="data?.targetType === 'ALERT' && data?.alertLevel">等级：{{ levelText }}</span>
            <span v-if="data?.targetType === 'ALERT' && data?.alertStatus">记录：{{ statusText }}</span>
          </div>

          <div v-if="loading" class="explain__body" v-loading="true" style="min-height: 180px" />
          <div v-else-if="error" class="explain__body">
            <p class="explain__err">{{ error }}</p>
            <el-button size="small" @click="load">重试</el-button>
          </div>
          <div v-else-if="!data" class="explain__body">
            <p class="explain__err">接口没有给出该对象当日的指标，暂不做推断。</p>
          </div>
          <div v-else class="explain__body">
            <section>
              <h4>结论</h4>
              <p>{{ data.summary }}</p>
            </section>
            <section>
              <h4>证据</h4>
              <ul v-if="points.length">
                <li v-for="(point, i) in points" :key="i">{{ point }}</li>
              </ul>
              <p v-else class="explain__muted">本轮没有可展开的证据条目。</p>
            </section>
            <section>
              <h4>影响</h4>
              <p>{{ data.impact || '—' }}</p>
            </section>
            <section>
              <h4>建议</h4>
              <ul v-if="data.actions?.length">
                <li v-for="action in data.actions" :key="action.actionId || action.text">
                  <b>{{ action.priority }}</b> {{ action.owner }} · {{ action.title || action.text }}
                </li>
              </ul>
              <p v-else class="explain__muted">规则库没有为该对象给出动作。</p>
            </section>
            <div class="explain__metrics">
              <div v-for="metric in metrics" :key="metric.key" class="metric">
                <div class="metric__label">{{ metric.label }}</div>
                <div class="metric__value">{{ fmt(metric.value) }}<small>{{ metric.unit }}</small></div>
                <div v-if="metric.deltaText" class="metric__delta">{{ metric.deltaText }}</div>
              </div>
            </div>
            <p class="explain__foot">{{ data.disclaimer || 'AI 研判，仅供参考 · 模拟数据' }}</p>
          </div>

          <footer class="explain__footbar">
            <el-button type="primary" :disabled="!data" @click="ask">继续追问</el-button>
          </footer>
        </aside>
      </div>
    </transition>
  </teleport>
</template>

<script setup>
import { computed, ref, watch } from 'vue'
import { aiApi } from '@/api'

/**
 * AI 解读抽屉：预警行与图表卡共用。
 *
 * - 右侧固定 420px，层级低于追问窗，便于「继续追问」盖在上面；
 * - 同目标 + 同日期命中后端缓存，不重复打模型；
 * - 默认 refresh=false，只有显式要求才覆盖。
 */
const props = defineProps({
  modelValue: { type: Boolean, default: false },
  targetType: { type: String, default: 'ALERT' },
  targetId: { type: [String, Number], default: null },
  sku: { type: String, default: '' },
  date: { type: String, default: '' },
  chartKey: { type: String, default: '' },
  objectLabel: { type: String, default: '' }
})

const emit = defineEmits(['update:modelValue', 'ask'])

const loading = ref(false)
const error = ref('')
const data = ref(null)

const objectName = computed(() => data.value?.sku || props.objectLabel || props.sku || '—')
const statDate = computed(() => data.value?.date || props.date || '—')
const points = computed(() => data.value?.evidence?.points || [])
const metrics = computed(() => data.value?.evidence?.metrics || [])
const title = computed(() => {
  if (data.value?.title) return data.value.title
  if (props.targetType === 'CHART') return 'AI 解读 · 图表口径'
  return `AI 解读 · ${objectName.value} 预警`
})

const levelText = computed(() => ({ high: '高', medium: '中', low: '低' }[data.value?.alertLevel] || data.value?.alertLevel || '—'))
const statusText = computed(() => ({ NEW: '待处理', RESOLVED: '已解决', IGNORED: '已忽略' }[data.value?.alertStatus] || data.value?.alertStatus || '—'))

function fmt(value) {
  if (value === null || value === undefined) return '—'
  return Number.isInteger(value) ? String(value) : String(Math.round(value * 100) / 100)
}

function close() {
  emit('update:modelValue', false)
}

async function load() {
  if (!props.targetType) return
  loading.value = true
  error.value = ''
  data.value = null
  try {
    data.value = await aiApi.explainInsight({
      targetType: props.targetType,
      targetId: props.targetId === null || props.targetId === undefined ? null : String(props.targetId),
      sku: props.sku || null,
      date: props.date || null,
      chartKey: props.chartKey || null,
      refresh: false
    })
  } catch (e) {
    error.value = e?.message || 'AI 解读失败'
  } finally {
    loading.value = false
  }
}

function ask() {
  if (!data.value) return
  emit('ask', {
    source: 'EXPLAIN',
    refId: String(props.targetId ?? data.value.targetId ?? ''),
    sku: data.value.sku || props.sku || null,
    date: data.value.date || props.date || null,
    targetType: props.targetType,
    chartKey: props.chartKey || null,
    label: `${objectName.value} 的 AI 解读`,
    riskLevel: data.value.riskLevel || null
  })
}

watch(() => props.modelValue, (open) => {
  if (open) load()
})
</script>

<style scoped>
.explain-mask {
  position: fixed;
  inset: 0;
  background: rgba(10, 29, 56, 0.28);
  z-index: 2400;
  display: flex;
  justify-content: flex-end;
}

.explain {
  width: 420px;
  max-width: 100%;
  height: 100%;
  background: #fff;
  border-left: 1px solid var(--eagle-border, #e3e8f0);
  display: flex;
  flex-direction: column;
  box-shadow: -8px 0 24px rgba(10, 29, 56, 0.12);
}

.explain__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 14px 16px 8px;
}

.explain__title { font-size: 15px; font-weight: 600; color: var(--eagle-navy, #080d17); }
.explain__close { border: 0; background: transparent; color: var(--eagle-muted, #64748b); cursor: pointer; font-size: 12px; }
.explain__meta { display: flex; flex-wrap: wrap; gap: 4px 12px; padding: 0 16px 10px; font-size: 12px; color: var(--eagle-muted, #64748b); border-bottom: 1px solid var(--eagle-border, #eef2f7); }
.explain__body { flex: 1; overflow: auto; padding: 12px 16px; }
.explain__body section { margin-bottom: 14px; }
.explain__body h4 { margin: 0 0 6px; font-size: 13px; color: var(--eagle-navy, #080d17); }
.explain__body p { margin: 0; font-size: 13px; line-height: 1.7; color: #334155; }
.explain__body ul { margin: 0; padding-left: 18px; font-size: 13px; line-height: 1.75; color: #334155; }
.explain__body li b { color: #c0392b; margin-right: 4px; }
.explain__muted { color: #94a3b8; font-size: 12px; }
.explain__err { color: #c0392b; font-size: 13px; margin-bottom: 8px; }
.explain__metrics { display: grid; grid-template-columns: 1fr 1fr; gap: 8px; margin: 6px 0 10px; }
.metric { border: 1px solid var(--eagle-border, #eef2f7); border-radius: 10px; padding: 8px 10px; }
.metric__label { font-size: 11px; color: var(--eagle-muted, #64748b); }
.metric__value { font-size: 18px; font-weight: 600; color: var(--eagle-navy, #080d17); }
.metric__value small { font-size: 11px; margin-left: 2px; color: #94a3b8; }
.metric__delta { font-size: 11px; color: #94a3b8; margin-top: 2px; }
.explain__foot { font-size: 11px; color: #94a3b8; }
.explain__footbar { border-top: 1px solid var(--eagle-border, #eef2f7); padding: 10px 16px; display: flex; justify-content: flex-end; }

.drawer-enter-active, .drawer-leave-active { transition: opacity 0.2s ease; }
.drawer-enter-from, .drawer-leave-to { opacity: 0; }

@media (max-width: 640px) {
  .explain { width: 100%; }
}
</style>
