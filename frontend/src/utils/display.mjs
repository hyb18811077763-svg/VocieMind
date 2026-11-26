/** 页面展示用的格式化与标签文案。不改指标口径，只处理显示。 */

export function toNumber(v, fallback = null) {
  if (v === null || v === undefined || v === '') return fallback
  const n = Number(v)
  return Number.isFinite(n) ? n : fallback
}

/** 计数展示：数字或数字字符串都走千分位。无法解析时原样返回。 */
export function formatCount(v) {
  if (v === null || v === undefined || v === '') return '—'
  if (typeof v === 'number') {
    return Number.isInteger(v) ? v.toLocaleString() : v.toFixed(2)
  }
  if (typeof v === 'string' && /^-?\d+(\.\d+)?$/.test(v.trim())) {
    const n = Number(v)
    return Number.isInteger(n) ? n.toLocaleString() : n.toFixed(2)
  }
  return v
}

/** 占比。total 为 0、空或无法解析时返回 null，由界面显示「—」，避免 0/0 变成 NaN。 */
export function pct(n, total) {
  const t = toNumber(total, NaN)
  const x = toNumber(n, NaN)
  if (!Number.isFinite(t) || t <= 0 || !Number.isFinite(x)) return null
  return Math.round((x / t) * 10000) / 100
}

/** 路径只保留祖先，不拼接叶标签名。 */
export function shortPath(path) {
  if (path === null || path === undefined || path === '') return '—'
  const parts = String(path).split(/\s*[/＞>→]\s*/).filter(Boolean)
  if (parts.length <= 1) return '—'
  return parts.slice(0, -1).join(' / ')
}

/** 情感标签样式。传入中文标签；兼容误传的 1/0/-1。 */
export function sentClass(label) {
  if (label === '好评' || label === 1 || label === '1') return 'good'
  if (label === '差评' || label === -1 || label === '-1') return 'bad'
  return 'mid'
}

/** ISO 时间去掉毫秒，格式化为 2026-11-13 11:04。 */
export function formatDateTime(v) {
  if (v === null || v === undefined || v === '') return '—'
  const s = String(v).trim()
  const m = s.match(/^(\d{4}-\d{2}-\d{2})[T ](\d{2}:\d{2})/)
  if (m) return `${m[1]} ${m[2]}`
  if (/^\d{4}-\d{2}-\d{2}$/.test(s)) return s
  return s
}

export function levelLabel(level) {
  const map = { HIGH: '高', MEDIUM: '中', LOW: '低', high: '高', medium: '中', low: '低' }
  if (level === null || level === undefined || level === '') return '—'
  return map[level] || map[String(level).toUpperCase()] || String(level)
}

export function statusLabel(status) {
  const norm = status === 'ACK' ? 'PROCESSING' : status === 'CLOSED' ? 'RESOLVED' : status
  const map = { NEW: '待核查', PROCESSING: '处理中', RESOLVED: '已解决', DISMISSED: '误报关闭' }
  return map[norm] || status || '—'
}

function ymd(date) {
  return date.toISOString().slice(0, 10)
}

function utcDate(y, m, d) {
  return new Date(Date.UTC(Number(y), Number(m) - 1, Number(d)))
}

function parseYmd(s) {
  const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(String(s || ''))
  if (!m) return null
  return utcDate(m[1], m[2], m[3])
}

/** ISO 周键（如 2026-W42）对应的周一至周日（UTC 日期，避免时区偏移）。 */
export function isoWeekBounds(weekKey) {
  const m = /^(\d{4})-W(\d{2})$/.exec(String(weekKey || ''))
  if (!m) return null
  const year = Number(m[1])
  const week = Number(m[2])
  const jan4 = utcDate(year, 1, 4)
  const dow = jan4.getUTCDay() || 7
  const monday = new Date(jan4)
  monday.setUTCDate(jan4.getUTCDate() - (dow - 1) + (week - 1) * 7)
  const sunday = new Date(monday)
  sunday.setUTCDate(monday.getUTCDate() + 6)
  return { start: ymd(monday), end: ymd(sunday) }
}

function md(s) {
  const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(s)
  return m ? `${m[2]}-${m[3]}` : s
}

/**
 * 趋势横轴标签。周粒度改为日期范围，并与筛选区间求交；不足 7 天标「不足一周」。
 * 不改变后端聚合键。
 */
export function formatTrendLabel(periodKey, period, startDate, endDate) {
  if (!periodKey) return ''
  if (period !== 'week') return String(periodKey)
  const bounds = isoWeekBounds(periodKey)
  if (!bounds) return String(periodKey)
  let from = bounds.start
  let to = bounds.end
  if (startDate && startDate > from) from = startDate
  if (endDate && endDate < to) to = endDate
  if (from > to) return String(periodKey)
  const days = Math.round((parseYmd(to) - parseYmd(from)) / 86400000) + 1
  const label = `${md(from)}至${md(to)}`
  return days < 7 ? `${label}（不足一周）` : label
}

export function trendNote(period) {
  if (period === 'day') {
    return '按日展示；无好差评的周期 PSI 显示为 —，空日期补 0 桶、不把缺口连线。'
  }
  if (period === 'month') {
    return '按月汇总；无好差评的周期 PSI 显示为 —，空日期补 0 桶、不把缺口连线。'
  }
  return '按周汇总；不完整周已在横轴标注。无好差评的周期 PSI 显示为 —，空日期补 0 桶、不把缺口连线。'
}
