import { reactive } from 'vue'
import { normalizeAnswer, conditionView } from '@/composables/useChatRequest'
import { normalizeScope } from '@/api/chatApi'

/**
 * 服务端会话消息 → 页面消息模型。
 *
 * 为什么要有这一层：服务端存的是 USER {text,date} 与 ASSISTANT {text,answer,provider}，
 * 页面卡片要的是 conclusion / sections / conditions / evidence… 直接塞进去只会渲染成空白卡片。
 * 这里复用实时链路同一个 normalizeAnswer，历史与实时才不会出现「同一段回答两种样子」。
 *
 * 老记录缺字段是常态（早期消息没有 scope、没有 evidence、metrics 还是对象），一律给默认值，
 * 不因为一条旧消息抛错把整个历史挡住。
 */

function whenText(value) {
  const d = value ? new Date(value) : null
  if (!d || Number.isNaN(d.getTime())) return ''
  const now = new Date()
  const pad = (n) => String(n).padStart(2, '0')
  const hm = `${pad(d.getHours())}:${pad(d.getMinutes())}`
  const sameDay = d.toDateString() === now.toDateString()
  if (sameDay) return `今天 ${hm}`
  const yesterday = new Date(now.getTime() - 86400000)
  if (d.toDateString() === yesterday.toDateString()) return `昨天 ${hm}`
  return `${d.getMonth() + 1}-${pad(d.getDate())} ${hm}`
}

export { whenText }

export function toUiMessage(message) {
  if (!message || !message.id) return null
  const role = String(message.role || '').toLowerCase()
  const content = message.content || {}
  const createdAt = message.createdAt || ''
  if (role === 'user') {
    return reactive({
      id: `srv-${message.id}`,
      serverId: message.id,
      requestId: message.requestId || '',
      role: 'user',
      text: content.text || content.question || '',
      scope: normalizeScope(content.scope) || null,
      createdAt: Date.parse(createdAt) || 0,
      when: whenText(createdAt),
      fromHistory: true
    })
  }
  const answer = normalizeAnswer(content)
  const scope = normalizeScope(answer.raw?.scope) || normalizeScope(content.scope) || null
  return reactive({
    id: `srv-${message.id}`,
    serverId: message.id,
    requestId: message.requestId || '',
    role: 'assistant',
    // 历史里的回答都是终态；失败/取消消息由后端写入 status/errorCode，刷新后仍要保留。
    status: content.status || 'OK',
    errorCode: content.errorCode || '',
    retryable: content.retryable === true,
    text: content.text || '',
    conclusion: answer.conclusion,
    sections: answer.sections,
    conditions: (answer.conditions || []).map(conditionView),
    candidates: answer.candidates,
    // 归一化已经把老回答的 {key:value} 映射与 evidencePoints 转成数组，这里直接用
    metrics: answer.metrics,
    evidence: answer.evidence,
    charts: answer.charts,
    tools: [],
    stage: '',
    dataStatus: answer.dataStatus,
    dataStatusReasons: answer.dataStatusReasons,
    demoSource: answer.demoSource === true,
    partial: answer.partial === true,
    deliveryStatus: answer.deliveryStatus,
    missingItems: answer.missingItems,
    seq: 0,
    mode: 'V2',
    scope,
    createdAt: Date.parse(createdAt) || 0,
    when: whenText(createdAt),
    fromHistory: true,
    provider: content.provider || ''
  })
}

/**
 * 历史 + 实时合并。
 *
 * 规则只有一条：同一 requestId 的同角色消息只留服务端那条（服务端是事实来源），
 * 但还没写进服务端的实时尾部（刚提交、正在生成）必须保留，否则切换视图会把正在跑的回答弄丢。
 * 不按文本去重：两个不同问题可以完全同字。
 */
export function mergeHistory(serverMessages, liveMessages, { keepLive = true } = {}) {
  const history = (serverMessages || []).map(toUiMessage).filter(Boolean)
  if (!keepLive) return history
  const seen = new Set(history.map((m) => `${m.requestId || m.id}|${m.role}`))
  const tail = (liveMessages || []).filter((m) => {
    const key = `${m.requestId || m.id}|${m.role}`
    if (seen.has(key)) return false
    // 只有「还在进行 / 失败待重试」的实时消息值得保留，已完成的一定已在服务端
    return m.status === 'RUNNING' || m.status === 'FAILED' || m.status === 'CANCELLED' || m.pending
  })
  return [...history, ...tail]
}
