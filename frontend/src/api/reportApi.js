import axios from 'axios'
import { accessIdentityHeaders } from './index'
import { friendlyMessage } from './queryApi'

/**
 * 报告中心客户端。
 *
 * 版本正文与文件走 L8 新契约（/api/reports/versions/{id} 与 .../file）；
 * 列表与版本历史仍复用已有已发布记录接口（recordId 为键）。
 * 新契约未就绪时（404/405）自动降级到旧接口并把 fileStatus 标成 UNKNOWN，
 * 页面上明确写「文件状态接口未就绪」，而不是报错或假装 READY。
 */
const reportHttp = axios.create({ baseURL: '/api', timeout: 60000 })

reportHttp.interceptors.request.use((config) => {
  // 身份唯一来源：api/index.js 的 accessIdentityHeaders()（生产不带自报身份，由网关注入）
  config.headers = { ...(config.headers || {}), ...accessIdentityHeaders() }
  return config
})

function unwrap(res) {
  const body = res?.data
  if (body && body.code === 0) return body.data
  const err = new Error(body?.message || '接口返回异常')
  err.bizCode = body?.code
  throw err
}

/**
 * 401/403 是「鉴权结论」，不是网络故障：必须原样把后端给的原因交给页面，
 * 不能被兜底文案盖成「网络异常」，否则用户永远不知道自己是越权还是没登录。
 */
export function isAccessDenied(error) {
  const status = Number(error?.status ?? error?.response?.status ?? 0)
  return status === 401 || status === 403
}

function normalizeError(error) {
  if (error?.name === 'CanceledError' || error?.code === 'ERR_CANCELED') {
    const e = new Error('已取消')
    e.canceled = true
    return e
  }
  const status = error?.response?.status
  const backendReason = error?.response?.data?.message || error?.reason || ''
  const denied = status === 401 || status === 403
  const message = denied
    ? (backendReason || (status === 401 ? '未登录：缺少可核实的身份' : '无权查看这份报告'))
    : friendlyMessage(error, '报告接口失败，请稍后重试')
  const err = new Error(message)
  err.status = status
  err.denied = denied
  err.reason = backendReason
  return err
}

/** 新契约缺失（未部署）时的判定：404 / 405 / 501 */
function contractMissing(error) {
  const s = error?.response?.status
  return s === 404 || s === 405 || s === 501
}

const FILE_STATUS = ['PENDING', 'RUNNING', 'RETRYING', 'READY', 'FAILED', 'NOT_ENQUEUED', 'NOT_CONFIGURED']

export const FILE_STATUS_META = {
  READY: { type: 'success', label: '文件已生成' },
  PENDING: { type: 'info', label: '等待生成' },
  RUNNING: { type: 'warning', label: '生成中' },
  FAILED: { type: 'danger', label: '生成失败' },
  NOT_CONFIGURED: { type: 'info', label: '未配置文件存储' },
  UNKNOWN: { type: 'info', label: '状态未知（文件接口未就绪）' }
}

export function fileStatusMeta(status) {
  const key = String(status || 'UNKNOWN').toUpperCase()
  return { key, ...(FILE_STATUS_META[key] || FILE_STATUS_META.UNKNOWN) }
}

export const reportApi = {
  /** 已发布报告列表（按类型取最近历史） */
  async list(type = 'DAILY') {
    try {
      const res = await reportHttp.get('/ai/report-records', { params: { type } })
      const data = unwrap(res)
      return Array.isArray(data) ? data : []
    } catch (e) {
      throw normalizeError(e)
    }
  },

  /** 某份报告记录下的所有版本 */
  async versions(recordId) {
    try {
      const res = await reportHttp.get(`/ai/report-records/${recordId}/versions`)
      const data = unwrap(res)
      return Array.isArray(data) ? data : []
    } catch (e) {
      throw normalizeError(e)
    }
  },

  /**
   * 版本详情：先走 L8 新契约，失败再降级旧接口。
   * 返回统一结构 {versionId, recordId, reportType, scopeSku, versionNo, mode,
   * validationStatus, publishedAt, fileStatus, fileReason, body, source}
   */
  async version(versionId) {
    let raw = null
    let source = 'v2'
    try {
      const res = await reportHttp.get(`/reports/versions/${versionId}`)
      raw = unwrap(res)
    } catch (e) {
      if (!contractMissing(e) && e?.response?.status !== 400) throw normalizeError(e)
      source = 'legacy'
      try {
        const res = await reportHttp.get(`/ai/report-versions/${versionId}`)
        raw = unwrap(res)
      } catch (e2) {
        throw normalizeError(e2)
      }
    }
    const view = raw || {}
    // 后端 v2 详情把文件状态放在 file.state；旧接口叫 fileStatus/file.status，两者都要认
    // NOT_ENQUEUED 是真实状态（还没排过 PDF 生成任务），不能因为不在白名单里就变成 UNKNOWN
    const fileStatus = view.fileStatus || view.file?.state || view.file?.status || 'UNKNOWN'
    // v2 详情正文是 {report:{...}} 再包一层：取最内层才是真正的正文结构
    // v2 详情正文有两种包装：新版本 {headline,metrics,...}，旧版本 {mode,metrics,report:{type,trend,...}}。
    // 有 metrics/headline 的那一层才是正文，不能再往里钻，否则会丢掉指标。
    const payload = view.body || view.content
      || (view.report && (view.report.metrics || view.report.headline) ? view.report : null)
      || view.report?.report || view.report || null
    return {
      versionId: view.versionId ?? versionId,
      recordId: view.recordId ?? null,
      reportType: view.reportType || '',
      scopeSku: view.scopeSku || '',
      versionNo: view.versionNo ?? null,
      mode: view.mode || '',
      validationStatus: view.validationStatus || '',
      validation: view.validation || null,
      publishedAt: view.publishedAt || view.createdAt || '',
      fileStatus: FILE_STATUS.includes(String(fileStatus).toUpperCase()) ? String(fileStatus).toUpperCase() : 'UNKNOWN',
      fileReason: view.fileReason || view.file?.reason || view.file?.message || '',
      fileUrl: view.fileUrl || '',
      body: payload,
      scopeDetail: view.scopeDetail || null,
      raw: view,
      source
    }
  },

  /** 文件接口的身份头：iframe 靠签名，但探测/下载是 fetch，需要自带身份（同一处来源） */
  authHeaders() {
    return { ...accessIdentityHeaders() }
  },

  /**
   * 取 PDF 字节：同源 fetch + 身份头（X-User / X-Admin-Token），成功返回 Blob。
   *
   * <p>为什么不再让 iframe 直接指向接口：iframe 发不了自定义头，后端又不接受
   * {@code ?user=}（身份进 URL 等于没有鉴权）。所以由页面带身份取字节，再用
   * {@code URL.createObjectURL} 交给 iframe / 下载链。
   */
  async fetchPdf(versionId, { signal } = {}) {
    let res
    try {
      res = await fetch(this.pdfUrl(versionId), {
        signal,
        credentials: 'same-origin',
        headers: { Accept: 'application/pdf', ...this.authHeaders() }
      })
    } catch (e) {
      if (e?.name === 'AbortError') throw e
      throw new Error('预览接口不可达')
    }
    const type = String(res.headers.get('content-type') || '').toLowerCase()
    // 失败时后端回的是 JSON（401/403/409），不能当成 PDF 交给 iframe
    if (!res.ok || type.includes('application/json')) {
      let reason = res.status === 401 ? '未登录：缺少可核实的身份（网关注入或演示身份）'
        : res.status === 403 ? '无权查看这份报告'
          : `HTTP ${res.status}`
      try {
        const body = await res.json()
        const text = body?.message || body?.data?.message
        if (text) reason = String(text)
      } catch (e) {
        // 非 JSON 体，用状态码兜底
      }
      const err = new Error(reason)
      err.status = res.status
      err.denied = res.status === 401 || res.status === 403
      throw err
    }
    const blob = await res.blob()
    if (!blob.size) throw new Error('文件内容为空')
    return blob
  },

  /** 下载：同一份字节请求，落成本地文件；不再 window.open 绕过鉴权 */
  async download(versionId) {
    const blob = await this.fetchPdf(versionId)
    const url = URL.createObjectURL(blob)
    const a = document.createElement('a')
    a.href = url
    a.download = `客户之声报告-${versionId}.pdf`
    document.body.appendChild(a)
    a.click()
    a.remove()
    setTimeout(() => URL.revokeObjectURL(url), 10000)
  },

  /**
   * 预览字节地址：<b>不带任何身份参数</b>。
   * 身份只走请求头（见 fetchPdf），URL 里出现 user 就等于把权限写进了可复制、可被日志记录的地址。
   */
  pdfUrl(versionId) {
    return `/api/reports/versions/${versionId}/pdf`
  },

  /** 302 跳转地址：只在需要直连 OSS（或排障）时用；页面预览/下载不走它，避免身份靠 URL 或绕鉴权 */
  fileUrl(versionId, disposition = 'inline') {
    return `/api/reports/versions/${versionId}/file?disposition=${disposition}`
  },

  /**
   * 探测文件是否可取：返回 {ok, reason, contentType}。
   * 接口未 READY 时返回的是 JSON 状态而不是文件，这里必须分辨出来，
   * 否则 iframe 里会显示一段原始 JSON。
   */
  async probeFile(versionId, signal) {
    const url = this.fileUrl(versionId, 'inline')
    let res
    try {
      res = await fetch(url, { signal, credentials: 'same-origin', headers: { Accept: '*/*', ...this.authHeaders() } })
    } catch (e) {
      if (e?.name === 'AbortError') return { ok: false, canceled: true, reason: '已取消' }
      return { ok: false, reason: '文件接口不可达' }
    }
    const type = String(res.headers.get('content-type') || '').toLowerCase()
    if (type.includes('application/json')) {
      let reason = '文件未就绪'
      try {
        const body = await res.json()
        const data = body?.data || body
        reason = typeof data === 'string'
          ? data
          : (data?.message || data?.status || data?.fileStatus || body?.message || reason)
      } catch (e) {
        // 非 JSON 体
      }
      return { ok: false, status: res.status, reason: String(reason) }
    }
    if (!res.ok) return { ok: false, status: res.status, reason: `HTTP ${res.status}` }
    return { ok: true, contentType: type }
  }
}

export default reportApi
