/**
 * L6 共享查询与 L8 展示口径的工具函数。
 *
 * 原则：前端只做「显示」，不重算比率。后端给什么值就显示什么值，
 * 状态（OK/ZERO/N/A/UNKNOWN/FAILED）决定文案，绝不把非 OK 状态当 0。
 */

const pad2 = (n) => String(n).padStart(2, '0')

/** 本地日期 → YYYY-MM-DD */
export function fmtDate(d) {
  return `${d.getFullYear()}-${pad2(d.getMonth() + 1)}-${pad2(d.getDate())}`
}

/** 今天 00:00（本地时区） */
export function todayZero() {
  const d = new Date()
  d.setHours(0, 0, 0, 0)
  return d
}

/**
 * 最近 n 个完整自然日（不含今天）。
 *
 * 后端语义是左闭右开：from 含、to 不含。今天还在写入，纳入只会让差评率抖动，
 * 所以默认窗口 = [today-n, today)，共 n 天。这里与后端 default-window-days 一致。
 */
export function lastFullDays(n = 7) {
  const to = todayZero()
  const from = new Date(to)
  from.setDate(from.getDate() - n)
  return { from: fmtDate(from), to: fmtDate(to) }
}

/** ① 使用数据集公布的日期窗口。元数据结束日包含当天，查询结束日排除当天。 */
export function datasetDefaultWindow(dataset) {
  const from = dataset?.defaultStartDate
  const last = dataset?.defaultEndDate
  if (!/^\d{4}-\d{2}-\d{2}$/.test(from || '') || !/^\d{4}-\d{2}-\d{2}$/.test(last || '') || from > last) {
    return lastFullDays(7)
  }
  const end = new Date(`${last}T00:00:00Z`)
  end.setUTCDate(end.getUTCDate() + 1)
  return { from, to: end.toISOString().slice(0, 10) }
}

/**
 * 默认筛选：全部商品 + 最近 7 个完整自然日 + 全部平台。
 *
 * 默认值必须是「全部商品」而不是某个系列/首个 SKU：从菜单进来时用户还没有选择，
 * 拿星耀系列或第一个 SKU 当默认等于替用户缩小范围，看到的数字与「全盘」不是一回事。
 */
export function defaultFilters(extra = {}) {
  const { from, to } = lastFullDays(7)
  return { kind: 'ALL', value: '', from, to, platforms: [], ...extra }
}

/** 当前筛选是否为「全部商品」范围。 */
export function isAllProducts(filter = {}) {
  return String(filter.kind || '').toUpperCase() === 'ALL'
}

/** 商品范围的短标签（单品/系列/全部），用于摘要与风险卡适用范围。 */
export function scopeLabel(filter = {}) {
  const kind = String(filter.kind || '').toUpperCase()
  const value = String(filter.value || '').trim()
  if (kind === 'ALL' || !value) return kind === 'ALL' ? '全部商品' : '未选商品'
  if (kind === 'SKU') return `SKU ${value}`
  if (kind === 'SPU') return `SPU ${value}`
  if (kind === 'SERIES') return `系列「${value}」`
  if (kind === 'ALIAS') return `别名「${value}」`
  return value
}

/**
 * 组装 QueryRequest（后端 record 的字段名一一对应）。
 *
 * sku / spu / series / alias 四选一：只放当前选中的那一个，
 * 同时给多个后端会直接报错（它不猜）。
 */
export function buildQueryRequest(filter = {}, extra = {}) {
  const q = {
    datasetKey: filter.datasetKey || undefined,
    platforms: Array.isArray(filter.platforms) ? filter.platforms.filter(Boolean) : [],
    granularity: filter.granularity || 'day',
    compare: filter.compare === undefined ? false : !!filter.compare,
    ...extra
  }
  const kind = String(filter.kind || 'AUTO').toUpperCase()
  const value = String(filter.value || '').trim()
  // 全部商品：显式下发范围模式，而不是「什么都不给」——后端缺商品条件会直接 400，
  // 更不会把空集合当成 match_all（那是越权全量）
  if (kind === 'ALL') {
    q.scopeMode = 'ALL_PRODUCTS'
  } else if (value) {
    if (kind === 'SKU') q.sku = value
    else if (kind === 'SPU') q.spu = value
    else if (kind === 'SERIES') q.series = value
    else if (kind === 'ALIAS') q.alias = value
    else q.alias = value // AUTO：按别名走，后端仍会做四路匹配
  }
  if (filter.from && filter.to) {
    q.from = filter.from
    q.to = filter.to
  }
  return q
}

/** 指标状态 → 展示文案。ZERO 显示 0，其余状态不能当 0。 */
export const METRIC_STATUS_LABEL = {
  OK: '',
  ZERO: '0',
  'N/A': '—',
  UNKNOWN: '未确认',
  FAILED: '查询失败'
}

/**
 * 指标展示：返回 {text, tone, hint}。
 *
 * - OK + COUNT → 千分位整数
 * - OK + RATIO → 两位小数 + %
 * - ZERO → 0（真的 0，不是缺失）
 * - N/A → —（分母为零，不可除）
 * - UNKNOWN → 未确认（情感/标签没覆盖到）
 * - FAILED → 查询失败（有分母也不可信）
 */
export function metricDisplay(metric, { ratio = false } = {}) {
  if (!metric) return { text: '—', tone: 'na', hint: '' }
  const status = String(metric.status || 'OK').toUpperCase()
  const isRatio = ratio || String(metric.kind || '').toUpperCase() === 'RATIO'
  if (status === 'FAILED') return { text: '查询失败', tone: 'fail', hint: metric.reason || '' }
  if (status === 'UNKNOWN') return { text: '未确认', tone: 'unknown', hint: metric.reason || '' }
  if (status === 'N/A') return { text: '—', tone: 'na', hint: metric.reason || '分母为零，不可除' }
  if (status === 'ZERO') return { text: isRatio ? '0%' : '0', tone: 'zero', hint: metric.reason || '' }
  const value = metric.value
  if (value === null || value === undefined) {
    return { text: '—', tone: 'na', hint: metric.reason || '' }
  }
  const n = Number(value)
  if (!Number.isFinite(n)) return { text: '—', tone: 'na', hint: '' }
  if (isRatio) return { text: `${n.toFixed(2)}%`, tone: 'ok', hint: '' }
  return { text: n.toLocaleString(), tone: 'ok', hint: '' }
}

/** 计数展示：null 不是 0，缺失显示 — */
export function countText(v, { dash = '—' } = {}) {
  if (v === null || v === undefined || v === '') return dash
  const n = Number(v)
  if (!Number.isFinite(n)) return dash
  return n.toLocaleString()
}

/** 比率展示（后端已算好，这里只补 % 与精度） */
export function ratioText(v, { dash = '—' } = {}) {
  if (v === null || v === undefined || v === '') return dash
  const n = Number(v)
  if (!Number.isFinite(n)) return dash
  return `${n.toFixed(2)}%`
}

/** 数据状态：整页可信度提示 */
export const DATA_STATUS_META = {
  OK: { type: 'success', label: '数据完整', desc: '查询完整成功，范围内的数字可作结论依据。' },
  DEGRADED: { type: 'warning', label: '数据降级（只能当「至少这么多」）', desc: '部分分片失败或超时，结果不完整。' },
  DATA_MISSING: { type: 'warning', label: '数据缺口（索引缺失）', desc: '预期存在的月份索引缺失，范围不完整。' },
  FAILED: { type: 'error', label: '查询失败', desc: '查询本身失败，没有任何可信数字，不能当作 0 条。' }
}

export function dataStatusMeta(status) {
  return DATA_STATUS_META[String(status || '').toUpperCase()] || {
    type: 'info',
    label: status || '状态未知',
    desc: ''
  }
}

/** 商品解析状态 */
export const RESOLUTION_META = {
  RESOLVED: { type: 'success', label: '已定位' },
  AMBIGUOUS: { type: 'warning', label: '存在歧义（需选择候选）' },
  NOT_FOUND: { type: 'danger', label: '未找到商品' }
}

/** 就绪状态色：READY 之外一律不当作可比较 */
export function readinessTagType(state) {
  const s = String(state || '').toUpperCase()
  if (s === 'READY' || s === 'OK') return 'success'
  if (s === 'PARTIAL' || s === 'DEGRADED') return 'warning'
  if (s === 'UNKNOWN' || s === '') return 'info'
  return 'danger'
}

/** 比较资格：VERDICT 三态 */
export const VERDICT_LABEL = {
  CONFIRMED: '可比较',
  RISE: '确认上升',
  FALL: '确认下降',
  UNDETERMINED: '不可判定',
  UNKNOWN: '不可判定',
  NO_CHANGE: '无显著变化'
}

export function verdictText(v) {
  return VERDICT_LABEL[String(v || '').toUpperCase()] || (v || '—')
}
