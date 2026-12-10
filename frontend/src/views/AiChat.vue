<template>
  <div class="chat-page">
    <div class="chat-shell">
      <!-- 历史会话：服务端列表，按最近活动倒序；切换前先校验归属，选中的会话 id 归 store 管 -->
      <ChatHistoryList
        class="chat-hist"
        :sessions="sessions"
        :total="sessionsTotal"
        :state="sessionsState"
        :error="sessionsError"
        :active-id="sessionId"
        @select="selectSession"
        @new="onCreate"
        @retry="loadSessions"
        @more="loadSessions({ more: true })"
      />

      <div class="chat-main eagle-card">
        <div class="chat-main__head">
          <div class="eagle-card__title">
            AI 分析师
            <InfoTip text="提交后订阅事件流，断线只补发之后的序号；条件判定三态（成立 / 不成立 / 无法判定），判不了就写无法判定。浮窗与这一页共用同一次请求，展开不会重新提问。" />
          </div>
          <div class="chat-main__meta">
            <router-link to="/ai-runs">调用记录</router-link>
            <el-tag v-if="stateTag" size="small" effect="plain" :type="stateTag.type">{{ stateTag.label }}</el-tag>
            <InfoTip v-if="lastSeq" :text="`已接收事件序号 ${lastSeq}；链路与请求 ID 在回答详情里。`" />
            <span v-if="connection" class="muted">{{ connectionText }}</span>
            <el-button class="chat-hist-open" link size="small" @click="histOpen = true">历史</el-button>
            <!-- 说的是「新建会话」而不是「清空」：只清屏会让服务端旧会话看起来被删了 -->
            <el-button v-if="messages.length" link size="small" @click="onCreate">新建会话</el-button>
          </div>
        </div>

        <div ref="scrollEl" class="chat-stream">
          <div v-if="historyHasOlder || historyState === 'LOADING'" class="chat-stream__top">
            <button
              v-if="historyHasOlder"
              class="chat-load-older"
              type="button"
              :disabled="historyState === 'LOADING'"
              @click="loadOlder"
            >加载更早的消息</button>
            <span v-if="historyState === 'LOADING'" class="muted">加载会话…</span>
          </div>

          <div v-if="!messages.length && historyState !== 'LOADING'" class="chat-empty">
            <div class="chat-empty__title">问点什么</div>
            <div class="chat-empty__suggest">
              <el-button v-for="q in suggestions" :key="q" size="small" plain @click="submit(q)">{{ q }}</el-button>
            </div>
            <div class="chat-empty__note">
              回答里的数字全部来自统计接口；模型只负责解释。未确认 / 无法判定的地方会明确标出来。
            </div>
          </div>

          <div v-for="(m, mi) in messages" :key="m.id" class="chat-row" :class="m.role === 'user' ? 'is-user' : 'is-ai'">
            <div v-if="m.role === 'user'" class="bubble bubble--user">{{ m.text }}</div>

            <div v-else class="ai-card">
              <div class="ai-card__head">
                <el-tag size="small" effect="plain" :type="assistantTagType(m)">{{ assistantStatusText(m) }}</el-tag>
                <span v-if="m.stage" class="muted">{{ m.stage }}</span>
                <span v-if="m.seq" class="muted">seq {{ m.seq }}</span>
                <!-- 历史记录没有 stage/seq，用发生时间代替：一眼能看出这是哪一轮 -->
                <span v-if="m.when && m.fromHistory" class="muted">{{ m.when }}</span>
                <el-button
                  v-if="m.status === 'OK' && m.conclusion && !isRunning"
                  link
                  size="small"
                  type="primary"
                  style="margin-left: auto"
                  @click="generateOnDemandReport(m)"
                >生成日报</el-button>
                <el-button
                  v-if="m.status === 'RUNNING' && isRunning"
                  link
                  size="small"
                  type="danger"
                  style="margin-left: auto"
                  @click="stop"
                >停止</el-button>
              </div>

              <!-- 每条回答带自己的范围：之后改筛选不会改掉这条的历史口径 -->
              <div v-if="cardScopeText(m, mi)" class="ai-card__scope">查询范围：{{ cardScopeText(m, mi) }}</div>

              <div v-if="m.text && !m.conclusion" class="ai-card__stream">{{ m.text }}</div>

              <template v-if="m.conclusion">
                <p class="ai-card__conclusion">{{ m.conclusion }}</p>
              </template>

              <!-- 条件三态：规则 + 判定 + 依据 -->
              <div v-if="m.partial && m.missingItems && m.missingItems.length" class="ai-block">
                <div class="ai-block__title">未交付项</div>
                <div v-for="(r, i) in m.missingItems" :key="i" class="muted">{{ r }}</div>
              </div>

              <div v-if="m.conditions.length" class="ai-block">
                <div class="ai-block__title">条件判定（三态）</div>
                <div v-for="(c, i) in m.conditions" :key="`${c.rule}-${i}`" class="cond-row">
                  <el-tag size="small" effect="plain" :type="c.type">{{ c.label }}</el-tag>
                  <b>{{ c.rule }}</b>
                  <span class="muted">{{ c.reason || '未给出依据' }}</span>
                </div>
              </div>

              <!-- 缺参候选：点一下就在原任务上补这一个值（同一个 store 动作，浮窗同样走它） -->
              <div v-if="m.candidates.length" class="ai-block">
                <div class="ai-block__title">需要你确认（缺参候选）</div>
                <div class="cand-list">
                  <el-button
                    v-for="(c, i) in m.candidates"
                    :key="i"
                    size="small"
                    plain
                    type="primary"
                    :disabled="supplementing || isRunning || !clarifyDraft"
                    :loading="supplementing"
                    @click="pickCandidate(m, c)"
                  >{{ candidateLabel(c) }}</el-button>
                </div>
              </div>

              <div v-if="m.sections.length" class="ai-block">
                <template v-for="(s, i) in m.sections" :key="i">
                  <div class="ai-block__title">{{ s.title || '说明' }}</div>
                  <p class="ai-block__text">{{ s.text }}</p>
                </template>
              </div>

              <div v-if="m.charts && m.charts.length" class="ai-block">
                <div class="ai-block__title">图表</div>
                <AssistantChartList :charts="m.charts" />
              </div>

              <div v-if="m.metrics.length" class="ai-block">
                <div class="ai-block__title">指标</div>
                <div class="metric-chips">
                  <span v-for="(mm, i) in visibleMetrics(m.metrics, m.metricsOpen)" :key="i" class="metric-chip">
                    <em>{{ mm.name || mm.metricId }}</em>
                    <b>{{ metricText(mm) }}</b>
                  </span>
                </div>
                <button
                  v-if="!m.metricsOpen && hiddenMetricCount(m.metrics)"
                  class="metric-more"
                  type="button"
                  @click="m.metricsOpen = true"
                >展开全部指标（{{ m.metrics.length }}）</button>
              </div>

              <div v-if="m.evidence.length" class="ai-block">
                <div class="ai-block__title">
                  证据（{{ m.evidence.length }} 条）
                  <span v-if="m.demoSource" class="muted">演示评论原文</span>
                </div>
                <div v-for="(e, i) in m.evidence" :key="i" class="evi-row">
                  <span class="evi-row__text">{{ e.content || e.text }}</span>
                  <span class="muted">{{ e.sku || '' }} {{ e.platform || '' }}</span>
                </div>
              </div>

              <div v-if="m.tools.length" class="ai-block ai-block--tools">
                <span class="muted">调用：</span>
                <el-tag
                  v-for="(t, i) in m.tools"
                  :key="i"
                  size="small"
                  effect="plain"
                  :type="t.status === 'OK' ? 'success' : (t.status === 'FAILED' ? 'danger' : 'info')"
                >{{ t.name }}{{ t.elapsedMs ? ` · ${t.elapsedMs}ms` : '' }}</el-tag>
              </div>

              <div v-if="m.status === 'FAILED' && m.retryable" class="ai-block">
                <el-alert
                  v-if="m.v2Unavailable"
                  type="error"
                  :closable="false"
                  show-icon
                  title="问答 V2 接口不可用"
                  description="当前后端没有可用的 /api/ai/requests 契约。不会自动改用旧问答接口，避免同一问题被跑两次；请确认后端版本后重试。"
                />
                <el-button size="small" type="primary" plain style="margin-top: 8px" @click="retryAsk">重试这次提问</el-button>
              </div>

              <div v-if="m.dataStatus && m.dataStatus !== 'OK'" class="ai-block">
                <el-alert
                  type="warning"
                  :closable="false"
                  show-icon
                  :title="`数据状态：${m.dataStatus}`"
                  :description="(m.dataStatusReasons || []).join('；') || '结果不完整，只能当「至少这么多」'"
                />
              </div>
            </div>
          </div>
        </div>

        <div class="chat-input">
          <div class="chat-input__ctx">
            <!-- 一个入口：摘要标签点开就是设置面板（商品 / 单日或起止 / 平台），不再摆两排只读框 -->
            <AskScopeEditor
              class="chat-input__scope"
              :scope="store.scope"
              :frozen="isRunning || isSubmitting"
              @apply="applyScope"
            />
            <!-- 摘要已经在标签里，这里只说标签放不下的事：数据集跟页头走 -->
            <span class="chat-input__range-note">数据集跟随页头选择<span v-if="scopeNote"> · {{ scopeNote }}</span></span>
          </div>
          <div class="chat-input__row">
            <el-input
              v-model="question"
              type="textarea"
              :rows="2"
              resize="none"
              placeholder="例如：这个系列最近 7 天的差评主要集中在哪里？"
              @keydown.enter.exact.prevent="submit()"
            />
            <div class="chat-input__btns">
              <el-button type="primary" :loading="isSubmitting" :disabled="isRunning" @click="submit()">发送</el-button>
              <el-button v-if="messages.length && !isRunning" plain :disabled="isSubmitting" @click="generateOnDemandReport">生成日报</el-button>
              <el-button v-if="isRunning" type="danger" plain @click="stop">停止</el-button>
            </div>
          </div>
          <div v-if="draftError" class="chat-input__draft">
            <el-alert type="warning" :closable="false" show-icon :title="draftError" />
          </div>
          <div v-if="error" class="chat-input__error">{{ error }}</div>
          <div v-if="historyError" class="chat-input__error">{{ historyError }}</div>
        </div>
      </div>

      <el-drawer v-model="histOpen" direction="ltr" size="280px" :with-header="false">
        <div class="hist-drawer">
        <ChatHistoryList
          :sessions="sessions"
          :total="sessionsTotal"
          :state="sessionsState"
          :error="sessionsError"
          :active-id="sessionId"
          @select="selectSession"
          @new="onCreate"
          @retry="loadSessions"
          @more="loadSessions({ more: true })"
        />
        </div>
      </el-drawer>

    </div>
  </div>
</template>

<script setup>
import { computed, inject, nextTick, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import InfoTip from '@/components/InfoTip.vue'
import ChatHistoryList from '@/components/ChatHistoryList.vue'
import { useAskStore } from '@/composables/useAskStore'
import { metricDisplay } from '@/utils/query.mjs'
import { visibleMetrics, hiddenMetricCount } from '@/utils/metrics.mjs'
import { ElMessage } from 'element-plus'
import { candidateLabel, datasetLabel, scopeShortDate, scopeShortText } from '@/utils/askScope'
import { reportScopeOf, reportQuestion } from '@/utils/reportScope'
import { chatApi, normalizeScope } from '@/api/chatApi'
import AskScopeEditor from '@/components/AskScopeEditor.vue'
import AssistantChartList from '@/components/assistant/AssistantChartList.vue'

// 全站唯一问答状态：浮窗、这一页、研判追问共用同一个 requestId 和事件订阅
const store = useAskStore()
const {
  messages, status, error, lastSeq, connection, cancel, retry,
  currentScope, draftError, supplementing, applyCandidate, clarifyDraft,
  // 会话与历史：sessionId 是共享 ref，选会话 / 新建 / 提交都会改它
  sessionId, sessions, sessionsTotal, sessionsState, sessionsError,
  historyState, historyError, historyHasOlder,
  loadSessions, openSession, loadOlder, newSession, restoreSession
} = store

const route = useRoute()
const router = useRouter()
const histOpen = ref(false)
const dataset = inject('dataset', null)
const question = ref('')
const scrollEl = ref(null)
/**
 * 每条回答的范围：服务端只把范围写进请求记录（ai_v2_request.route_hint_json），
 * 消息体里没存，所以按 requestId 回查一次并缓存。同一 id 只查一次，
 * 失败就当没有范围（不阻塞卡片），切会话时缓存按 requestId 自然失效。
 */
const cardScopes = ref({})
const scopePending = new Set()

function requestIdOf(m, index) {
  if (!m) return ''
  if (m.requestId) return String(m.requestId)
  if (m.role !== 'assistant') return ''
  for (let i = Number(index) - 1; i >= 0; i -= 1) {
    const prev = messages.value[i]
    if (!prev) break
    if (prev.role === 'user') return prev.requestId ? String(prev.requestId) : ''
  }
  return ''
}

function ensureCardScope(requestId) {
  if (!requestId || cardScopes.value[requestId] || scopePending.has(requestId)) return
  scopePending.add(requestId)
  chatApi.detail(requestId)
    .then((data) => {
      const submitted = normalizeScope(data?.scope)
      const confirmed = normalizeScope(data?.answer?.answer?.scope) || normalizeScope(data?.answer?.scope)
      if (submitted || confirmed) {
        cardScopes.value = { ...cardScopes.value, [requestId]: { submitted, confirmed } }
      }
    })
    .catch(() => {})
    .finally(() => scopePending.delete(requestId))
}

watch(messages, (list) => {
  list.forEach((m, i) => {
    if (m.role === 'assistant') ensureCardScope(requestIdOf(m, i))
  })
}, { immediate: true })

const suggestions = [
  '这个系列最近 7 天的整体口碑怎么样？',
  '差评主要集中在哪些问题上？',
  '和同级商品比，哪个负面率更高？',
  '这批数据可信吗？有没有缺口？'
]

const isRunning = computed(() => status.value === 'RUNNING')
const isSubmitting = computed(() => status.value === 'SUBMITTING')

const stateTag = computed(() => {
  const map = {
    SUBMITTING: { label: '提交中', type: 'info' },
    RUNNING: { label: '生成中', type: 'warning' },
    DONE: { label: '已完成', type: 'success' },
    FAILED: { label: '失败', type: 'danger' },
    CANCELLED: { label: '已取消', type: 'info' }
  }
  return map[status.value] || null
})

const connectionText = computed(() => {
  const map = { connecting: '连接事件流…', reconnecting: '断线重连中…', polling: '事件流不可用，改用轮询', closed: '已关闭' }
  return map[connection.value] || ''
})

function assistantStatusText(m) {
  if (m.status === 'RUNNING') return '生成中'
  if (m.status === 'FAILED') return '失败'
  if (m.status === 'CANCELLED') return '已取消'
  if (m.partial) return '部分完成'
  return '已完成'
}

function assistantTagType(m) {
  if (m.status === 'RUNNING') return 'warning'
  if (m.status === 'FAILED') return 'danger'
  if (m.status === 'CANCELLED') return 'info'
  if (m.partial) return 'warning'
  return 'success'
}

function metricText(m) {
  if (m.value !== undefined && m.value !== null) {
    const d = metricDisplay({ ...m, status: m.status || 'OK', kind: m.kind })
    return d.text
  }
  return m.count !== undefined && m.count !== null ? String(m.count) : '—'
}

function scrollToBottom() {
  nextTick(() => {
    if (scrollEl.value) scrollEl.value.scrollTop = scrollEl.value.scrollHeight
  })
}

watch(messages, scrollToBottom, { deep: true })

/** 范围面板的写回点：只写 store 那一份待提交范围，页面不再持有第二份 sku/date */
function applyScope(patch) {
  store.setScope(patch || {})
}

/** 输入框右侧的补充说明：数据集跟页头走，商品/日期由范围面板负责 */
const scopeNote = computed(() => {
  const s = store.scope || {}
  // 商品/日期已在标签里，别在右边重复一遍；只补「没填会怎样」这一件事
  return s.date || s.from || s.to ? '' : '未填日期按后端默认近 7 天'
})

/**
 * 单条回答自己的范围：优先用后端确认过的 receipt（raw.scope），
 * 老记录没有就退回提问时冻结的 scope。绝不读 store.scope——那是下一轮的范围。
 */
function scopeLine(s) {
  if (!s) return ''
  const sku = s.sku || (Array.isArray(s.skus) ? s.skus[0] : '')
  return scopeShortText({ ...s, sku, datasetKey: s.datasetKey || store.scope.datasetKey })
    || datasetLabel(s.datasetKey || store.scope.datasetKey)
}

/**
 * 卡片上的「这条回答查了什么范围」。
 *
 * 提交范围来自请求记录（ai_v2_request.scope，message 里没存），按 requestId 回查；
 * 后端按问句改写过的窗口来自回执的 windowStart/windowEnd。
 * 两者日期不一致时把冲突写出来——问句里的日期优先是既定规则，但用户必须能看见
 * 「我先选了 11-19~25，后端按『这周』确认成 11-23~25」，否则复盘时又是一笔糊涂账。
 */
function cardScopeText(m, index) {
  if (!m || m.role !== 'assistant') return ''
  const requestId = requestIdOf(m, index)
  const record = cardScopes.value[requestId] || {}
  let submitted = record.submitted || normalizeScope(m.scope)
  if (!submitted) {
    for (let i = Number(index) - 1; i >= 0; i -= 1) {
      const prev = messages.value[i]
      if (prev && prev.role === 'user' && prev.scope) { submitted = normalizeScope(prev.scope); break }
      if (prev && prev.role === 'user') break
    }
  }
  const raw = m.raw || {}
  const confirmed = normalizeScope(m.confirmedScope) || record.confirmed
    || normalizeScope(m.confirmedWindow)
    || (raw.windowStart && raw.windowEnd ? normalizeScope({ from: raw.windowStart, to: raw.windowEnd }) : null)
    || normalizeScope(raw.scope)
  const base = submitted || confirmed
  if (!base) return ''
  let text = scopeLine(base)
  if (confirmed && submitted) {
    // 只说差在哪：日期、商品；数据集页头选完就固定，不进这句
    const diffs = []
    if ((confirmed.from || '') !== (submitted.from || '') || (confirmed.to || '') !== (submitted.to || '')) {
      const merged = { ...submitted, ...confirmed }
      diffs.push(scopeShortDate(merged) || scopeLine(merged))
    }
    const skuOf = (x) => (x?.sku || (Array.isArray(x?.skus) ? x.skus[0] : '') || '')
    if (skuOf(confirmed) && skuOf(confirmed) !== skuOf(submitted)) diffs.push(`SKU ${skuOf(confirmed)}`)
    if (diffs.length) text += `（后端按问句确认为 ${diffs.join(' · ')}）`
  }
  return text
}

/** 提交：空问题不发；上下文只带商品与业务日，不带历史消息 */
async function submit(preset) {
  const text = String(preset || question.value || '').trim()
  if (!text || isRunning.value || isSubmitting.value) return
  question.value = ''
  // 只带数据集：商品/日期/平台已写进 store.scope，ask 直接取那一份，
  // 免得页面再传一遍、万一与摘要不一致就成了「显示一个范围、查另一个范围」
  await store.ask(text, {
    datasetKey: dataset?.value?.datasetKey || store.scope.datasetKey
  })
  scrollToBottom()
}

function generateOnDemandReport(message) {
  // ① 绑定点击的那条回复：优先使用其实时/历史的已确认范围，拿不到就让用户重新选择商品和日期。
  const target = message || [...messages.value].reverse().find((m) => m.role === 'assistant' && m.status === 'OK')
  const scope = reportScopeOf(target, cardScopes.value, null)
  if (!scope) {
    ElMessage.warning('请先完成一条带商品和日期的分析，再生成日报')
    return
  }
  const text = reportQuestion(scope)
  store.ask(text, {
    datasetKey: scope.datasetKey,
    sku: scope.sku,
    from: scope.from,
    to: scope.to,
    platforms: scope.platforms
  })
  scrollToBottom()
}

/** 失败重试：同一问题、同一范围，换新 requestId 重发，不重放旧事件 */
async function retryAsk() {
  await retry()
  scrollToBottom()
}

/** 缺参候选：调 store 的统一动作（同一草案只补一次 sku，原范围与 draftId 原样带回） */
async function pickCandidate(message, candidate) {
  if (supplementing.value || isRunning.value) return
  await applyCandidate(candidate)
  scrollToBottom()
}

async function stop() {
  await cancel()
}

/** 把选中的会话写进地址栏：刷新/分享能回到同一个会话，而不是回到一个空页面 */
function syncRouteSession(id) {
  const query = { ...route.query }
  if (id) query.session = String(id)
  else delete query.session
  if (String(query.session || '') === String(route.query.session || '')) return
  router.replace({ path: '/chat', query })
}

/** 选历史会话：加载服务端消息；生成中切会话会被 store 挡下并给短提示 */
async function selectSession(id) {
  const ok = await openSession(id)
  histOpen.value = false
  // 打不开（不存在 / 无权）就把地址栏里的失效线索一起清掉，否则刷新还在重试同一个 id
  syncRouteSession(ok ? id : '')
  scrollToBottom()
}

/** 新建会话：清屏 + 断开旧会话 id，旧会话留在历史里；服务端会话第一次提问时才建 */
function onCreate() {
  if (!newSession()) return
  histOpen.value = false
  syncRouteSession('')
  scrollToBottom()
}

/** 首次进入：拉列表 + 按地址栏/本地线索恢复会话（归属由服务端校验，失效会清掉） */
onMounted(async () => {
  loadSessions()
  const ok = await restoreSession(route.query.session)
  if (route.query.session && !ok) syncRouteSession('')
  scrollToBottom()
})

// 地址栏会话变化（前进后退、外部链接）时跟随；与当前会话相同则不重复加载
watch(() => route.query.session, async (next) => {
  const id = String(next || '')
  if (!id || id === sessionId.value) return
  const ok = await openSession(id)
  if (!ok) syncRouteSession('')
})

// 提交后拿到（或新建了）服务端会话：地址栏同步，刷新才回得来
watch(sessionId, (id) => {
  if (id) syncRouteSession(id)
})

</script>

<style scoped>
.chat-page {
  display: flex;
  flex-direction: column;
  height: calc(100vh - 130px);
}
.chat-shell {
  flex: 1;
  display: grid;
  /* 历史 | 对话。两列都要 minmax(0,…)，否则长会话标题会把对话区挤没 */
  grid-template-columns: 232px minmax(0, 1fr);
  gap: 14px;
  min-height: 0;
}
.chat-hist { min-height: 0; }
/* 只在窄屏出现的「历史」入口：宽屏时列表一直可见，不需要按钮 */
.chat-hist-open { display: none; }
@media (max-width: 1280px) {
  .chat-shell {
    grid-template-columns: 220px minmax(0, 1fr);
  }
}
@media (max-width: 1024px) {
  .chat-shell {
    grid-template-columns: minmax(0, 1fr);
  }
  .chat-hist {
    display: none;
  }
  .chat-hist-open {
    display: inline-flex;
  }
}
.chat-stream__top {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 8px;
  margin-bottom: 10px;
}
.chat-load-older {
  padding: 3px 10px;
  font-size: 12px;
  color: #315dda;
  background: #fff;
  border: 1px dashed #cfdcf7;
  border-radius: 999px;
  cursor: pointer;
}
.chat-load-older:disabled { color: #9aa3b2; cursor: wait; }
.chat-main {
  display: flex;
  flex-direction: column;
  min-height: 0;
  min-width: 0;
}
.chat-main__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 14px 18px;
  border-bottom: 1px solid var(--eagle-border);
}
.chat-main__meta {
  display: flex;
  align-items: center;
  gap: 10px;
}
.chat-stream {
  flex: 1;
  overflow-y: auto;
  padding: 16px 18px;
  background: #fbfcfe;
}
.chat-empty {
  max-width: 620px;
  margin: 40px auto;
  text-align: center;
}
.chat-empty__title {
  font-size: 16px;
  font-weight: 600;
  margin-bottom: 12px;
}
.chat-empty__suggest {
  display: flex;
  flex-wrap: wrap;
  justify-content: center;
  gap: 8px;
  margin-bottom: 16px;
}
.chat-empty__note {
  font-size: 12.5px;
  color: #8a93a3;
  line-height: 1.7;
}
.chat-row {
  margin-bottom: 16px;
  display: flex;
}
.chat-row.is-user {
  justify-content: flex-end;
}
.bubble {
  max-width: 70%;
  border-radius: 10px;
  padding: 10px 14px;
  line-height: 1.7;
  white-space: pre-wrap;
}
.bubble--user {
  background: linear-gradient(135deg, #315dda, #4cbad9);
  color: #fff;
  border-bottom-right-radius: 4px;
}
.ai-card {
  max-width: 88%;
  background: #fff;
  border: 1px solid var(--eagle-border);
  border-radius: 10px;
  padding: 12px 16px;
  box-shadow: var(--eagle-shadow);
  width: 100%;
}
.ai-card__head {
  display: flex;
  align-items: center;
  gap: 10px;
  margin-bottom: 8px;
}
.ai-card__scope {
  margin: 0 0 6px;
  color: #8a93a4;
  font-size: 11.5px;
}
.ai-card__stream {
  white-space: pre-wrap;
  line-height: 1.8;
  color: #374151;
  font-size: 13.5px;
}
.ai-card__conclusion {
  margin: 4px 0 8px;
  line-height: 1.9;
  color: #1f2937;
  font-size: 14px;
  font-weight: 500;
}
.ai-block {
  margin-top: 12px;
  border-top: 1px dashed var(--eagle-border);
  padding-top: 10px;
}
.ai-block--tools {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}
.ai-block__title {
  font-size: 12.5px;
  color: #7b8494;
  margin-bottom: 6px;
  font-weight: 600;
}
.ai-block__text {
  margin: 0 0 8px;
  line-height: 1.85;
  color: #374151;
  font-size: 13.5px;
  white-space: pre-wrap;
}
.cond-row {
  display: flex;
  align-items: baseline;
  gap: 8px;
  padding: 4px 0;
  font-size: 13px;
  color: #374151;
}
.cand-list {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}
.metric-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
}
.metric-chip {
  background: #f5f8ff;
  border: 1px solid #e3ebfb;
  border-radius: 8px;
  padding: 6px 10px;
  font-size: 12.5px;
  display: flex;
  gap: 6px;
  align-items: baseline;
}
.metric-chip em {
  font-style: normal;
  color: #7b8494;
}
.metric-more {
  margin-top: 6px;
  padding: 0;
  font-size: 12px;
  color: #315dda;
  background: none;
  border: 0;
  cursor: pointer;
}
.evi-row {
  display: flex;
  gap: 10px;
  padding: 4px 0;
  font-size: 13px;
  border-bottom: 1px dashed #eef1f6;
}
.evi-row__text {
  flex: 1;
  color: #374151;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.chat-input {
  border-top: 1px solid var(--eagle-border);
  padding: 10px 16px 14px;
  background: #fff;
  border-radius: 0 0 var(--eagle-radius) var(--eagle-radius);
}
.chat-input__ctx {
  display: flex;
  flex-wrap: wrap; /* 窄屏放不下时让说明换到下一行，而不是把范围标签顶出卡片 */
  align-items: center;
  gap: 8px;
  margin-bottom: 8px;
}
/* 范围标签 + 一句补充说明：数据只在 store 里存一份，这里只负责呈现入口 */
.chat-input__range-note {
  color: #8a93a4;
  font-size: 11.5px;
  min-width: 0;
}
.chat-input__row {
  display: flex;
  gap: 10px;
  align-items: flex-end;
}
.chat-input__btns {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.chat-input__error {
  margin-top: 8px;
  color: var(--eagle-bad);
  font-size: 12.5px;
}
.chat-input__draft {
  margin-top: 8px;
}
.chat-input__scope {
  min-width: 0;
  max-width: 100%;
}
.muted {
  color: #8a93a3;
  font-size: 12px;
}
/* 抽屉里的历史列表要占满高度，否则只有半屏可点 */
.hist-drawer { height: 100%; padding: 10px; box-sizing: border-box; }
.hist-drawer > * { height: 100%; }
</style>
