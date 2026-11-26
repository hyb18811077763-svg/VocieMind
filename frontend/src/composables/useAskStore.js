import { computed, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { useChatRequest } from './useChatRequest'
import { candidateValue } from '@/utils/askScope'
import { mergeHistory } from '@/utils/chatHistory'
import { chatApi } from '@/api/chatApi'

/**
 * 全站唯一的问答状态（侧栏 /chat 与会话浮窗共用）。
 *
 * 为什么必须是单例：
 * 1. 同一个 requestId 只能挂一个事件订阅，否则同一条 delta 会被追加两次；
 * 2. 浮窗「展开为完整页面」时不能重新提交问题——只能把已有视图换到 /chat，继续订阅原来的流；
 * 3. 换页面、关浮窗都不能停掉进行中的请求，只有显式「停止」才调用取消接口。
 *
 * 因此这里不提供 dispose：组件卸载只解绑视图，不拆订阅。
 *
 * 范围分三层，别混：
 * - scope：下一次提问要用的范围（页面筛选可改）；
 * - pendingScope：提交瞬间的冻结快照，本次请求全程只认它；
 * - confirmedScope：后端回传的「已确认范围」，没有就继续显示 pendingScope。
 */
let store = null

const PANEL_KEY = 'eagle-ask-panel-open'
const DATASET_KEY = 'eagle-dataset'
// 刷新恢复线索：只存「上次看的会话 id」，权限与归属一律回服务端再校验
const SESSION_KEY = 'eagle-ai-session'
// 挂到 window 上：HMR 或按路由拆包时同一模块可能被加载成两份实例，
// 那样就会出现两个 useChatRequest、两个事件订阅。全局单例从根上排除这种重复。
const GLOBAL_KEY = '__vmAskStore'

/** 全局数据集（页头切换的那一个）：不是「上一个页面的残留」，缺省时可以用它兜底 */
function globalDataset() {
  try {
    return localStorage.getItem(DATASET_KEY) || 'ds:美妆:official'
  } catch (e) {
    return 'ds:美妆:official'
  }
}

function normalizePlatforms(value) {
  if (Array.isArray(value)) return value.filter((v) => v !== null && v !== undefined && String(v).trim() !== '').map(String)
  if (value === null || value === undefined || value === '') return []
  return String(value).split(',').map((v) => v.trim()).filter(Boolean)
}

function emptyScope() {
  return { datasetKey: globalDataset(), sku: '', date: '', from: '', to: '', platforms: [] }
}

export function useAskStore() {
  if (store) return store
  if (typeof window !== 'undefined' && window[GLOBAL_KEY]) {
    store = window[GLOBAL_KEY]
    return store
  }

  const req = useChatRequest()
  const router = useRouter()

  // 下一次提问的范围；进行中的请求不读它（读 pendingScope）
  const scope = reactive(emptyScope())
  /** 提交瞬间冻结的范围快照（本次请求的「本次范围」） */
  const pendingScope = ref(null)
  /** 来源引用：source/refId/label 只用于「来自：…」说明，不参与取数 */
  const reference = reactive({ source: '', refId: '', label: '', riskLevel: '' })

  const panelOpen = ref(localStorage.getItem(PANEL_KEY) === '1')
  const draft = ref('')
  const focusTick = ref(0)
  /** 来源页面：浮窗里显示「来自：研判中心」之类的引用说明 */
  const origin = ref('')

  function setPanel(open) {
    panelOpen.value = !!open
    localStorage.setItem(PANEL_KEY, panelOpen.value ? '1' : '0')
    if (panelOpen.value) focusTick.value += 1
  }

  function togglePanel() {
    setPanel(!panelOpen.value)
  }

  function writeScope(next, replace) {
    const base = replace ? emptyScope() : scope
    const merged = {
      datasetKey: next.datasetKey !== undefined ? String(next.datasetKey || '') : base.datasetKey,
      sku: next.sku !== undefined ? String(next.sku ?? '') : base.sku,
      date: next.date !== undefined ? String(next.date ?? '') : base.date,
      from: next.from !== undefined ? String(next.from ?? '') : base.from,
      to: next.to !== undefined ? String(next.to ?? '') : base.to,
      platforms: next.platforms !== undefined ? normalizePlatforms(next.platforms) : base.platforms
    }
    // 数据集兜底始终用全局选择，避免整份替换时把上一个页面的数据集带走
    if (!merged.datasetKey) merged.datasetKey = globalDataset()
    scope.datasetKey = merged.datasetKey
    scope.sku = merged.sku
    scope.date = merged.date
    scope.from = merged.from
    scope.to = merged.to
    scope.platforms = merged.platforms
  }

  /**
   * 页面筛选变化：只合并给出的字段，只影响下一次提问。
   * 请求进行中改这里不会动 pendingScope —— 已提交范围不因筛选变化而变。
   */
  function setScope(next = {}) {
    writeScope(next, false)
  }

  /** 进入新的业务上下文：整份替换，旧字段没给就清空（不残留上一个页面的 sku/日期/平台） */
  function replaceScope(next = {}) {
    writeScope(next, true)
  }

  /** 当前展示的「本次范围」：提交中/进行中用冻结快照，其余用下一次提问的范围 */
  const currentScope = computed(() => {
    if (pendingScope.value && (req.status.value === 'RUNNING' || req.status.value === 'SUBMITTING')) {
      return pendingScope.value
    }
    return { ...scope, platforms: [...(scope.platforms || [])] }
  })

  /** 提问：始终走 V2；范围在提交瞬间整份冻结，之后改筛选不影响本次 */
  async function ask(text, override = {}) {
    const question = String(text ?? draft.value ?? '').trim()
    if (!question) return null
    // 进行中不再发第二个问题（补参另有 supplementing 连点保护）
    if (req.status.value === 'RUNNING' || req.status.value === 'SUBMITTING') return null
    const frozen = {
      datasetKey: override.datasetKey ?? scope.datasetKey,
      sku: override.sku ?? scope.sku,
      date: override.date ?? scope.date,
      from: override.from ?? scope.from,
      to: override.to ?? scope.to,
      platforms: override.platforms !== undefined ? normalizePlatforms(override.platforms) : [...(scope.platforms || [])]
    }
    const context = {
      ...(reference.source ? { source: reference.source } : {}),
      ...(reference.refId ? { refId: reference.refId } : {}),
      ...(reference.label ? { label: reference.label } : {}),
      ...(reference.riskLevel ? { riskLevel: reference.riskLevel } : {}),
      ...(override.context || {})
    }
    draft.value = ''
    pendingScope.value = frozen
    // 会话 id 由 req.ask 写进共享 ref：新建会话时这里才是服务端刚建的那一个
    const id = await req.ask({ question, ...frozen, context, sessionId: sessionId.value || undefined })
    if (id) {
      rememberSession(sessionId.value)
      loadSessions()
    }
    return id
  }

  /**
   * 从研判卡 / 预置问题进入：开窗 + 预填 + 整份替换范围，不自动发请求。
   * 之前的 sku/日期/平台一律清掉：从 A 商品跳到 B 页面还带着 A 的筛选，答案会错得很隐蔽。
   */
  function openWith(prompt, context = {}) {
    replaceScope({
      datasetKey: context.datasetKey,
      sku: context.sku,
      date: context.date,
      from: context.from,
      to: context.to,
      platforms: context.platforms
    })
    reference.source = context.source ? String(context.source) : ''
    reference.refId = context.refId ? String(context.refId) : ''
    reference.riskLevel = context.riskLevel ? String(context.riskLevel) : ''
    reference.label = context.label ? String(context.label) : ''
    origin.value = context.label || context.source || ''
    // 新上下文不沿用上一个任务的输入与草案提示（旧草案对不上新范围）
    draft.value = prompt ? String(prompt) : ''
    req.clearDraft()
    req.draftError.value = ''
    setPanel(true)
  }

  /**
   * 补参（两个入口都只调这一个动作）：复用同一 sessionId + 原任务/原范围，
   * 只补 sku，draftId/draftVersion 原样带回；连点由 supplementing 挡住。
   */
  async function applyCandidate(candidate) {
    const current = req.clarifyDraft.value
    if (!current || req.supplementing.value) return null
    if (req.status.value === 'RUNNING' || req.status.value === 'SUBMITTING') return null
    const value = candidateValue(candidate)
    if (!value) return null
    const base = current.scope || {}
    pendingScope.value = {
      datasetKey: base.datasetKey ?? scope.datasetKey,
      sku: value,
      date: base.date ?? scope.date,
      from: base.from ?? scope.from,
      to: base.to ?? scope.to,
      platforms: normalizePlatforms(base.platforms ?? scope.platforms)
    }
    return req.applyCandidate(candidate)
  }

  /* ---------------- 历史会话（服务端） ---------------- */

  /** 当前会话 id：与 req.sessionId 是同一个 ref，选会话/新建/提交都会改它 */
  const sessionId = req.sessionId
  const sessions = ref([])
  const sessionsTotal = ref(0)
  const sessionsPage = ref(0)
  const sessionsState = ref('IDLE') // IDLE | LOADING | DONE | ERROR
  const sessionsError = ref('')
  const historyState = ref('IDLE') // IDLE | LOADING | DONE | ERROR
  const historyError = ref('')
  const historySession = ref(null)
  const historyHasOlder = ref(false)
  // 会话切换令牌：快速连点时只认最后一次，迟到的响应直接丢掉，避免把 A 的消息写进 B
  let historyToken = 0

  function rememberSession(id) {
    try {
      if (id) localStorage.setItem(SESSION_KEY, String(id))
      else localStorage.removeItem(SESSION_KEY)
    } catch (e) {
      // 隐私模式下 localStorage 会抛错：只是丢了恢复线索，不影响当前会话
    }
  }

  function rememberedSession() {
    try {
      return localStorage.getItem(SESSION_KEY) || ''
    } catch (e) {
      return ''
    }
  }

  /** 历史列表：按最近活动倒序（服务端 updatedAt desc），分页追加 */
  async function loadSessions({ more = false } = {}) {
    if (sessionsState.value === 'LOADING') return
    sessionsState.value = 'LOADING'
    sessionsError.value = ''
    try {
      const page = more ? sessionsPage.value + 1 : 0
      const res = await chatApi.listSessions({ page, size: 20 })
      sessions.value = more ? [...sessions.value, ...res.items] : res.items
      sessionsPage.value = res.page
      sessionsTotal.value = res.total
      sessionsState.value = 'DONE'
    } catch (e) {
      sessionsError.value = e.forbidden ? '无权查看历史会话' : (e.message || '历史会话加载失败')
      sessionsState.value = 'ERROR'
    }
  }

  /**
   * 打开某个历史会话：先把服务端消息合并进共享状态，再决定是否续订进行中的请求。
   * 生成中不切会话——一个 store 只挂一条事件流，切过去会把回答串到别的会话里。
   */
  async function openSession(id, { silent = false } = {}) {
    const target = String(id || '').trim()
    if (!target) return false
    const busy = req.status.value === 'RUNNING' || req.status.value === 'SUBMITTING'
    if (busy && target !== sessionId.value) {
      historyError.value = '正在生成回答，先停止或等它结束再切换会话'
      return false
    }
    const token = ++historyToken
    historyState.value = 'LOADING'
    historyError.value = ''
    try {
      const detail = await chatApi.sessionDetail(target)
      if (token !== historyToken) return false
      const rows = detail.messages || []
      historySession.value = detail.session
      sessionId.value = target
      chatApi.setSessionId(target)
      rememberSession(target)
      req.messages.value = mergeHistory(rows, req.messages.value)
      req.lastSeq.value = 0
      req.error.value = ''
      // 旧草案属于另一个会话里的那次提问，换会话后不能再拿它补参
      req.clearDraft()
      req.draftError.value = ''
      historyState.value = 'DONE'
      historyHasOlder.value = rows.length >= 50
      await resumeRunning(req.messages.value)
      if (!silent) loadSessions()
      return true
    } catch (e) {
      if (token !== historyToken) return false
      historyState.value = 'ERROR'
      historyError.value = e.forbidden
        ? '无权访问该会话'
        : (e.notFound ? '会话不存在或已被删除' : (e.message || '会话内容加载失败'))
      // 线索失效就清掉，否则每次进页面都拿这个打不开的 id 重试
      if (e.forbidden || e.notFound) {
        if (sessionId.value === target) {
          sessionId.value = ''
          chatApi.setSessionId('')
        }
        rememberSession('')
        historySession.value = null
      }
      return false
    }
  }

  /** 更早的消息：按最早一条的服务端 id 向前翻页（不是页码） */
  async function loadOlder() {
    const first = req.messages.value.find((m) => m.fromHistory && m.serverId)
    if (!first || !sessionId.value) return
    const token = ++historyToken
    try {
      const rows = await chatApi.sessionMessages(sessionId.value, { before: first.serverId, size: 50 })
      if (token !== historyToken) return
      const older = mergeHistory(rows, [], { keepLive: false })
      req.messages.value = [...older, ...req.messages.value]
      historyHasOlder.value = rows.length >= 50
      historyError.value = ''
    } catch (e) {
      if (token !== historyToken) return
      historyError.value = e.message || '更早的消息加载失败'
    }
  }

  /**
   * 服务端运行记录恢复：历史里最后一条请求若还没结束，续订同一个 requestId。
   * 只订阅、不重发：重发会让模型再跑一遍，历史和实时就对不上了。
   */
  async function resumeRunning(list) {
    if (!list?.length) return false
    if (req.status.value === 'RUNNING' || req.status.value === 'SUBMITTING') return false
    // 不能只找 assistant 消息：正在生成的那一轮还没写 assistant，只有 user 消息带 requestId
    const last = [...list].reverse().find((m) => m.requestId)
    if (!last) return false
    try {
      const run = await chatApi.detail(last.requestId)
      const state = String(run?.state || run?.status || '').toUpperCase()
      if (!state || ['SUCCEEDED', 'FAILED', 'CANCELLED', 'CANCELED', 'COMPLETED', 'DONE'].includes(state)) return false
      return req.resume(last.requestId, last.role === 'assistant' ? last.id : '')
    } catch (e) {
      // 旧请求查不到（过期/已清理）不算错误：历史消息本身已经能读
      return false
    }
  }

  /**
   * 新建会话：清屏 + 断开当前会话 id。旧会话与消息留在服务端，历史列表里还能打开。
   * 不在这里创建服务端会话：只有第一次提问时才建，避免点一下「新建」就多一条空会话。
   */
  function newSession() {
    if (req.status.value === 'RUNNING' || req.status.value === 'SUBMITTING') {
      historyError.value = '正在生成回答，先停止再新建会话'
      return false
    }
    historyToken += 1
    req.clear()
    chatApi.setSessionId('')
    rememberSession('')
    historySession.value = null
    historyState.value = 'IDLE'
    historyError.value = ''
    historyHasOlder.value = false
    return true
  }

  /** 刷新恢复：优先路由里的 ?session=，其次本地记住的 id；归属由服务端再校验 */
  async function restoreSession(preferred) {
    const fromRoute = String(preferred || '').trim()
    if (fromRoute) {
      if (fromRoute === sessionId.value && req.messages.value.length) return true
      return openSession(fromRoute, { silent: true })
    }
    const saved = rememberedSession()
    if (!saved) return false
    if (saved === sessionId.value && req.messages.value.length) return true
    return openSession(saved, { silent: true })
  }

  /** 展开为完整问答页：换视图，不重新提交（订阅仍由本单例持有） */
  function openFull() {
    setPanel(false)
    if (router.currentRoute.value.path !== '/chat') router.push('/chat')
  }

  store = {
    ...req,
    scope,
    sessionId,
    sessions,
    sessionsTotal,
    sessionsState,
    sessionsError,
    historyState,
    historyError,
    historySession,
    historyHasOlder,
    loadSessions,
    openSession,
    loadOlder,
    newSession,
    restoreSession,
    pendingScope,
    currentScope,
    reference,
    panelOpen,
    draft,
    focusTick,
    origin,
    setPanel,
    togglePanel,
    setScope,
    replaceScope,
    ask,
    applyCandidate,
    openWith,
    openFull
  }
  if (typeof window !== 'undefined') window[GLOBAL_KEY] = store
  return store
}
