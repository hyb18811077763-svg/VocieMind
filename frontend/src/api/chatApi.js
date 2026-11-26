import axios from 'axios'
import { adminHeaders } from './index'
import { friendlyMessage } from './queryApi'

/**
 * 问答 V2：提交后订阅事件（POST 拿 requestId → SSE 订阅）。
 *
 * 为什么不是「POST 直接流式返回」：断线后无法续传，也没法用 requestId 幂等重放。
 * 这里 POST 只负责建请求，事件用独立连接订阅，断线重连带 after 序号，服务端只补发后面的。
 *
 * 正式界面只走 V2。旧会话流 / 旧单轮接口保留导出给独立兼容调用方，
 * 但本文件与所有页面都不会自动降级过去：契约缺失时把错误交给 UI 显示 + 可控重试，
 * 否则同一问题会被两条链路各跑一次模型。
 */
const chatHttp = axios.create({ baseURL: '/api', timeout: 30000 })

chatHttp.interceptors.request.use((config) => {
  config.headers = { ...(config.headers || {}), ...adminHeaders() }
  return config
})

/** 草案类冲突：重发不会成功，只能让用户重新确认范围（前端不得自动再发一次新任务）。 */
export const DRAFT_ERROR_CODES = ['DRAFT_EXPIRED', 'DRAFT_VERSION_MISMATCH', 'DRAFT_NOT_FOUND']
export const DRAFT_EXPIRED_MESSAGE = '补参草案已过期，请重新确认查询范围'

function unwrap(res) {
  const body = res?.data
  if (body && body.code === 0) return body.data
  const err = new Error(body?.message || '接口返回异常')
  err.bizCode = body?.code
  throw err
}

/** 出错时的原始业务消息（后端把稳定错误码写在 message 前缀里：`DRAFT_EXPIRED: ...`） */
function rawMessage(error) {
  const body = error?.response?.data
  const nested = body?.data
  return String(body?.message || nested?.message || nested?.code || error?.message || '')
}

/** 从 409 响应里识别草案错误码；识别不到返回空串（按普通错误处理）。 */
function draftCodeOf(error) {
  if (Number(error?.response?.status) !== 409) return ''
  const text = rawMessage(error)
  const hit = DRAFT_ERROR_CODES.find((code) => text.includes(code))
  return hit || ''
}

function normalizeError(error, fallback = '问答服务暂不可用') {
  if (error?.name === 'CanceledError' || error?.code === 'ERR_CANCELED') {
    const e = new Error('已取消')
    e.canceled = true
    return e
  }
  const status = error?.response?.status
  const draftCode = draftCodeOf(error)
  // 草案冲突改成一句可操作的中文：用户要做的是「重新确认范围」，不是读后端错误码
  const err = new Error(draftCode ? DRAFT_EXPIRED_MESSAGE : friendlyMessage(error, fallback))
  err.status = status
  err.bizCode = error?.response?.data?.code ?? error?.bizCode
  err.draftCode = draftCode
  err.draftConflict = !!draftCode
  // 契约缺失（后端没部署 V2）单独标出来：页面提示「V2 不可用」而不是泛化的网络错误
  err.v2Unavailable = status === 404 || status === 405 || status === 501
  return err
}

/**
 * 后端确认范围（POST 响应 / GET 详情 / SSE 终态都可能有）。
 * 字段名以后端为准：datasetKey, skus[], platforms[], from, to, timezone, resolvedBy。
 * 只保留出现过的字段；一个都没有就返回 null，UI 继续用提交前范围，不报错。
 */
export function normalizeScope(raw) {
  if (!raw || typeof raw !== 'object') return null
  const out = {}
  if (raw.datasetKey) out.datasetKey = String(raw.datasetKey)
  const skus = raw.skus ?? (raw.sku ? [raw.sku] : [])
  if (Array.isArray(skus) && skus.length) out.skus = skus.filter(Boolean).map(String)
  if (Array.isArray(raw.platforms) && raw.platforms.length) out.platforms = raw.platforms.filter(Boolean).map(String)
  // 后端两条链路字段名不同：提交前是 from/to，回答里的 scope 是 startDate/endDate。
  // 不兼容就会「已确认范围」只剩数据集和 SKU，用户看不出这次到底查了哪几天。
  if (raw.from) out.from = String(raw.from)
  if (raw.to) out.to = String(raw.to)
  if (!out.from && raw.startDate) out.from = String(raw.startDate)
  if (!out.to && raw.endDate) out.to = String(raw.endDate)
  if (raw.date) out.date = String(raw.date)
  if (raw.timezone) out.timezone = String(raw.timezone)
  if (raw.resolvedBy) out.resolvedBy = String(raw.resolvedBy)
  return Object.keys(out).length ? out : null
}

export const TERMINAL_STATES = ['SUCCEEDED', 'FAILED', 'CANCELLED', 'CANCELED', 'COMPLETED', 'DONE']

export function isTerminal(state) {
  return TERMINAL_STATES.includes(String(state || '').toUpperCase())
}

/**
 * 服务端会话：V2 提交要求 sessionId 属于当前访问者，且消息写回原会话表。
 *
 * 这里只保存「当前会话」，由 useAskStore 显式 setSessionId 决定：
 * 选历史会话、新建会话、刷新恢复都走同一个入口。模块自己绝不偷偷换会话，
 * 否则「继续追问」会被写进另一个会话，历史里就找不到这段对话了。
 */
let sessionIdCache = ''

/** 会话类接口的错误：403/404 要说清是权限还是会话不存在，不能混成网络错误 */
function sessionError(error, fallback) {
  const err = normalizeError(error, fallback)
  if (Number(err.status) === 403) err.forbidden = true
  if (Number(err.status) === 404) err.notFound = true
  return err
}

function parseSubmit(data, fallbackSessionId) {
  const d = data || {}
  const id = d.requestId || d.id || d.request?.id
  if (!id) throw new Error('提交成功但未返回 requestId')
  return {
    requestId: String(id),
    sessionId: String(d.sessionId || d.request?.sessionId || fallbackSessionId || ''),
    state: d.state || d.status || 'QUEUED',
    // 后端确认范围：可能挂在 data.scope，也可能挂在 data.request.scope
    scope: normalizeScope(d.scope || d.request?.scope) || null
  }
}

export const chatApi = {
  /** 显式指定当前会话（选历史 / 新建 / 刷新恢复都从这里进，模块不再自己换会话） */
  setSessionId(id) {
    sessionIdCache = String(id || '').trim()
    return sessionIdCache
  },

  currentSessionId() {
    return sessionIdCache
  },

  /** 新建一个服务端会话（只在用户明确「新建会话」后第一次提问时调用） */
  async createSession(context) {
    try {
      const data = unwrap(await chatHttp.post('/ai/sessions', context && Object.keys(context).length ? { context } : {})) || {}
      const id = data?.id || data?.sessionId || data?.session?.id
      if (!id) throw new Error('会话创建失败：未返回 sessionId')
      sessionIdCache = String(id)
      return data
    } catch (e) {
      throw normalizeError(e, '问答会话创建失败')
    }
  },

  /** 历史会话列表：后端按最近活动倒序（updatedAt desc），分页从 0 开始 */
  async listSessions({ page = 0, size = 20 } = {}) {
    try {
      const data = unwrap(await chatHttp.get('/ai/sessions', { params: { page, size } })) || {}
      return {
        items: Array.isArray(data.items) ? data.items : [],
        page: Number(data.page || 0),
        size: Number(data.size || size),
        total: Number(data.total || 0)
      }
    } catch (e) {
      throw sessionError(e, '历史会话加载失败')
    }
  },

  /** 会话详情：{session, messages}（后端已按时间正序返回最近 50 条） */
  async sessionDetail(id) {
    try {
      const data = unwrap(await chatHttp.get(`/ai/sessions/${id}`)) || {}
      return {
        session: data.session || null,
        messages: Array.isArray(data.messages) ? data.messages : []
      }
    } catch (e) {
      throw sessionError(e, '会话内容加载失败')
    }
  },

  /** 更早的消息：before = 当前最早一条消息 id（游标分页，不是页码） */
  async sessionMessages(id, { before, size = 50 } = {}) {
    try {
      const params = { size }
      if (before) params.before = before
      const data = unwrap(await chatHttp.get(`/ai/sessions/${id}/messages`, { params })) || []
      return Array.isArray(data) ? data : []
    } catch (e) {
      throw sessionError(e, '更早的消息加载失败')
    }
  },

  /**
   * 取（或新建）当前访问者的会话；并发调用共用同一个 pending Promise，避免建出两个会话。
   * 建会话时把首问带上：后端用它做标题，否则历史列表里每条都叫「新会话」，等于没有列表。
   */
  ensureSession(firstQuestion) {
    if (sessionIdCache) return Promise.resolve(sessionIdCache)
    if (!sessionPending) {
      const seed = String(firstQuestion || '').trim()
      sessionPending = chatHttp.post('/ai/sessions', seed ? { firstQuestion: seed } : {})
        .then(unwrap)
        .then((data) => {
          const id = data?.id || data?.sessionId || data?.session?.id
          if (!id) throw new Error('会话创建失败：未返回 sessionId')
          sessionIdCache = String(id)
          return sessionIdCache
        })
        .catch((e) => {
          throw normalizeError(e, '问答会话创建失败')
        })
        .finally(() => {
          sessionPending = null
        })
    }
    return sessionPending
  },

  /**
   * 提交一次提问（只用 V2）。
   *
   * 范围字段分两套，都按「有才传」处理：
   * - date 是单日（兼容老页面）；
   * - from/to 是区间（含端点），platforms 是页面明确勾选的平台（空 = 不限）。
   * 空字符串不提交：后端把空串当值会让「没选」变成「选了空」，口径就错了。
   *
   * @param {{question:string, requestId:string, datasetKey?:string, sku?:string, date?:string,
   *          from?:string, to?:string, platforms?:string[], context?:object,
   *          draftId?:string, draftVersion?:number, locale?:string}} input
   * @returns {Promise<{requestId:string, sessionId:string, state:string, scope:object|null}>}
   */
  async submit({ question, requestId, datasetKey, sku, date, from, to, platforms, context,
    draftId, draftVersion, locale, sessionId }) {
    const scopedPlatforms = Array.isArray(platforms)
      ? platforms.filter((p) => p !== null && p !== undefined && String(p).trim() !== '')
      : []
    const version = Number(draftVersion)
    // 显式给了会话（在历史会话里追问）就一律用它：只有「新建会话」才允许服务端再建一个
    const explicitSession = String(sessionId || '').trim()
    // 只选了「单日」时必须显式发成 from=to=该日：
    // 后端把孤零零的 date 按「截至该日的 7 天窗」解释（AiRequestService.intentOf），
    // 于是 11-04 会变成 10-29~11-04，数据集从 11-01 起就直接报「超出数据集区间」。
    // 摘要写的是哪一天，提交就必须是那一天。
    const day = String(date || '').trim()
    const explicitFrom = from || (day && !to ? day : '')
    const explicitTo = to || (day && !from ? day : '')
    const body = {
      sessionId: explicitSession || await chatApi.ensureSession(question),
      requestId,
      question,
      locale: locale || undefined,
      datasetKey: datasetKey || undefined,
      sku: sku || undefined,
      date: date || undefined,
      // 区间/平台：没给就不传键，绝不传空串
      from: explicitFrom || undefined,
      to: explicitTo || undefined,
      platforms: scopedPlatforms.length ? scopedPlatforms.map(String) : undefined,
      context: context && Object.keys(context).length ? context : undefined,
      draftId: draftId || undefined,
      draftVersion: Number.isFinite(version) ? version : undefined
    }
    try {
      const data = unwrap(await chatHttp.post('/ai/requests', body)) || {}
      return parseSubmit(data, body.sessionId)
    } catch (e) {
      if (Number(e?.response?.status) === 404) {
        // 显式选的会话没了/被删了：不能偷偷换一个会话把追问写进去，
        // 只能如实报「会话不存在」，由页面清掉失效线索并提示新建会话。
        if (explicitSession) {
          const err = normalizeError(e, '该会话已不存在或无权访问，请新建会话')
          err.sessionMissing = true
          err.message = '该会话已不存在或无权访问，请新建会话'
          throw err
        }
        // 否则是缓存的会话过期：清缓存重建一次，仍用同一个 requestId（服务端幂等，不会跑两次模型）
        if (sessionIdCache) {
          sessionIdCache = ''
          body.sessionId = await chatApi.ensureSession()
          try {
            const data = unwrap(await chatHttp.post('/ai/requests', body)) || {}
            return parseSubmit(data, body.sessionId)
          } catch (e2) {
            throw normalizeError(e2)
          }
        }
      }
      throw normalizeError(e)
    }
  },

  /** 查询请求终态（断线恢复兜底）；data.scope 是后端确认范围（若有） */
  async detail(requestId) {
    const res = await chatHttp.get(`/ai/requests/${requestId}`)
    const data = unwrap(res) || {}
    return { ...data, scope: normalizeScope(data.scope) || null }
  },

  /** 取消 */
  async cancel({ requestId }) {
    const res = await chatHttp.post(`/ai/requests/${requestId}/cancel`, {})
    return unwrap(res)
  },

  /** SSE 订阅地址（after=已收到的最大 seq，服务端只补发其后的） */
  eventsUrl(requestId, after = 0) {
    const qs = after > 0 ? `?after=${after}` : ''
    return `/api/ai/requests/${requestId}/events${qs}`
  },

  /* ---- 以下仅供独立兼容调用方，正式页面不调用（切换入口重复运行模型的风险由页面约束） ---- */
  legacyStreamUrl(sessionId) {
    return `/api/ai/sessions/${sessionId}/messages/stream`
  }
}

let sessionPending = null

export function resetChatSession() {
  sessionIdCache = ''
}

export default chatApi
