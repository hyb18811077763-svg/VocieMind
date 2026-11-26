/**
 * 报告中心的展示层映射。
 *
 * <p>为什么单独一个模块：报告有四种「状态」互相独立——版本模式（FULL/BASIC）、
 * 校验结论（PASSED/DEGRADED/FAILED）、数据可计算性（有效评论是否为 0）、
 * PDF 文件状态（READY/NOT_ENQUEUED/…）。页面上一旦把它们混成一个标签，
 * 用户就会把「解读降级」当成「数据有问题」，或把「没生成文件」当成「报告失败」。
 * 这里只负责「值 → 中文 + 语义」，不碰请求参数与筛选值。
 */

const blank = (v) => v === undefined || v === null || String(v).trim() === ''
const norm = (v) => (blank(v) ? '' : String(v).trim().toUpperCase())

export const REPORT_TYPE_LABEL = { DAILY: '日报', WEEKLY: '周报' }

export function reportTypeLabel(type) {
  const key = norm(type)
  if (!key) return '—'
  return REPORT_TYPE_LABEL[key] || '未知报告类型'
}

const MODE = {
  FULL: { label: '完整版', hint: '模型解读已通过校验' },
  BASIC: { label: '基础版', hint: '解读未通过校验，仅指标与统计结论可用' }
}

export function modeMeta(mode) {
  const key = norm(mode)
  if (!key) return { key: '', label: '—', hint: '' }
  if (MODE[key]) return { key, ...MODE[key] }
  return { key, label: '未知版本类型', hint: '' }
}

export function modeLabel(mode) {
  return modeMeta(mode).label
}

/** 校验结论：报告是否通过结构/数字/证据校验，与版本模式不是同一件事 */
const VALIDATION = {
  PASSED: { label: '校验通过', type: 'success' },
  DEGRADED: { label: '校验降级', type: 'warning' },
  FAILED: { label: '校验未通过', type: 'danger' },
  REVIEW: { label: '待校验', type: 'info' },
  PENDING: { label: '待校验', type: 'info' }
}

export function validationMeta(status) {
  const key = norm(status)
  if (!key) return { key: '', label: '—', type: 'info' }
  if (VALIDATION[key]) return { key, ...VALIDATION[key] }
  return { key, label: '未知校验状态', type: 'info' }
}

export function validationLabel(status) {
  return validationMeta(status).label
}

/** PDF 文件状态：与正文、校验都无关；NOT_ENQUEUED 是「还没排过生成任务」 */
const FILE_STATE = {
  READY: { label: '文件已生成', type: 'success' },
  PENDING: { label: '排队生成', type: 'info' },
  RUNNING: { label: '生成中', type: 'warning' },
  RETRYING: { label: '重试中', type: 'warning' },
  FAILED: { label: '文件生成失败', type: 'danger' },
  NOT_ENQUEUED: { label: '未生成文件', type: 'info' },
  NOT_CONFIGURED: { label: '未配置文件存储', type: 'info' },
  UNKNOWN: { label: '文件状态未知', type: 'info' }
}

export function fileStateMeta(state) {
  const key = norm(state) || 'UNKNOWN'
  return { key, ...(FILE_STATE[key] || FILE_STATE.UNKNOWN) }
}

function toNumber(v) {
  if (blank(v)) return null
  const n = Number(v)
  return Number.isFinite(n) ? n : null
}

export function formatPercent(v, digits = 2) {
  const n = toNumber(v)
  return n === null ? '—' : `${n.toFixed(digits)}%`
}

export function formatCount(v) {
  const n = toNumber(v)
  return n === null ? '—' : String(n)
}

/** v2 正文外面又包了一层 {report:{…}, analysis:{…}}；旧版本正文本身就是那一层 */
function inner(body) {
  if (!body || typeof body !== 'object') return {}
  return body.report && typeof body.report === 'object' ? body.report : body
}

function metrics(body) {
  const b = body || {}
  return { ...(inner(b).metrics || {}), ...(b.metrics || {}) }
}

function statusOf(body, key) {
  const st = (body && body.metricStatus) || inner(body).metricStatus || {}
  return st[key] || ''
}

/**
 * 核心指标行。分母为零时绝不写 0.00%：有效评论为 0 就明说算不出来，
 * 数据缺失写「—」，两者的区别用户必须看得见。
 */
export function coreMetrics(body) {
  const m = metrics(body)
  const T = toNumber(m.T ?? m.totalComments)
  const C = toNumber(m.C ?? m.totalComments)
  const N = toNumber(m.N ?? m.badCount)
  const K = toNumber(m.K)
  const rows = [
    { key: 'T', label: '评论数', value: formatCount(T), note: statusOf(body, 'T') === 'ZERO' ? '本期为 0' : '' },
    { key: 'C', label: '有效评论数', value: formatCount(C), note: statusOf(body, 'C') === 'MISSING' ? '指标缺失' : '' },
    { key: 'N', label: '负面评论数', value: formatCount(N), note: statusOf(body, 'N') === 'ZERO' ? '本期为 0' : '' },
    { key: 'K', label: '完整标签负面', value: formatCount(K), note: !blank(body?.metricNotes?.K) ? String(body.metricNotes.K) : (statusOf(body, 'K') === 'ZERO' ? '本期为 0' : '') }
  ]
  // N/C 是契约主口径；分母为 0 时给出原因而不是 0.00%
  if (C === null) {
    rows.push({ key: 'NC', label: '负面占比（N/C）', value: '—', note: '有效评论数未返回，无法计算' })
  } else if (C === 0) {
    rows.push({ key: 'NC', label: '负面占比（N/C）', value: '—', note: '本期无有效评论，无法计算负面占比' })
  } else {
    rows.push({ key: 'NC', label: '负面占比（N/C）', value: formatPercent(m.badRateNC), note: '' })
  }
  if (T === null) {
    rows.push({ key: 'NT', label: '差评率（N/T）', value: '—', note: '评论数未返回，无法计算' })
  } else if (T === 0) {
    rows.push({ key: 'NT', label: '差评率（N/T）', value: '—', note: '本期无评论，无法计算差评率' })
  } else {
    rows.push({ key: 'NT', label: '差评率（N/T）', value: formatPercent(m.badRateNT ?? m.badRate), note: '' })
  }
  const coverage = toNumber(m.sentimentCoverage)
  rows.push({
    key: 'COV',
    label: '情感覆盖率',
    value: coverage === null ? '—' : formatPercent(coverage * 100),
    note: coverage === null ? '未返回覆盖率' : (coverage >= 1 ? '' : '部分评论未拿到情感结论')
  })
  return rows
}

/** 结论：优先权威结论，其次统计事实句，最后旧版内层结论；都没有就如实返回空 */
export function conclusionOf(body) {
  const b = body || {}
  const candidates = [
    b.conclusion,
    b.narrative?.conclusion,
    b.factsSentence,
    inner(b).conclusion,
    b.headline,
    inner(b).headline
  ]
  for (const c of candidates) {
    if (!blank(c)) return String(c)
  }
  return ''
}

/** 一句话事实（评论数/负面数/差评率），与结论分开显示 */
export function factsOf(body) {
  const b = body || {}
  const v = b.factsSentence || b.narrative?.factsSentence || inner(b).factsSentence || ''
  return blank(v) ? '' : String(v)
}

export function headlineOf(body) {
  const b = body || {}
  const v = b.headline || b.narrative?.headline || inner(b).headline || ''
  return blank(v) ? '' : String(v)
}

export function analysisOf(body) {
  const a = (body && body.analysis) || {}
  return {
    summary: blank(a.summary) ? '' : String(a.summary),
    trend: blank(a.trend) ? '' : String(a.trend),
    risks: Array.isArray(a.risks) ? a.risks : [],
    suggestions: Array.isArray(a.suggestions) ? a.suggestions : [],
    evidenceIds: Array.isArray(a.evidenceIds) ? a.evidenceIds : []
  }
}

const SEVERITY = { HIGH: '高', MEDIUM: '中', LOW: '低' }

export function severityLabel(sev) {
  const key = norm(sev)
  if (!key) return '风险'
  return SEVERITY[key] || String(sev)
}

/** 趋势行：只取有数据的日期，最多 7 行；空值不写 0 */
export function trendRows(body, limit = 7) {
  const rows = Array.isArray(inner(body).trend) ? inner(body).trend : []
  return rows
    .filter((r) => r && !blank(r.period) && !(blank(r.total) && blank(r.badCount) && blank(r.badRate)))
    .slice(0, limit)
    .map((r) => ({
      period: String(r.period),
      total: formatCount(r.total),
      badCount: formatCount(r.badCount),
      badRate: formatPercent(r.badRate)
    }))
}

export function evidenceRows(body, limit = 10) {
  const rows = Array.isArray(body?.evidence) ? body.evidence : []
  return rows.slice(0, limit).map((r) => ({
    id: r?.id === undefined || r?.id === null ? '—' : String(r.id),
    sku: blank(r?.sku) ? '' : String(r.sku),
    sentiment: blank(r?.sentimentLabel) ? '未标注' : String(r.sentimentLabel),
    content: blank(r?.content) ? '（正文缺失）' : String(r.content),
    date: blank(r?.commentDate) ? '' : String(r.commentDate)
  }))
}

/**
 * 对比期：不可比时必须说明原因，不能用 0% 代替缺值。
 * 返回 {available, text}
 */
export function comparisonOf(body) {
  const c = inner(body).comparison || body?.comparison || null
  if (!c || typeof c !== 'object') return { available: false, text: '该版本没有记录对比期' }
  if (!c.available) {
    const reason = c.reason || c.note || c.basis || ''
    return { available: false, text: reason ? `上期不可比：${reason}` : '上期不可比：没有可比对比期' }
  }
  const prev = c.previous || {}
  const prevTotal = toNumber(prev.T ?? prev.totalComments)
  const prevBad = toNumber(prev.N ?? prev.badCount)
  const prevRate = prev.badRateNC ?? prev.badRate
  const parts = []
  if (c.previousDate) parts.push(`对比期 ${c.previousDate}`)
  if (prevTotal !== null) parts.push(`评论 ${prevTotal} 条`)
  if (prevBad !== null) parts.push(`负面 ${prevBad} 条`)
  if (toNumber(prevRate) !== null) parts.push(`差评率 ${formatPercent(prevRate)}`)
  const delta = toNumber(c.badRateDelta)
  // 没给对比日期时必须点明这是对比期：否则「评论 1 条、负面 1 条」会被读成本期
  const head = parts.length ? (c.previousDate ? parts.join('，') : `对比期：${parts.join('，')}`) : '对比期数据已记录'
  if (delta === null) return { available: true, text: head }
  const sign = delta > 0 ? `上升 ${delta.toFixed(2)}` : delta < 0 ? `下降 ${Math.abs(delta).toFixed(2)}` : '持平 0.00'
  return { available: true, text: `${head}；本期较对比期${sign} 个百分点` }
}

/** 报告周期：优先正文 range，其次 scopeDetail 窗口，最后业务日期 */
export function periodOf(body, detail) {
  const r = body?.range || inner(body).range || {}
  const sd = detail?.scopeDetail || {}
  const start = r.start || r.from || sd.windowStart || ''
  const end = r.end || r.to || sd.windowEndExclusive || ''
  if (blank(start) && blank(end)) return fallbackPeriod(detail)
  if (blank(start)) return String(end)
  if (blank(end)) return String(start)
  if (String(start) === String(end)) return String(start)
  return `${start} ~ ${end}`
}

/**
 * 正文里没有 range 时（周报历史版本常见）用业务日期兜底：
 * 周报窗口是 bizDate 往前 6 天，硬编码会差一天。
 */
function fallbackPeriod(detail) {
  const raw = detail?.bizDate ? String(detail.bizDate).slice(0, 10) : ''
  if (!raw) return '—'
  if (String(detail?.reportType || '').toUpperCase() !== 'WEEKLY') return raw
  const end = new Date(`${raw}T00:00:00Z`)
  if (Number.isNaN(end.getTime())) return raw
  const start = new Date(end.getTime() - 6 * 86400000).toISOString().slice(0, 10)
  return `${start} ~ ${raw}`
}

export function scopeOf(detail, body) {
  const sd = detail?.scopeDetail || {}
  const candidates = [sd.label, detail?.scopeSku, body?.scopeLabel, sd.productName]
  for (const c of candidates) {
    if (!blank(c)) return String(c)
  }
  return '全盘（不限商品）'
}

/** 降级原因：只有真的降级才写，避免正常报告也挂一行「降级」 */
export function degradedOf(body) {
  if (!body || !body.degraded) return ''
  return blank(body.degradedReason) ? '已标记降级，未记录原因' : String(body.degradedReason)
}

/** 空报告：0 条评论时不要把「无数据」渲染成「全部正常」 */
export function isEmptyReport(body) {
  if (!body) return false
  if (body.zeroComments === true) return true
  const m = metrics(body)
  return toNumber(m.T ?? m.totalComments) === 0
}

/** 生成任务的阶段文案（与服务端 stage 枚举一一对应） */
const STAGE = {
  SUBMITTED: '已提交',
  CHECKING_DATA: '检查数据',
  SNAPSHOT: '生成快照',
  ANALYZING: '模型解读',
  VALIDATING: '校验',
  PUBLISHING: '发布',
  DONE: '已完成',
  FAILED: '失败'
}

export function stageLabel(stage) {
  const key = norm(stage)
  if (!key) return ''
  return STAGE[key] || String(stage)
}

const WAIT_BLOCK = {
  SPARK_WATERMARK: '上游数据未产出（Spark 批次未完成）',
  NLP_REVIEW: '情感复核未结束（NLP）',
  ES_WATERMARK: '检索索引不可查或水位未覆盖（ES）',
  IMPORT_BATCH: '导入批次未完成',
  DATA_VERSION_MISMATCH: '取数期间数据被重灌，需等一致版本',
  DATA_TIMEOUT: '等待超时',
  WAITING_DATA: '数据未就绪'
}

export function waitBlockText(blocking) {
  const key = norm(blocking)
  if (!key) return WAIT_BLOCK.WAITING_DATA
  return WAIT_BLOCK[key] || `等待数据（${blocking}）`
}

/** 任务进度统一文案：等待数据 / 生成中 / 失败 / 已发布 */
export function jobStatusText(job) {
  if (!job) return ''
  const stage = stageLabel(job.stage)
  if (job.status === 'PUBLISHED') {
    return `已发布 · ${modeLabel(job.mode)} v${job.versionNo ?? '—'}`
  }
  if (job.status === 'FAILED') return '生成失败'
  if (job.status === 'WAITING_DATA') return stage ? `等待数据 · ${stage}` : '等待数据'
  return stage ? `生成中 · ${stage}` : '生成中'
}

export function jobTagType(job) {
  if (!job) return 'info'
  if (job.status === 'PUBLISHED') return job.mode === 'FULL' ? 'success' : 'warning'
  if (job.status === 'FAILED') return 'danger'
  if (job.status === 'WAITING_DATA') return 'warning'
  return 'info'
}

/** 校验未通过项：中文结论 + 保留原始码，便于排查但不让用户只看到英文码 */
const VALIDATION_ERROR = {
  MISSING_ANALYSIS: '缺少分析段落',
  EMPTY_SUMMARY: '摘要为空',
  EMPTY_TREND: '趋势为空',
  EMPTY_SUGGESTIONS: '建议为空',
  EMPTY_RISK_FIELD: '风险字段为空',
  RISK_WITHOUT_EVIDENCE: '风险未附证据',
  COMPARISON_UNAVAILABLE: '对比期不可比却写了对比结论',
  WINDOW_SWAP: '本期与对比期数字写反',
  EVIDENCE_OUT_OF_SNAPSHOT: '证据不在该版本快照内',
  EVIDENCE_OUT_OF_RANGE: '证据超出报告周期',
  RATE_MISMATCH: '比率与计数不一致',
  COUNT_MISMATCH: '计数与统计不一致',
  DIRECTION_FLAT_BUT_ASSERTED: '持平却写成升降',
  DIRECTION_OPPOSITE: '升降方向写反',
  SAMPLE_TOO_SMALL: '样本量过小仍下结论'
}

export function validationErrorLabel(code) {
  const raw = blank(code) ? '' : String(code).trim()
  if (!raw) return ''
  const [head] = raw.split(':')
  const label = VALIDATION_ERROR[head]
  if (!label) return `其他校验问题（${raw}）`
  return raw === head ? label : `${label}（${raw}）`
}

export function isValidBusinessDate(value) {
  return /^\d{4}-\d{2}-\d{2}$/.test(String(value || '').trim())
}
