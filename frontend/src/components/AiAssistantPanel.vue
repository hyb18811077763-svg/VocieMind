<script setup>
import { computed, inject, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { useAskStore } from '@/composables/useAskStore'
import { ElMessage } from 'element-plus'
import { candidateLabel } from '@/utils/askScope'
import { reportScopeOf, reportQuestion } from '@/utils/reportScope'
import AskScopeBar from '@/components/AskScopeBar.vue'
import { visibleMetrics, hiddenMetricCount } from '@/utils/metrics.mjs'
import AssistantChartList from '@/components/assistant/AssistantChartList.vue'

/**
 * 全站「AI 分析师」浮窗（入口文案统一为 AI 分析师，按钮上的小字仍提示「问当前数据」）。
 *
 * 与 /chat 共用 useAskStore 里的同一次 V2 请求：同一个 requestId、同一个 SSE 订阅。
 * 展开成完整页面只是切视图（router.push('/chat')），不会重新提交；关闭只隐藏，不取消。
 * 旧单轮问答接口不再从这里发起——两条链路并存会把同一个问题跑两次模型。
 */
const store = useAskStore()
const {
  messages,
  status,
  error,
  connection,
  lastSeq,
  panelOpen,
  draft,
  scope,
  origin,
  focusTick,
  setPanel,
  ask,
  retry,
  cancel,
  openFull,
  currentScope,
  confirmedScope,
  draftError,
  supplementing,
  applyCandidate,
  clarifyDraft
} = store

const dataset = inject('dataset', null)
const route = useRoute()
// 完整问答页本身就是入口：那里不再挂浮窗胶囊，避免压住发送按钮
const showFab = computed(() => !panelOpen.value && route.path !== '/chat')
const streamRef = ref(null)
const inputRef = ref(null)

const sending = computed(() => status.value === 'RUNNING' || status.value === 'SUBMITTING')
const hasMessages = computed(() => messages.value.length > 0)

const suggestions = [
  '这个范围最近的差评主要在哪？',
  '和上一窗口比口碑变好还是变差？',
  '这批数据可信吗？有没有缺口？'
]

const connectionText = computed(() => {
  const map = { connecting: '连接事件流…', reconnecting: '断线重连中…', polling: '事件流不可用，改用轮询', closed: '已关闭' }
  return map[connection.value] || ''
})

function statusLabel(m) {
  if (m.status === 'RUNNING') return '生成中'
  if (m.status === 'FAILED') return '失败'
  if (m.status === 'CANCELLED') return '已取消'
  return '已完成'
}

function statusType(m) {
  if (m.status === 'RUNNING') return 'warning'
  if (m.status === 'FAILED') return 'danger'
  if (m.status === 'CANCELLED') return 'info'
  return 'success'
}

function metricText(m) {
  if (m.value !== undefined && m.value !== null) return `${m.value}${m.unit || ''}`
  return m.count !== undefined && m.count !== null ? String(m.count) : '—'
}

function onKeydown(event) {
  if (event.key !== 'Escape' || !panelOpen.value) return
  setPanel(false)
}

onMounted(() => {
  window.addEventListener('keydown', onKeydown)
})

onBeforeUnmount(() => {
  window.removeEventListener('keydown', onKeydown)
  // 组件卸载只解绑视图：订阅仍在 store 里，展开成完整页时继续用
})

watch(panelOpen, async (value) => {
  if (!value) return
  await nextTick()
  inputRef.value?.focus()
  scrollToBottom()
})

watch(focusTick, async () => {
  await nextTick()
  inputRef.value?.focus()
})

watch(() => messages.value.length, (next, prev) => {
  if (next > (prev || 0)) nextTick(scrollToBottom)
})

function scrollToBottom() {
  const el = streamRef.value
  if (el) el.scrollTop = el.scrollHeight
}

/**
 * 展开 = 换视图，不换请求：store 里的 messages / requestId / 订阅原样带过去。
 * 跳转后 route.path 变成 /chat，浮窗按模板条件自动不渲染，避免同一会话出现两份。
 */
function onExpand() {
  openFull()
  setPanel(false)
}

async function onSend() {
  if (sending.value) return
  const text = String(draft.value || '').trim()
  if (!text) return
  await ask(text, { datasetKey: dataset?.value?.datasetKey || scope.datasetKey })
  scrollToBottom()
}

function onEnter(event) {
  if (event.shiftKey) return
  event.preventDefault()
  onSend()
}

function onGuide(q) {
  if (sending.value) return
  draft.value = q
  onSend()
}

function onGenerateDaily() {
  if (sending.value) return
  // ① 与 /chat 共用同一动作：绑定最近一条已验收回复的范围，避免“今日”把 11 月分析改成当天。
  const target = [...messages.value].reverse().find((m) => m.role === 'assistant' && m.status === 'OK')
  const scope = reportScopeOf(target, {})
  if (!scope) {
    ElMessage.warning('请先完成一条带商品和日期的分析，再生成日报')
    return
  }
  draft.value = reportQuestion(scope)
  ask(draft.value, {
    datasetKey: scope.datasetKey,
    sku: scope.sku,
    from: scope.from,
    to: scope.to,
    platforms: scope.platforms
  })
}

/** 缺参候选：与 /chat 同一个 store 动作（补 sku，原范围 + draftId 原样带回） */
async function onCandidate(candidate) {
  if (sending.value || supplementing.value) return
  await applyCandidate(candidate)
  scrollToBottom()
}
</script>

<template>
  <div>
    <!-- 收起态：右下角胶囊；打开的是「当前数据范围」的问答，不是另一套旧助手 -->
    <button v-if="showFab" class="ai-fab" type="button" aria-label="AI 分析师（问当前数据）" @click="setPanel(true)">
      <span class="ai-fab__dot"></span>AI 分析师
    </button>

    <div v-else-if="panelOpen && route.path !== '/chat'" class="ai-dock" role="complementary" aria-label="AI 分析师">
      <div class="ai-dialog">
        <section class="ai-main">
          <!-- 单行顶部栏：左边只有产品名，右边两个动作。范围已移到输入框上方，序号不再常驻 -->
          <header class="ai-main__head">
            <div class="ai-main__title">
              <span class="ai-main__name">AI 分析师</span>
              <!-- 只在断线/失败这类「需要知道」的时候出现，正常连接不占位置 -->
              <el-tag v-if="connectionText" size="small" effect="plain" type="info">{{ connectionText }}</el-tag>
              <el-tag v-else-if="status === 'FAILED'" size="small" effect="plain" type="danger">本轮失败</el-tag>
            </div>
            <div class="ai-main__actions">
              <button v-if="hasMessages && !sending" class="btn-text" type="button" @click="onGenerateDaily">生成日报</button>
              <button class="btn-text" type="button" @click="onExpand">展开完整页</button>
              <button class="btn-text" type="button" @click="setPanel(false)">收起</button>
            </div>
          </header>

          <div v-if="origin" class="ctx-bar"><span class="ctx-bar__label">来自：{{ origin }}</span></div>

          <div ref="streamRef" class="ai-stream">
            <!-- 空态只说一句怎么开始；范围就在输入框上方，不再复述一遍 -->
            <div v-if="!hasMessages" class="empty-chat">
              <h3>问一个关于当前数据的问题</h3>
            </div>

            <div v-for="m in messages" :key="m.id" class="msg-row" :class="m.role === 'user' ? 'is-user' : 'is-ai'">
              <div v-if="m.role === 'user'" class="bubble bubble--user">{{ m.text }}</div>

              <div v-else class="ai-card">
                <div class="ai-card__head">
                  <el-tag size="small" effect="plain" :type="statusType(m)">{{ statusLabel(m) }}</el-tag>
                  <span v-if="m.stage" class="muted">{{ m.stage }}</span>
                  <el-button
                    v-if="m.status === 'RUNNING' && sending"
                    link
                    size="small"
                    type="danger"
                    style="margin-left: auto"
                    @click="cancel"
                  >停止</el-button>
                </div>

                <div v-if="m.text && !m.conclusion" class="ai-card__stream">{{ m.text }}</div>
                <p v-if="m.conclusion" class="ai-card__conclusion">{{ m.conclusion }}</p>

                <div v-if="m.conditions.length" class="ai-block">
                  <div class="ai-block__title">条件判定（三态）</div>
                  <div v-for="(c, i) in m.conditions" :key="`${c.rule}-${i}`" class="cond-row">
                    <el-tag size="small" effect="plain" :type="c.type">{{ c.label }}</el-tag>
                    <b>{{ c.rule }}</b>
                    <span class="muted">{{ c.reason || '未给出依据' }}</span>
                  </div>
                </div>

                <div v-if="m.candidates.length" class="ai-block">
                  <div class="ai-block__title">需要你确认</div>
                  <el-button
                    v-for="(c, i) in m.candidates"
                    :key="i"
                    size="small"
                    plain
                    type="primary"
                    style="margin: 0 6px 6px 0"
                    :disabled="supplementing || sending || !clarifyDraft"
                    :loading="supplementing"
                    @click="onCandidate(c)"
                  >{{ candidateLabel(c) }}</el-button>
                </div>

                <div v-if="m.charts && m.charts.length" class="ai-block">
                  <div class="ai-block__title">图表</div>
                  <AssistantChartList :charts="m.charts" />
                </div>

                <div v-if="m.metrics.length" class="ai-block">
                  <div class="ai-block__title">指标</div>
                  <div class="metric-chips">
                    <span v-for="(mm, i) in visibleMetrics(m.metrics, m.metricsOpen, 6)" :key="i" class="metric-chip">
                      <em>{{ mm.name || mm.metricId }}</em><b>{{ metricText(mm) }}</b>
                    </span>
                  </div>
                  <button
                    v-if="!m.metricsOpen && hiddenMetricCount(m.metrics, 6)"
                    class="metric-more"
                    type="button"
                    @click="m.metricsOpen = true"
                  >展开全部量化口径（{{ m.metrics.length }}）</button>
                </div>

                <div v-if="m.evidence.length" class="ai-block">
                  <div class="ai-block__title">证据（{{ m.evidence.length }} 条）</div>
                  <div v-for="(e, i) in m.evidence" :key="i" class="evi-row">
                    <span class="evi-row__text">{{ e.content || e.text }}</span>
                  </div>
                </div>

                <div v-if="m.tools.length" class="ai-block">
                  <span class="muted">调用：</span>
                  <el-tag
                    v-for="(t, i) in m.tools"
                    :key="i"
                    size="small"
                    effect="plain"
                    :type="t.status === 'OK' ? 'success' : (t.status === 'FAILED' ? 'danger' : 'info')"
                  >{{ t.name }}{{ t.elapsedMs ? ` · ${t.elapsedMs}ms` : '' }}</el-tag>
                </div>

                <div v-if="m.dataStatus && m.dataStatus !== 'OK'" class="ai-block">
                  <el-alert
                    type="warning"
                    :closable="false"
                    show-icon
                    :title="`数据状态：${m.dataStatus}`"
                    :description="(m.dataStatusReasons || []).join('；') || '结果不完整'"
                  />
                </div>

                <div v-if="m.status === 'FAILED'" class="ai-block">
                  <el-alert
                    v-if="m.v2Unavailable"
                    type="error"
                    :closable="false"
                    show-icon
                    title="问答 V2 接口不可用"
                    description="不会自动改用旧问答接口，避免同一问题被跑两次；请确认后端版本后重试。"
                  />
                  <el-button v-if="m.retryable" size="small" type="primary" plain style="margin-top: 8px" @click="retry">重试这次提问</el-button>
                </div>
              </div>
            </div>
          </div>

          <footer class="ai-foot">
            <div v-if="draftError" class="ai-foot__draft">
              <el-alert type="warning" :closable="false" show-icon :title="draftError" />
            </div>
            <!-- 范围紧贴输入框：短标签可直接读，点开才是数据集/平台/完整日期 -->
            <div class="ai-foot__scope">
              <AskScopeBar compact :pending="currentScope" :confirmed="confirmedScope" :frozen="sending" />
            </div>
            <div class="chips">
              <button v-for="q in suggestions" :key="q" class="chip" type="button" :disabled="sending" @click="onGuide(q)">{{ q }}</button>
            </div>
            <div class="composer">
              <textarea
                ref="inputRef"
                v-model="draft"
                maxlength="200"
                placeholder="基于当前范围提问…"
                :disabled="sending"
                @keydown.enter="onEnter"
              ></textarea>
              <button class="btn btn--solid" type="button" :disabled="sending" @click="onSend">发送</button>
            </div>
            <div v-if="error" class="ai-foot__hint is-error">{{ error }}</div>
          </footer>
        </section>
      </div>
    </div>
  </div>
</template>

<style scoped>
.ai-fab {
  position: fixed;
  right: 24px;
  bottom: 24px;
  z-index: 2400;
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 10px 18px;
  font-size: 13px;
  color: #1f2937;
  background: #fff;
  border: 1px solid #e6eaf2;
  border-radius: 999px;
  box-shadow: 0 8px 20px rgba(31, 41, 55, 0.12);
  cursor: pointer;
}
.ai-fab:hover { color: #315dda; border-color: #315dda; }
.ai-fab__hint {
  margin-left: 6px;
  font-size: 11.5px;
  font-weight: 400;
  color: #8a93a4;
}
.ai-fab__dot {
  width: 8px;
  height: 8px;
  background: linear-gradient(135deg, #315dda, #4cbad9);
  border-radius: 50%;
}
/* 桌面：右侧停靠，不加遮罩；主内容区由 App.vue 让出同宽，PSI 与筛选区不会被压住。
   窄屏（<=900px）：整屏抽屉，点「收起」回到原页面。 */
.ai-dock {
  position: fixed;
  inset: 0;
  z-index: 2500;
  pointer-events: none;
}
.ai-dialog {
  position: absolute;
  /* 从页头下沿开始：页头的标题、数据集下拉仍可点，不被面板盖住 */
  top: 60px;
  right: 0;
  bottom: 0;
  display: flex;
  width: 420px;
  overflow: hidden;
  pointer-events: auto;
  background: #fff;
  border-left: 1px solid #e6eaf2;
  box-shadow: -10px 0 28px rgba(31, 41, 55, 0.10);
}
@media (max-width: 900px) {
  .ai-dialog { width: 100vw; border-left: 0; }
}
.ai-main { display: flex; flex: 1; flex-direction: column; min-width: 0; }
.ai-main__head {
  display: flex;
  flex-shrink: 0;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 16px;
  border-bottom: 1px solid #eef2f8;
}
.ai-main__title { display: flex; align-items: center; gap: 8px; min-width: 0; }
.ai-main__name { font-size: 15px; font-weight: 600; color: #1f2937; white-space: nowrap; }
.ai-main__meta { font-size: 12px; font-weight: 400; color: #6b7280; }
.ai-main__actions { display: flex; flex-shrink: 0; align-items: center; gap: 4px; }
.btn-text { padding: 4px 8px; font-size: 12.5px; color: #315dda; background: none; border: 0; border-radius: 6px; cursor: pointer; }
.btn-text:hover { background: #f3f6fb; }
.ai-stream { flex: 1; overflow-y: auto; padding: 14px 18px 18px; background: #fbfcfe; }
.empty-chat { max-width: 520px; margin: 40px auto 0; color: #6b7280; text-align: center; }
.empty-chat h3 { margin: 0 0 8px; font-size: 15px; font-weight: 600; color: #1f2937; }
.empty-chat p { margin: 0; font-size: 13px; line-height: 1.7; }
.msg-row { display: flex; margin-bottom: 14px; }
.msg-row.is-user { justify-content: flex-end; }
.bubble { max-width: 78%; border-radius: 10px; padding: 9px 13px; line-height: 1.7; white-space: pre-wrap; font-size: 13.5px; }
.bubble--user { background: linear-gradient(135deg, #315dda, #4cbad9); color: #fff; border-bottom-right-radius: 4px; }
.ai-card { width: 100%; background: #fff; border: 1px solid #e6eaf2; border-radius: 10px; padding: 12px 14px; }
.ai-card__head { display: flex; align-items: center; gap: 8px; margin-bottom: 6px; }
.ai-card__stream { white-space: pre-wrap; line-height: 1.8; font-size: 13.5px; color: #374151; }
.ai-card__conclusion { margin: 6px 0 0; font-size: 13.5px; line-height: 1.8; color: #1f2937; white-space: pre-wrap; }
.ai-block { margin-top: 10px; }
.ai-block__title { font-size: 12px; font-weight: 600; color: #475569; margin-bottom: 4px; }
.cond-row { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; font-size: 12.5px; margin-bottom: 4px; }
.metric-chips { display: flex; flex-wrap: wrap; gap: 6px; }
.metric-chip { display: inline-flex; gap: 6px; align-items: baseline; padding: 3px 8px; background: #f4f6fa; border-radius: 6px; font-size: 12px; }
.metric-chip em { font-style: normal; color: #6b7280; }
.metric-chip b { color: #1f2937; }
.metric-more { margin-top: 4px; padding: 0; font-size: 11.5px; color: #315dda; background: none; border: 0; cursor: pointer; }
.evi-row { font-size: 12.5px; color: #374151; line-height: 1.7; }
.ai-foot { flex-shrink: 0; padding: 8px 16px 10px; background: #fff; border-top: 1px solid #eef2f8; }
.chips { display: flex; flex-wrap: wrap; gap: 6px; margin-bottom: 6px; }
.chip { padding: 3px 10px; font-size: 12px; color: #315dda; background: #f2f7ff; border: 1px solid #dce8ff; border-radius: 999px; cursor: pointer; }
.chip:hover { background: #e8f1ff; }
.chip:disabled { color: #9ca3af; cursor: not-allowed; }
.composer { display: flex; align-items: flex-end; gap: 8px; }
.composer textarea {
  flex: 1;
  min-height: 38px;
  max-height: 96px;
  padding: 8px 10px;
  font-size: 13px;
  color: #1f2937;
  resize: none;
  background: #fff;
  border: 1px solid #e6e9f0;
  border-radius: 8px;
  outline: none;
}
.composer textarea:focus { border-color: #315dda; box-shadow: 0 0 0 3px rgba(49, 93, 218, 0.12); }
.composer textarea::placeholder { color: #9ca3af; }
.btn--solid { height: 34px; padding: 0 18px; font-size: 13px; color: #fff; background: #315dda; border: 1px solid #315dda; border-radius: 4px; cursor: pointer; }
.btn--solid:hover { background: #1558d6; border-color: #1558d6; }
.btn--solid:disabled { background: #9cc0ff; border-color: #9cc0ff; cursor: not-allowed; }
.ai-foot__hint { margin-top: 4px; font-size: 11.5px; color: #9ca3af; }
.ai-foot__hint.is-error { color: #dc2626; }
/* 范围短标签独占一行：窄屏允许换行，动作按钮仍在右上角不被挤掉 */
.ai-foot__scope { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; margin-bottom: 6px; }
.ai-foot__draft { margin-bottom: 6px; }
.muted { font-size: 12px; color: #8a93a3; }
.ctx-bar {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  margin: 8px 18px 0;
  padding: 6px 10px;
  border-left: 3px solid var(--vm-blue, #315dda);
  background: rgba(49, 93, 218, 0.06);
  border-radius: 4px;
  font-size: 12px;
  color: #334155;
}
.ctx-bar__label { font-weight: 600; }
</style>
