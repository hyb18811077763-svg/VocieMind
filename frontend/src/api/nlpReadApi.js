import axios from 'axios'
import { adminHeaders, safeMessage } from './index'

/**
 * 首页「NLP 大模型复核」卡片的只读客户端。
 *
 * <p>为什么不复用全局 {@code http}：全局拦截器会把错误统一弹成 toast 并丢掉 status，
 * 而这张卡片必须把「无权限(401/403)」「接口错误」「空列表」三种情况分开显示——
 * 弹一个「服务异常」然后显示空表，等于把「你没权限」说成「没有数据」。
 *
 * <p>也不复用 {@code nlpApi}：那个实例给审核页用，写操作与读操作混在一起，
 * 首页只应该能读到摘要和只读详情，不该有机会触发 {@code /nlp/run}。
 */
const nlpReadHttp = axios.create({ baseURL: '/api', timeout: 20000 })

nlpReadHttp.interceptors.request.use((config) => {
  config.headers = { ...(config.headers || {}), ...adminHeaders() }
  return config
})

function unwrap(res) {
  const body = res?.data
  if (body && body.code === 0) return body.data
  const err = new Error(safeMessage(body?.message, '复核数据返回异常'))
  err.bizCode = body?.code
  throw err
}

function toError(error) {
  if (error?.name === 'CanceledError' || error?.code === 'ERR_CANCELED') {
    const e = new Error('已取消')
    e.canceled = true
    throw e
  }
  const status = error?.response?.status
  const err = new Error(safeMessage(error?.response?.data?.message || error?.message, '复核数据加载失败'))
  err.status = status
  err.bizCode = error?.response?.data?.code
  throw err
}

export const nlpReadApi = {
  /**
   * GET /api/nlp/review-docs/summary
   *
   * 只返回摘要字段（taskId / docVersion / reviewedAt / sku / platform / triggerReason / status / source），
   * 不含评论原文；只列真实走过 DeepSeek 兜底的记录。
   */
  summary: (params, config = {}) =>
    nlpReadHttp.get('/nlp/review-docs/summary', { params, ...(config || {}) }).then(unwrap).catch(toError),
  /** GET /api/nlp/tasks/{id}：只读详情（服务端每次重新校验身份 + 数据集 + SKU） */
  detail: (id, params, config = {}) =>
    nlpReadHttp.get(`/nlp/tasks/${id}`, { params, ...(config || {}) }).then(unwrap).catch(toError)
}

export default nlpReadApi
