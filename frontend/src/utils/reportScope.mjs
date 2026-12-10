// 生成日报时绑定“用户点击的那条已验收回复”的范围，而不是让问句里的“今日”重新解析。

/**
 * @param {object} message 助手消息（实时或历史）
 * @param {object} records 按 requestId 保存的 {submitted, confirmed}
 * @param {object} fallback store.scope（没有消息范围时才用，仅用于明确的当前范围）
 */
export function reportScopeOf(message, records = {}, fallback = null) {
  const key = message?.requestId ? records?.[message.requestId] : null
  const confirmed = normalizeReportScope(message?.confirmedScope)
    || normalizeReportScope(key?.confirmed)
  const submitted = normalizeReportScope(message?.scope) || normalizeReportScope(key?.submitted)
  const base = confirmed || submitted || fallback
  if (!base) return null
  const skus = Array.isArray(base.skus) ? base.skus : (base.sku ? [base.sku] : [])
  const from = base.from || base.startDate || ''
  const to = base.to || base.endDate || ''
  if (!base.datasetKey || !skus.length || !from || !to) return null
  return {
    datasetKey: String(base.datasetKey),
    sku: String(skus[0]),
    skus: skus.map(String),
    from: String(from),
    to: String(to),
    platforms: Array.isArray(base.platforms) ? base.platforms.map(String) : []
  }
}

/** 问句显式写日期，避免后端 QuestionScope 把“今日”解析成当天。 */
export function reportQuestion(scope) {
  return `基于 ${scope.from} 至 ${scope.to} 的分析生成日报`
}

/** 只取范围字段的轻量归一化（与 chatApi.normalizeScope 同口径，避免纯函数测试引入 axios）。 */
function normalizeReportScope(raw) {
  if (!raw || typeof raw !== 'object') return null
  const out = {}
  if (raw.datasetKey) out.datasetKey = String(raw.datasetKey)
  const skus = raw.skus ?? (raw.sku ? [raw.sku] : [])
  if (Array.isArray(skus) && skus.length) out.skus = skus.filter(Boolean).map(String)
  if (Array.isArray(raw.platforms) && raw.platforms.length) out.platforms = raw.platforms.filter(Boolean).map(String)
  if (raw.from) out.from = String(raw.from)
  if (raw.to) out.to = String(raw.to)
  if (!out.from && raw.startDate) out.from = String(raw.startDate)
  if (!out.to && raw.endDate) out.to = String(raw.endDate)
  return Object.keys(out).length ? out : null
}
