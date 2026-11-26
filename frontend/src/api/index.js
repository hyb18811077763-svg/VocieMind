import axios from 'axios'
import { ElMessage } from 'element-plus'

const http = axios.create({
  baseURL: '/api',
  timeout: 30000
})

/**
 * 身份只在这里生成，别处不许再拼 —— 一处来源，才能保证「改一处即全局生效」。
 *
 * <p>三条规则，按优先级：
 * <ol>
 *   <li>有管理员口令 → 只带 {@code X-Admin-Token}（+ {@code X-Operator}），不再附带任何自报身份；</li>
 *   <li>演示模式（且仅演示模式）→ 带 {@code X-User: <演示身份>}，后端只有在
 *       {@code eagle.demo.enabled=true} 且该名字在白名单里时才认；</li>
 *   <li>其余情况（生产）→ <b>什么都不带</b>：身份由网关注入 {@code X-Authenticated-User}。
 *       前端凭空补一个名字不是「方便」，是绕行。</li>
 * </ol>
 */
const ADMIN_TOKEN_KEY = 'eagle-admin-token'
const OPERATOR_KEY = 'eagle-operator'
const USER_KEY = 'eagle-user'
const DEMO_MODE_KEY = 'eagle-demo-mode'

/** 演示身份的内置默认值：仅在演示模式下才会被发送。 */
export const DEMO_USER = 'demo'
export const DEMO_MODE_STORAGE_KEY = DEMO_MODE_KEY

/** 本机是否处于演示模式：localStorage 显式设置优先，其次构建期 VITE_DEMO_MODE。 */
export function demoModeEnabled() {
  if (typeof window === 'undefined' || !window.localStorage) return false
  const stored = window.localStorage.getItem(DEMO_MODE_KEY)
  if (stored === 'true') return true
  if (stored === 'false') return false
  return String(import.meta.env?.VITE_DEMO_MODE || '').toLowerCase() === 'true'
}

export function setDemoMode(enabled) {
  if (typeof window === 'undefined' || !window.localStorage) return
  window.localStorage.setItem(DEMO_MODE_KEY, enabled ? 'true' : 'false')
}

/** 演示身份名：没填就是 demo。 */
export function demoIdentity() {
  const stored = (window.localStorage.getItem(USER_KEY) || '').trim()
  return stored || DEMO_USER
}

/**
 * 报告/查询接口的身份头。
 *
 * @returns {{[key: string]: string}} 需要附加到请求上的身份头（可能为空对象）
 */
export function accessIdentityHeaders() {
  const headers = {}
  if (typeof window === 'undefined' || !window.localStorage) return headers
  const token = (window.localStorage.getItem(ADMIN_TOKEN_KEY) || '').trim()
  const operator = window.localStorage.getItem(OPERATOR_KEY) || ''
  if (token) {
    headers['X-Admin-Token'] = token
  } else if (demoModeEnabled()) {
    headers['X-User'] = demoIdentity()
  }
  // 请求头只能是 ASCII：中文操作者先做 URL 编码，后端 AdminGuard 会解码
  if (operator) headers['X-Operator'] = encodeURIComponent(operator)
  return headers
}

/** 兼容旧引用：所有 axios 实例都从这里取身份头。 */
export function adminHeaders() {
  return accessIdentityHeaders()
}

export function saveAdminCredentials(token, operator) {
  if (token) localStorage.setItem(ADMIN_TOKEN_KEY, token)
  else localStorage.removeItem(ADMIN_TOKEN_KEY)
  if (operator) localStorage.setItem(OPERATOR_KEY, operator)
  else localStorage.removeItem(OPERATOR_KEY)
}

export function adminCredentials() {
  return {
    token: localStorage.getItem(ADMIN_TOKEN_KEY) || '',
    operator: localStorage.getItem(OPERATOR_KEY) || ''
  }
}

/** 报告读取身份（演示用）：名字 + 是否演示模式，保存后立即生效。 */
export function saveAccessIdentity(user, demoEnabled) {
  const name = (user || '').trim()
  if (name) localStorage.setItem(USER_KEY, name)
  else localStorage.removeItem(USER_KEY)
  setDemoMode(!!demoEnabled)
}

export function accessIdentity() {
  return {
    user: demoIdentity(),
    demoMode: demoModeEnabled(),
    ...adminCredentials()
  }
}

http.interceptors.request.use((config) => {
  config.headers = { ...(config.headers || {}), ...adminHeaders() }
  return config
})

/**
 * 全局错误提示只露一句人话：后端异常栈、Java 类名、axios 原始文案都不该出现在界面上。
 * 具体错误留 console，排查仍然看得到。
 */
export function safeMessage(input, fallback = '服务异常，请稍后重试') {
  const raw = typeof input === 'string' ? input : (input?.message || '')
  if (!raw) return fallback
  const firstLine = String(raw).split('\n')[0].trim()
  if (!firstLine) return fallback
  if (/^Request failed with status code \d+$/.test(firstLine)) {
    const code = firstLine.match(/\d+/)[0]
    return code === '401' ? '没有权限（需管理员口令）'
      : code === '404' ? '接口不存在（可能是版本不匹配）'
        : `服务暂时不可用（${code}）`
  }
  if (/^(AxiosError|Error):/i.test(firstLine) || /Exception|Error::/.test(firstLine)) {
    const cleaned = firstLine
      .replace(/^(AxiosError|Error):\s*/i, '')
      .replace(/^[a-zA-Z0-9_.$]+(Exception|Error):\s*/, '')
      .replace(/\s+at\s+[a-zA-Z0-9_.$]+\(.*$/, '')
    return cleaned ? (cleaned.length > 160 ? `${cleaned.slice(0, 160)}…` : cleaned) : fallback
  }
  return firstLine.length > 160 ? `${firstLine.slice(0, 160)}…` : firstLine
}

http.interceptors.response.use(
  (response) => {
    const res = response.data
    if (res && res.code === 0) {
      return res.data
    }
    const msg = safeMessage(res?.message, '接口返回异常')
    ElMessage.error(msg)
    // 带状态码：调用方要区分「无授权 403」和「暂时失败」，过去 reject 一个光秃秃的 Error 判断不了
    const err = new Error(msg)
    err.status = Number(res?.code) || 0
    return Promise.reject(err)
  },
  (error) => {
    const msg = safeMessage(error.response?.data?.message || error.message, '网络异常')
    ElMessage.error(msg)
    const err = new Error(msg)
    err.status = Number(error.response?.status) || Number(error.response?.data?.code) || 0
    return Promise.reject(err)
  }
)

/** 拼装筛选条件（空值不传） */
export function buildQuery(params = {}) {
  const q = {}
  Object.entries(params).forEach(([k, v]) => {
    if (v !== undefined && v !== null && v !== '') {
      q[k] = v
    }
  })
  return q
}

export const dashboardApi = {
  overview: (params) => http.get('/dashboard/overview', { params: buildQuery(params) }),
  trend: (params) => http.get('/dashboard/trend', { params: buildQuery(params) }),
  ranking: (params) => http.get('/dashboard/ranking', { params: buildQuery(params) }),
  /** 当日舆情排行：只读统计；首页前 3 名与研判中心完整列表共用这一套排序 */
  opinionRanking: (params) => http.get('/dashboard/opinion-ranking', { params: buildQuery(params) })
}

export const analysisApi = {
  moduleRatio: (params) => http.get('/analysis/module-ratio', { params: buildQuery(params) }),
  focusPoints: (params) => http.get('/analysis/focus-points', { params: buildQuery(params) }),
  tagTree: (params) => http.get('/analysis/tag-tree', { params: buildQuery(params) }),
  channelCompare: (params) => http.get('/analysis/channel-compare', { params: buildQuery(params) }),
  comments: (params) => http.get('/analysis/comments', { params: buildQuery(params) }),
  exportUrl: (params) => {
    const qs = new URLSearchParams(buildQuery(params)).toString()
    return `/api/analysis/export/comments${qs ? '?' + qs : ''}`
  }
}

export const searchApi = {
  comments: (params) => http.get('/search/comments', { params: buildQuery(params) })
}


/** 竞品分析：我方 1 款商品 vs 竞品 1 款商品的口碑对比 */
export const competitiveApi = {
  dims: () => http.get('/competitive/dims'),
  overview: (params) => http.get('/competitive/overview', { params: buildQuery(params) }),
  trend: (params) => http.get('/competitive/trend', { params: buildQuery(params) }),
  issues: (params) => http.get('/competitive/issues', { params: buildQuery(params) })
}

/** 历史对比：同一产品 / 同一品牌在日 / 月 / 年三个粒度上的口碑差异 */
export const historyApi = {
  compare: (params) => http.get('/history/compare', { params: buildQuery(params) })
}

/** 数据管理：数据质量概览与关键词出现统计 */
export const workbenchApi = {
  quality: (params) => http.get('/workbench/quality', { params: buildQuery(params) }),
  keywords: (params) => http.get('/workbench/keywords', { params: buildQuery(params) })
}

/** 预警中心：异常概览、差评问题聚类、处置队列 */
export const warningApi = {
  summary: (params) => http.get('/warning/summary', { params: buildQuery(params) }),
  cluster: (params) => http.get('/warning/cluster', { params: buildQuery(params) }),
  queue: (params) => http.get('/warning/queue', { params: buildQuery(params) }),
  /** 只读试算：不产生预警记录 */
  trial: (body) => http.post('/warnings/trial', body || {}),
  /** 预警命中证据：按记录自己的窗口与目标取评论 */
  evidence: (alertId) => http.get(`/warnings/alerts/${alertId}/evidence`)
}

/**
 * 定时采集：计划列表 + 全局调度状态 + 保存 / 启停 / 试跑 / 删除。
 *
 * <p>list 保持数组响应（旧页面 Schedule.vue 仍按数组消费），全局状态单列在 status 里；
 * 所有变更操作显式带管理权限头，不依赖「某处忘了加」。
 */
export const scheduleApi = {
  list: () => http.get('/schedule/cron'),
  status: () => http.get('/schedule/status'),
  save: (data) => http.post('/schedule/cron', data, { headers: adminHeaders() }),
  remove: (id) => http.delete(`/schedule/cron/${id}`, { headers: adminHeaders() }),
  toggle: (id, enabled) => http.post(`/schedule/cron/${id}/toggle`, !!enabled, { headers: adminHeaders() }),
  runNow: (id) => http.post(`/schedule/cron/${id}/run`, null, { headers: adminHeaders() })
}

/** 员工看板：整体负面趋势与机型问题增长榜 */
export const employeeApi = {
  negativeTrend: (params) => http.get('/dashboard/negative-trend', { params: buildQuery(params) }),
  problemGrowth: (params) => http.get('/dashboard/problem-growth', { params: buildQuery(params) })
}

export const dimensionApi = {
  filters: () => http.get('/dimensions/filters'),
  categories: () => http.get('/dimensions/categories'),
  saveCategory: (data) => http.post('/dimensions/categories', data),
  deleteCategory: (id) => http.delete(`/dimensions/categories/${id}`),
  brands: () => http.get('/dimensions/brands'),
  saveBrand: (data) => http.post('/dimensions/brands', data),
  deleteBrand: (id) => http.delete(`/dimensions/brands/${id}`),
  channels: () => http.get('/dimensions/channels'),
  saveChannel: (data) => http.post('/dimensions/channels', data),
  products: () => http.get('/dimensions/products'),
  saveProduct: (data) => http.post('/dimensions/products', data),
  deleteProduct: (id) => http.delete(`/dimensions/products/${id}`),
  tags: () => http.get('/dimensions/tags'),
  saveTag: (data) => http.post('/dimensions/tags', data),
  tagTree: () => http.get('/dimensions/tags/tree'),
  alertRules: () => http.get('/dimensions/alert-rules'),
  saveAlertRule: (data) => http.post('/dimensions/alert-rules', data),
  deleteAlertRule: (id) => http.delete(`/dimensions/alert-rules/${id}`),
  companies: () => http.get('/dimensions/companies'),
  saveCompany: (data) => http.post('/dimensions/companies', data),
  deleteCompany: (id) => http.delete(`/dimensions/companies/${id}`),
  deleteTag: (id) => http.delete(`/dimensions/tags/${id}`)
}

export const demoApi = {
  dataset: (params = {}) => http.get('/demo/dataset', { params })
}

/** AI 演示：模型可能较慢，单独放宽到 90 秒；密钥只在后端，前端不可见 */
const aiHttp = axios.create({
  baseURL: '/api',
  timeout: 90000
})

aiHttp.interceptors.request.use((config) => {
  config.headers = { ...(config.headers || {}), ...adminHeaders() }
  return config
})

aiHttp.interceptors.response.use(
  (response) => {
    const res = response.data
    if (res && res.code === 0) {
      return res.data
    }
    ElMessage.error(res?.message || '接口返回异常')
    return Promise.reject(new Error(res?.message || '接口返回异常'))
  },
  (error) => {
    ElMessage.error(error.response?.data?.message || error.message || '网络异常')
    return Promise.reject(error)
  }
)

export const aiApi = {
  getQa: (params) => aiHttp.get('/ai/qa', { params: buildQuery(params) }),
  ask: (data) => aiHttp.post('/ai/qa/ask', data),
  /** 今日舆情研判：GET 只读缓存（无缓存返回 null），只有用户点生成才调 POST */
  getDailyInsight: (params) => aiHttp.get('/ai/insight/daily', { params: buildQuery(params) }),
  generateDailyInsight: (data) => aiHttp.post('/ai/insight/daily/generate', data),
  insightDates: () => aiHttp.get('/ai/insight/daily/dates'),
  /** 预警行 / 图表卡的 AI 解读；同目标同日期命中缓存不打模型 */
  explainInsight: (data) => aiHttp.post('/ai/insight/explain', data)
}

/**
 * 智能日报 V2：后台任务化生成。
 *
 * 提交只拿到 jobId，页面轮询进度；发布后按版本读取完整报告，
 * 历史切换走 reportVersions / reportVersion。
 */
export const reportV2Api = {
  config: () => aiHttp.get('/ai/report-jobs/config'),
  /** 就绪预检：日报/周报在提交前先看范围是否齐，前端据此决定周报入口 */
  readiness: (params) => http.get('/ai/report-jobs/readiness', { params: buildQuery(params) }),
  submit: (data) => aiHttp.post('/ai/report-jobs', data),
  job: (id) => aiHttp.get(`/ai/report-jobs/${id}`),
  retry: (id) => aiHttp.post(`/ai/report-jobs/${id}/retry`),
  dayJobs: (params) => aiHttp.get('/ai/report-jobs', { params: buildQuery(params) }),
  /** 有 date 返回当天当前发布版本，无 date 返回最近历史 */
  records: (params) => aiHttp.get('/ai/report-records', { params: buildQuery(params) }),
  /** 按报告记录打开：历史以 recordId 为键，同日全盘/单商品各一条记录 */
  record: (id) => aiHttp.get(`/ai/report-records/${id}`),
  recordVersions: (id) => aiHttp.get(`/ai/report-records/${id}/versions`),
  version: (id) => aiHttp.get(`/ai/report-versions/${id}`)
}

export const alertApi = {
  records: (params) => http.get('/alerts/records', { params: buildQuery(params) }),
  pendingCount: () => http.get('/alerts/pending-count'),
  scan: (body) => http.post('/alerts/scan', body || {}),
  handle: (id, params) => http.post(`/alerts/records/${id}/handle`, null, { params: buildQuery(params) })
}

// 前四层：数据治理（治理记录 + 人工复核回流）
export const govApi = {
  records: (params) => http.get('/gov/records', { params: buildQuery(params) }),
  reviews: (params) => http.get('/gov/reviews', { params: buildQuery(params) }),
  confirm: (id, payload) => http.post(`/gov/reviews/${id}/confirm`, payload)
}

// 前四层：NLP 复核记录（百度初判 + DeepSeek 复核文档）
export const nlpApi = {
  status: () => http.get('/nlp/status'),
  tasks: (params) => http.get('/nlp/tasks', { params: buildQuery(params) }),
  detail: (id, params) => http.get(`/nlp/tasks/${id}`, { params: buildQuery(params) }),
  decide: (id, payload) => http.post(`/nlp/tasks/${id}/decision`, payload),
  run: () => http.post('/nlp/run'),
  testTask: (payload) => http.post('/nlp/test-task', payload)
}

export const collectApi = {
  tasks: (params) => http.get('/collect/tasks', { params: buildQuery(params) }),
  submit: (params) => http.post('/collect/tasks', null, { params: buildQuery(params) }),
  execute: (id) => http.post(`/collect/tasks/${id}/execute`),
  // V3 采集管理：按范围逐日补缺口（幂等），批次进度，连续水位，失败补偿
  plan: (payload) => http.post('/collect/batches/plan', payload),
  batches: (params) => http.get('/collect/batches', { params: buildQuery(params) }),
  batchDetail: (batchId) => http.get(`/collect/batches/${batchId}`),
  watermarks: () => http.get('/collect/batches/watermarks'),
  rebuildWatermarks: (params) => http.post('/collect/batches/watermarks/rebuild', null, { params: buildQuery(params) }),
  compensations: (params) => http.get('/collect/compensations', { params: buildQuery(params) }),
  compensate: (taskId, payload) => http.post(`/collect/compensations/${taskId}`, payload),
  // 采集来源：列表/保存/启停/试抓。来源决定「抓哪里」，写操作由 X-Admin-Token 闸门把关
  sources: () => http.get('/collect/sources'),
  saveSource: (id, payload) => (id
    ? http.put(`/collect/sources/${id}`, payload)
    : http.post('/collect/sources', payload)),
  toggleSource: (id, enabled) => http.post(`/collect/sources/${id}/toggle`, null, { params: buildQuery({ enabled }) }),
  testSource: (payload) => http.post('/collect/sources/test', payload),
  resolveSource: (platform) => http.get('/collect/sources/resolve', { params: buildQuery({ platform }) })
}

export default http

export const monitoringApi = { workspace: params => http.get('/monitoring/workspace', { params: buildQuery(params) }) }
export const caseApi = {
 list: params => http.get('/cases',{params:buildQuery(params)}),
 detail: id => http.get(`/cases/${id}`),
 transition: (id,data) => http.post(`/cases/${id}/transition`,data)
}
export const pipelineApi = {
 catalog: params => http.get('/pipeline/catalog',{params:buildQuery(params)}),
 records: params => http.get('/pipeline/records',{params:buildQuery(params)}),
 batches: params => http.get('/pipeline/batches',{params:buildQuery(params)}),
 cleaned: params => http.get('/pipeline/cleaned',{params:buildQuery(params)})
}

/** 数据管理 → 评论导入。上传用 multipart，其余走统一拦截器。 */
/** 索引同步：状态、覆盖凭据、重建/重放（写操作需要管理员口令） */
export const reviewSyncApi = {
  status: () => http.get('/ai/review-sync/status'),
  coverage: (params) => http.get('/ai/review-sync/coverage', { params: buildQuery(params) }),
  rebuild: (params) => http.post('/ai/review-sync/rebuild', null, { params: buildQuery(params) })
}

export const reviewImportApi = {
  list: (params) => http.get('/review-imports', { params: buildQuery(params) }),
  rollback: (id) => http.post(`/review-imports/${id}/rollback`),
  detail: (id, status) => http.get(`/review-imports/${id}`, { params: buildQuery({ status }) }),
  retry: (id) => http.post(`/review-imports/${id}/retry`),
  comment: (commentId) => http.get(`/review-imports/comments/${commentId}`),
  upload: (file, platform, datasetKey) => {
    const form = new FormData()
    form.append('file', file)
    if (platform) form.append('platform', platform)
    if (datasetKey) form.append('datasetKey', datasetKey)
    return http.post('/review-imports', form, { timeout: 120000 })
  }
}

/** 服务端会话：cookie 由浏览器自动带，前端不传 ownerId。 */
const convHttp = axios.create({ baseURL: '/api', timeout: 20000, withCredentials: true })
convHttp.interceptors.request.use((config) => {
  config.headers = { ...(config.headers || {}), ...adminHeaders() }
  return config
})
convHttp.interceptors.response.use(
  (response) => response.data?.data ?? response.data,
  (error) => Promise.reject(error)
)

export const conversationApi = {
  create: (data) => convHttp.post('/ai/sessions', data || {}),
  list: (params) => convHttp.get('/ai/sessions', { params: buildQuery(params) }),
  detail: (id) => convHttp.get(`/ai/sessions/${id}`),
  messages: (id, params) => convHttp.get(`/ai/sessions/${id}/messages`, { params: buildQuery(params) }),
  remove: (id) => convHttp.delete(`/ai/sessions/${id}`),
  runs: (params) => convHttp.get('/ai/runs', { params: buildQuery(params) }),
  runStats: (params) => convHttp.get('/ai/runs/stats', { params: buildQuery(params) }),
  run: (id, requestId) => convHttp.get(`/ai/sessions/${id}/runs/${requestId}`),
  cancelRun: (id, requestId) => convHttp.post(`/ai/sessions/${id}/runs/${requestId}/cancel`)
}
