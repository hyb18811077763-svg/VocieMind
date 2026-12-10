import { reactive, ref } from 'vue'
import { chatApi, isTerminal, normalizeScope, DRAFT_EXPIRED_MESSAGE } from '@/api/chatApi'
import { candidateValue } from '@/utils/askScope'


/**
 * 「提交后订阅」模型的一次问答生命周期。
 *
 * 关键点（都是为了断线不出错账）：
 * 1. 先 POST 拿 requestId，再订阅事件；POST 与订阅分开，断线才能按 requestId 续上。
 * 2. 事件按 seq 去重：重连后服务端可能重放，同一条 delta 不能追加两次。
 * 3. 重连有上限，仍失败则退化为轮询 GET /{id}（终态查询），绝不重复提交提问。
 * 4. 取消 = 明确告诉服务端停，并把本地状态标 CANCELLED，不再重连。
 *
 * 范围（scope）在这里只做两件事：
 * - 提交时把范围整份写进 ctx / user 消息，之后谁改筛选都改不到这次请求；
 * - 收到后端确认范围（POST 响应 / SSE / GET 详情）时另存 confirmedScope，供 UI 分开显示。
 */

/** 三态条件文案：判不了就写「无法判定」，不猜真假。 */
export const CONDITION_VERDICT = {
  TRUE: { type: 'success', label: '成立' },
  FALSE: { type: 'danger', label: '不成立' },
  UNKNOWN: { type: 'info', label: '无法判定' }
}

export function conditionView(c) {
  const verdict = String(c?.verdict || 'UNKNOWN').toUpperCase()
  return {
    rule: c?.rule || c?.name || '条件',
    reason: c?.reason || '',
    verdict,
    ...(CONDITION_VERDICT[verdict] || CONDITION_VERDICT.UNKNOWN)
  }
}

/** 事件名归一：不同后端肯能叫 delta/token/chunk，这里统一成内部类型。 */
function eventKind(name, data) {
  const n = String(name || data?.event || data?.type || '').toLowerCase()
  if (['accepted', 'queued', 'created', 'started'].includes(n)) return 'started'
  if (['delta', 'token', 'chunk', 'message_delta', 'text'].includes(n)) return 'delta'
  if (['tool', 'tool_call', 'tool_start', 'tool_end'].includes(n)) return 'tool'
  if (['condition', 'conditions'].includes(n)) return 'condition'
  // 后端实际事件名是 clarification_required；旧写法 candidates / missing 一并接住
  if (['clarification', 'clarification_required', 'candidates', 'missing'].includes(n)) return 'clarification'
  if (['scope', 'route_resolved', 'route'].includes(n)) return 'scope'
  if (['completed', 'answer', 'done', 'finished'].includes(n)) return 'completed'
  if (['failed', 'error'].includes(n)) return 'failed'
  if (['cancelled', 'canceled'].includes(n)) return 'cancelled'
  if (['progress', 'stage', 'status'].includes(n)) return 'progress'
  return n || 'message'
}

import { normalizeAnswer } from '@/utils/answer.mjs'

// 历史消息复用同一份归一化（见 utils/answer.mjs）；这里保留再导出，调用方无需改路径
export { normalizeAnswer }

/** 后端确认范围：显式 scope 优先；没有就只在 route_resolved 里按真实字段拼一份。 */
function confirmedScopeOf(payload, kind) {
  const direct = normalizeScope(payload?.scope) || normalizeScope(payload?.answer?.scope)
  if (direct) return direct
  if (kind === 'scope' && payload && (payload.datasetKey || payload.skus)) {
    return normalizeScope({
      datasetKey: payload.datasetKey,
      skus: payload.skus,
      from: payload.startDate,
      to: payload.endDate,
      resolvedBy: payload.task || 'route'
    })
  }
  return null
}

let uidSeed = 0
const uid = (prefix) => `${prefix}-${Date.now().toString(36)}-${(uidSeed += 1)}`

export function useChatRequest() {
  const messages = ref([])
  const status = ref('IDLE') // IDLE | SUBMITTING | RUNNING | DONE | FAILED | CANCELLED
  const error = ref('')
  const lastSeq = ref(0)
  const connection = ref('') // '' | 'connecting' | 'reconnecting' | 'polling' | 'closed'
  const activeId = ref('')
  const requestId = ref('')
  /** 本会话在服务端的 id：继续追问必须写回同一会话；新建会话由 store/clear 显式清空 */
  const sessionId = ref('')
  /** 后端确认范围（可能为 null：后端没回就继续显示提交前范围，不报错） */
  const confirmedScope = ref(null)
  /** 补参草案：{draftId, draftVersion, candidates, missingFields, message, question, scope} */
  const clarifyDraft = ref(null)
  /** 草案过期/版本冲突的中文提示；非空时 UI 必须显示，且不再自动补参 */
  const draftError = ref('')
  /** 补参提交进行中：同一草案连点只认第一次 */
  const supplementing = ref(false)

  let source = null
  let pollTimer = null
  let reconnectTimer = null
  let reconnectCount = 0
  let disposed = false
  let abort = null
  let ctx = null // {requestId, question, context, date, datasetKey, sku, from, to, platforms, scope}
  const seen = new Set()

  function reset() {
    closeSource()
    clearTimers()
    disposeAbort()
    seen.clear()
    lastSeq.value = 0
    connection.value = ''
    activeId.value = ''
    requestId.value = ''
    confirmedScope.value = null
    draftError.value = ''
    ctx = null
  }

  function closeSource() {
    if (source) {
      try {
        source.close()
      } catch (e) {
        // 已关闭
      }
      source = null
    }
  }

  function clearTimers() {
    if (pollTimer) {
      clearInterval(pollTimer)
      pollTimer = null
    }
    if (reconnectTimer) {
      clearTimeout(reconnectTimer)
      reconnectTimer = null
    }
  }

  function disposeAbort() {
    if (abort) {
      try {
        abort.abort()
      } catch (e) {
        // 已中止
      }
      abort = null
    }
  }

  function assistantMessage() {
    return messages.value.find((m) => m.role === 'assistant' && m.id === activeId.value)
  }

  function ensureAssistant() {
    let msg = assistantMessage()
    if (!msg) {
      msg = reactive({
        id: activeId.value,
        role: 'assistant',
        status: 'RUNNING',
        text: '',
        conclusion: '',
        sections: [],
        conditions: [],
        candidates: [],
        metrics: [],
        evidence: [],
        charts: [],
        tools: [],
        stage: '',
        dataStatus: '',
        dataStatusReasons: [],
        seq: 0,
        mode: ctx?.mode || 'V2',
        // 这次回答对应的范围快照：判读时能看出「答的是哪个范围」，与页面当前筛选无关
        scope: ctx?.scope ? { ...ctx.scope } : null
      })
      messages.value.push(msg)
    }
    return msg
  }

  /**
   * 收下草案：后端把草案放在 clarification（answer 里也有一份）。
   * 只保存后端返回的凭据（draftId/version），不自己编字段。
   */
  function captureDraft(payload) {
    // 三种真实形状：clarification 事件（字段在顶层）、completed/answer 里嵌 clarification、
    // 以及 answer 本身带 draftId 的旧写法
    const c = payload?.clarification || payload?.answer?.clarification
      || (payload?.draftId ? payload : null)
    if (!c || !c.draftId) return null
    const list = Array.isArray(c.candidates)
      ? c.candidates
      : (Array.isArray(payload?.candidates)
        ? payload.candidates
        : (Array.isArray(payload?.answer?.candidates) ? payload.answer.candidates : []))
    clarifyDraft.value = {
      draftId: String(c.draftId),
      draftVersion: Number(c.version ?? c.draftVersion ?? 1),
      candidates: list,
      missingFields: Array.isArray(c.missingFields)
        ? c.missingFields
        : (Array.isArray(c.missingItems) ? c.missingItems : []),
      message: c.message || '',
      // 原任务与原范围：补参提交要沿用同一问题、同一 from/to/platforms，只补 sku
      question: ctx?.question || '',
      context: ctx?.context || null,
      scope: ctx?.scope ? { ...ctx.scope, platforms: [...(ctx.scope.platforms || [])] } : null
    }
    draftError.value = ''
    return clarifyDraft.value
  }

  function clearDraft() {
    clarifyDraft.value = null
  }

  /** 单个事件处理：seq 去重 → 合并到当前助手消息 */
  function applyEvent(kind, data) {
    const msg = ensureAssistant()
    const seqValue = data?.seq ?? data?.sequence ?? null
    if (seqValue !== null && seqValue !== undefined) {
      const n = Number(seqValue)
      if (Number.isFinite(n)) {
        if (seen.has(n)) return
        seen.add(n)
        if (n > lastSeq.value) lastSeq.value = n
        msg.seq = lastSeq.value
      }
    }
    // 后端确认范围优先于提交前范围；没有就保持 null，UI 不报错
    const confirmed = confirmedScopeOf(data, kind)
    if (confirmed) {
      confirmedScope.value = confirmed
      // 实时卡片从收到 route_resolved/scope 起就显示后端已确认范围，不必等 completed 再回填。
      msg.confirmedScope = confirmed
    }
    switch (kind) {
      case 'started':
        msg.stage = data?.stage || '已受理'
        status.value = 'RUNNING'
        break
      case 'progress':
        msg.stage = data?.stage || data?.message || msg.stage
        if (data?.state && isTerminal(data.state)) msg.stage = String(data.state)
        break
      case 'scope':
        if (data?.task) msg.stage = msg.stage || `已锁定范围（${data.task}）`
        break
      case 'delta': {
        const delta = data?.delta ?? data?.text ?? data?.content ?? ''
        if (delta) msg.text += String(delta)
        break
      }
      case 'tool': {
        const name = data?.tool || data?.name || data?.toolName
        if (name) {
          const exist = msg.tools.find((t) => t.name === name && t.status === 'RUNNING')
          const entry = exist || { name, status: 'RUNNING', elapsedMs: null, reason: '' }
          entry.status = data?.status || entry.status
          entry.elapsedMs = data?.elapsedMs ?? entry.elapsedMs
          entry.reason = data?.reason || entry.reason
          if (!exist) msg.tools.push(entry)
          if (data?.status === 'OK' || data?.status === 'FAILED') entry.status = data.status
        }
        break
      }
      case 'condition': {
        const list = Array.isArray(data?.conditions) ? data.conditions : [data]
        list.filter((c) => c && (c.rule || c.name)).forEach((c) => {
          const view = conditionView(c)
          const idx = msg.conditions.findIndex((x) => x.rule === view.rule)
          if (idx >= 0) msg.conditions.splice(idx, 1, view)
          else msg.conditions.push(view)
        })
        break
      }
      case 'clarification': {
        const saved = captureDraft(data)
        const list = saved?.candidates || data?.candidates || data?.options || []
        if (Array.isArray(list)) msg.candidates = list
        if (data?.message && !msg.conclusion) msg.conclusion = data.message
        msg.status = 'OK'
        status.value = 'DONE'
        msg.stage = ''
        closeSource()
        clearTimers()
        break
      }
      case 'completed': {
        // 整份回执里才有 trusted.chartSeries；只传 answer 会把图丢掉
        const answer = normalizeAnswer(data)
        msg.conclusion = answer.conclusion || msg.text
        msg.sections = answer.sections
        msg.conditions = answer.conditions.length ? answer.conditions.map(conditionView) : msg.conditions
        // 终态里 candidates 为空不代表不需要确认：流里已经推送过的候选要保留（缺参提示不能凭空消失）
        if (answer.candidates.length) msg.candidates = answer.candidates
        msg.metrics = answer.metrics.length ? answer.metrics : msg.metrics
        msg.evidence = answer.evidence.length ? answer.evidence : msg.evidence
        msg.charts = answer.charts
        msg.dataStatus = answer.dataStatus
        msg.dataStatusReasons = answer.dataStatusReasons
        msg.demoSource = answer.demoSource === true
        msg.partial = answer.partial === true
        msg.deliveryStatus = answer.deliveryStatus
        msg.missingItems = answer.missingItems
        // 后端确认的取数窗口（G2 冻结后实际用的起止）：卡片底部「查询范围」用它，
        // 只留两个日期，不把整份 raw 挂在消息上（raw 里还有证据/工具明细）
        const ws = answer.raw?.windowStart || answer.raw?.windowEnd ? answer.raw : null
        if (ws) msg.confirmedWindow = { from: ws.windowStart || '', to: ws.windowEnd || '' }
        // 后端确认过的整份范围（含 skus / confirmed 标记）在 answer.answer.scope 里，
        // 卡片上的「后端按问句确认为 …」就是拿它跟提交范围比的
        const confirmed = answer.raw?.answer?.scope || answer.raw?.scope
        if (confirmed) msg.confirmedScope = confirmed
        if (answer.raw?.tools && Array.isArray(answer.raw.tools)) {
          msg.tools = answer.raw.tools.map((t) => ({
            name: t.name || t.tool,
            status: t.status || 'OK',
            elapsedMs: t.elapsedMs ?? null,
            reason: t.reason || ''
          }))
        }
        // 终态里也可能带草案（clarification 是本轮唯一产出）
        captureDraft(data)
        msg.status = 'OK'
        status.value = 'DONE'
        msg.stage = ''
        closeSource()
        clearTimers()
        break
      }
      case 'failed': {
        msg.status = 'FAILED'
        msg.conclusion = data?.message || data?.reason || '生成失败'
        status.value = 'FAILED'
        error.value = msg.conclusion
        closeSource()
        clearTimers()
        break
      }
      case 'cancelled': {
        msg.status = 'CANCELLED'
        msg.conclusion = msg.conclusion || '已取消本轮生成'
        status.value = 'CANCELLED'
        closeSource()
        clearTimers()
        break
      }
      default:
        if (data?.text && typeof data.text === 'string') msg.text += data.text
        break
    }
  }

  /** 轮询兜底：事件流重连失败时，只查终态，不重复发问 */
  function startPolling() {
    if (pollTimer || !ctx) return
    connection.value = 'polling'
    let ticks = 0
    pollTimer = setInterval(async () => {
      ticks += 1
      if (disposed || !ctx) return
      if (ticks > 150) {
        clearTimers()
        status.value = 'FAILED'
        error.value = '长时间没有拿到结果，请稍后重试'
        return
      }
      try {
        const data = await chatApi.detail(ctx.requestId)
        const state = data?.state || data?.status
        const msg = ensureAssistant()
        if (data?.stage) msg.stage = data.stage
        if (data?.scope) confirmedScope.value = data.scope
        if (state && isTerminal(state)) {
          if (data.answer) applyEvent('completed', { answer: data.answer, scope: data.scope })
          else if (String(state).toUpperCase() === 'FAILED') applyEvent('failed', data)
          else if (String(state).toUpperCase().startsWith('CANCEL')) applyEvent('cancelled', data)
          else applyEvent('completed', data)
        }
      } catch (e) {
        if (e?.canceled) return
        // 单次失败不立刻放弃，交给重试次数兜底
      }
    }, 2000)
  }

  /** SSE 订阅（含断线重连，用 seq 续传） */
  function subscribe() {
    if (!ctx || disposed) return
    closeSource()
    if (typeof window === 'undefined' || typeof window.EventSource !== 'function') {
      startPolling()
      return
    }
    connection.value = 'connecting'
    const url = chatApi.eventsUrl(ctx.requestId, lastSeq.value)
    let failed = false
    try {
      source = new window.EventSource(url)
    } catch (e) {
      startPolling()
      return
    }
    const handle = (name) => (event) => {
      let data = {}
      try {
        data = event?.data ? JSON.parse(event.data) : {}
      } catch (e) {
        data = { text: event?.data || '' }
      }
      applyEvent(eventKind(name, data), data)
    }
    // 命名事件 + 默认 message 都接：后端可能只发 data 不发 event
    const names = ['started', 'progress', 'route_resolved', 'delta', 'tool', 'condition',
      'clarification_required', 'candidates', 'completed', 'failed', 'cancelled']
    names.forEach((n) => source.addEventListener(n, handle(n)))
    source.onmessage = handle('')
    source.onopen = () => {
      connection.value = ''
      reconnectCount = 0
    }
    source.onerror = () => {
      if (failed || disposed) return
      failed = true
      closeSource()
      if (status.value !== 'RUNNING') return
      reconnectCount += 1
      if (reconnectCount <= 5) {
        connection.value = 'reconnecting'
        const wait = Math.min(800 * reconnectCount, 4000)
        reconnectTimer = setTimeout(() => {
          reconnectTimer = null
          subscribe()
        }, wait)
      } else {
        startPolling()
      }
    }
  }

  let lastAsk = null

  /**
   * 提问：POST 拿 requestId → 订阅。
   *
   * 范围（数据集/商品/平台/日期区间）在调用瞬间整份拷进 ctx 和 user 消息：
   * 请求进行中页面再改筛选，也改不到这次已提交的范围。
   * draftId/draftVersion 只有补参才带；带上了就是「领取草案」，服务端只成功一次。
   */
  async function ask({ question, context, date, datasetKey, sku, from, to, platforms,
    draftId, draftVersion, sessionId: explicitSessionId } = {}) {
    const text = String(question || '').trim()
    if (!text) return null
    // 已有请求在跑就不再发第二个（补参的连点由 applyCandidate 的 supplementing 挡住）
    if (status.value === 'RUNNING' || status.value === 'SUBMITTING') return null
    // 会话 id 一律用调用时的快照：ask 期间 store 切会话也不能把这次提交写到别的会话里
    const targetSession = String(explicitSessionId || sessionId.value || '').trim()
    const scope = {
      datasetKey: datasetKey || '',
      sku: sku || '',
      date: date || '',
      from: from || '',
      to: to || '',
      platforms: Array.isArray(platforms) ? platforms.filter(Boolean).map(String) : []
    }
    reset()
    error.value = ''
    status.value = 'SUBMITTING'
    lastAsk = { question: text, context, ...scope, draftId, draftVersion }
    // 先把消息对象抓住：POST 回来之后要把 requestId 换成服务端那个，
    // 否则卡片按「前一条 user 消息的 requestId」回查范围会拿客户端临时 id 去打 404
    const userMsg = reactive({
      id: uid('u'),
      role: 'user',
      text,
      createdAt: Date.now(),
      // requestId 挂在 user 消息上：历史与实时合并时按「请求 + 角色」判重，
      // 否则回到同一个会话会把刚问的这句再显示一遍
      requestId: requestId.value,
      scope: { ...scope, platforms: [...scope.platforms] }
    })
    messages.value.push(userMsg)
    activeId.value = uid('a')
    const placeholder = ensureAssistant()
    placeholder.stage = '提交中'
    requestId.value = uid('req')
    try {
      const submitted = await chatApi.submit({
        question: text,
        requestId: requestId.value,
        datasetKey: scope.datasetKey,
        sku: scope.sku,
        date: scope.date,
        from: scope.from,
        to: scope.to,
        platforms: scope.platforms,
        context,
        draftId,
        draftVersion,
        sessionId: targetSession
      })
      const frozen = { ...scope, platforms: [...scope.platforms] }
      // 服务端回的会话就是后续追问要写回的会话（新建会话时才会在这里从空变成新 id）
      if (submitted.sessionId) sessionId.value = String(submitted.sessionId)
      ctx = { requestId: submitted.requestId, question: text, context, ...frozen, scope: frozen, mode: 'V2' }
      if (submitted.scope) confirmedScope.value = submitted.scope
      // 新任务提交成功 = 旧草案已作废（服务端也会 discard）
      clarifyDraft.value = null
      requestId.value = submitted.requestId
      userMsg.requestId = submitted.requestId
      placeholder.requestId = submitted.requestId
      lastSeq.value = 0
      status.value = 'RUNNING'
      placeholder.stage = '已受理，等待结果'
      subscribe()
      return submitted.requestId
    } catch (e) {
      if (e?.canceled) {
        status.value = 'IDLE'
        return null
      }
      placeholder.status = 'FAILED'
      placeholder.conclusion = e.message || '提交失败'
      placeholder.v2Unavailable = !!e.v2Unavailable
      if (e?.draftConflict) {
        // 草案过期/版本冲突：清掉草案 + 明确中文提示；retry 也不该再拿旧草案重发
        clarifyDraft.value = null
        draftError.value = e.message || DRAFT_EXPIRED_MESSAGE
        placeholder.retryable = false
        placeholder.draftConflict = true
        lastAsk = null
      } else {
        placeholder.retryable = true
      }
      status.value = 'FAILED'
      error.value = placeholder.conclusion
      return null
    }
  }

  /**
   * 点候选补参：复用同一 sessionId，新 requestId，只补 sku，
   * 原 from/to/platforms/datasetKey 与 draftId/draftVersion 原样带回。
   */
  async function applyCandidate(candidate) {
    if (supplementing.value) return null
    const current = clarifyDraft.value
    if (!current) return null
    const value = candidateValue(candidate)
    if (!value) return null
    // 先置忙再 await：两次快速点击时第二次在这里就被挡住
    supplementing.value = true
    draftError.value = ''
    try {
      const id = await ask({
        question: current.question || '继续分析',
        context: current.context || undefined,
        datasetKey: current.scope?.datasetKey,
        date: current.scope?.date,
        sku: value,
        from: current.scope?.from,
        to: current.scope?.to,
        platforms: current.scope?.platforms,
        draftId: current.draftId,
        draftVersion: current.draftVersion
      })
      return id
    } finally {
      supplementing.value = false
    }
  }

  /** 重试：沿用同一个提问与范围，换新 requestId 重新提交（不重放旧事件） */
  async function retry() {
    if (!lastAsk) return null
    return ask({ ...lastAsk })
  }

  /** 取消：告知服务端 + 本地收口，绝不再重连 */
  async function cancel() {
    const target = ctx
    closeSource()
    clearTimers()
    disposeAbort()
    if (!target) {
      status.value = 'IDLE'
      return
    }
    const msg = assistantMessage()
    if (msg && msg.status === 'RUNNING') {
      msg.status = 'CANCELLED'
      if (!msg.conclusion) msg.conclusion = '已取消本轮生成'
    }
    status.value = 'CANCELLED'
    try {
      await chatApi.cancel({ requestId: target.requestId })
    } catch (e) {
      // 取消失败不改变本地结论：已经停了就别再装还在跑
    }
  }

  /** 新建会话：清屏 + 断开当前会话 id（服务端旧会话与消息不动，历史列表里还在） */
  function clear() {
    reset()
    messages.value = []
    status.value = 'IDLE'
    error.value = ''
    clarifyDraft.value = null
    draftError.value = ''
    sessionId.value = ''
  }

  /**
   * 刷新后接回一个仍在生成的请求：只重新订阅同一个 requestId，绝不重发提问。
   * assistantId 是历史里对应的那条助手消息，事件要合并进它，而不是新开一张卡。
   */
  function resume(targetRequestId, assistantId) {
    const id = String(targetRequestId || '').trim()
    if (!id) return false
    if (status.value === 'RUNNING' || status.value === 'SUBMITTING') return false
    reset()
    requestId.value = id
    activeId.value = String(assistantId || '').trim() || uid('a')
    ctx = { requestId: id, question: '', mode: 'V2' }
    if (!assistantMessage()) {
      ensureAssistant()
    }
    const msg = assistantMessage()
    if (msg && (!msg.status || msg.status === 'OK')) msg.status = 'RUNNING'
    status.value = 'RUNNING'
    subscribe()
    return true
  }

  function dispose() {
    disposed = true
    closeSource()
    clearTimers()
    disposeAbort()
  }

  return {
    messages,
    status,
    error,
    lastSeq,
    connection,
    activeId,
    requestId,
    sessionId,
    confirmedScope,
    clarifyDraft,
    draftError,
    supplementing,
    ask,
    applyCandidate,
    retry,
    cancel,
    clear,
    resume,
    clearDraft,
    dispose,
    canRetry: () => !!lastAsk
  }
}
