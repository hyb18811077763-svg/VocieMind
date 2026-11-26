import axios from 'axios'
import { adminHeaders, safeMessage } from './index'

/**
 * L6 共享查询客户端。
 *
 * 不走全局拦截器：查询失败要区分「商品不存在 / 歧义（带真实候选）」与「查询失败」，
 * 全局拦截器只会弹一句 toast 并把 data 丢掉，候选就没了。
 */
const queryHttp = axios.create({ baseURL: '/api', timeout: 30000 })

queryHttp.interceptors.request.use((config) => {
  config.headers = { ...(config.headers || {}), ...adminHeaders() }
  return config
})

/** 去掉堆栈/类名，只留一句人能看懂的话（与全局提示同一套规则）。 */
export function friendlyMessage(error, fallback = '查询失败，请稍后重试') {
  return safeMessage(error?.response?.data?.message || error?.message, fallback)
}

/** 统一拆包：code===0 取 data；出错抛带 status/data 的 Error。 */
function unwrap(res) {
  const body = res?.data
  if (body && body.code === 0) return body.data
  const err = new Error(body?.message || '接口返回异常')
  err.bizCode = body?.code
  err.payload = body?.data || null
  throw err
}

function toError(error) {
  if (error?.name === 'CanceledError' || error?.code === 'ERR_CANCELED') {
    const e = new Error('已取消')
    e.canceled = true
    throw e
  }
  const status = error?.response?.status
  const payload = error?.response?.data?.data || null
  const err = new Error(friendlyMessage(error))
  err.status = status
  err.payload = payload
  err.bizCode = error?.response?.data?.code
  throw err
}

export const queryApi = {
  /** POST /api/query/metrics */
  metrics: (body, config = {}) => queryHttp.post('/query/metrics', body, config).then(unwrap).catch(toError),
  /** POST /api/query/evidence */
  evidence: (body, config = {}) => queryHttp.post('/query/evidence', body, config).then(unwrap).catch(toError),
  /** POST /api/query/topics（八项专题） */
  topics: (body, config = {}) => queryHttp.post('/query/topics', body, config).then(unwrap).catch(toError),
  /** GET /api/query/resolve：商品解析（歧义返回候选，不猜） */
  resolve: (params, config = {}) =>
    queryHttp.get('/query/resolve', { params, ...(config || {}) }).then(unwrap).catch(toError)
}

export default queryApi
