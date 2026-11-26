/**
 * 问答范围 / 补参草案的展示口径（两个入口共用，避免各写一套文案）。
 *
 * 后端字段以 AiV2Models 为准：
 * - 请求：datasetKey / sku / date(单日) / from / to / platforms[]
 * - 确认范围：scope.datasetKey / scope.skus[] / scope.platforms[] / scope.from / scope.to / scope.timezone
 * - 草案：clarification.draftId / version / missingFields[] / candidates[]
 * 候选可能是字符串，也可能是对象（sku/value/label），取第一个非空值，不猜。
 */

/** 候选 → 补参值（用于填 sku，不用于展示） */
export function candidateValue(candidate) {
  if (candidate === null || candidate === undefined) return ''
  if (typeof candidate === 'string' || typeof candidate === 'number') return String(candidate)
  return String(candidate.sku || candidate.value || candidate.code || candidate.label || candidate.name || '')
}

/** 候选 → 按钮文案 */
export function candidateLabel(candidate) {
  if (candidate === null || candidate === undefined) return '未知候选'
  if (typeof candidate === 'string' || typeof candidate === 'number') return String(candidate)
  const main = candidate.sku || candidate.value || candidate.label || candidate.name || candidate.text || ''
  const extra = candidate.title || candidate.reason || ''
  if (main && extra) return `${main} · ${extra}`
  return String(main || extra || '候选')
}

/** 单日或区间 → 「2026-11-24」/「2026-11-20 至 2026-11-24」 */
export function scopeDateText(scope) {
  if (!scope) return ''
  const from = scope.from || ''
  const to = scope.to || ''
  if (from && to && from !== to) return `${from} 至 ${to}`
  if (from || to) return from || to
  return scope.date || ''
}

/** 数据集：`ds:美妆:official` → 「美妆 · 正式数据」。原始 key 只在详情里给 */
export function datasetLabel(datasetKey) {
  const key = String(datasetKey || '')
  if (!key) return '未指定数据集'
  const parts = key.split(':').filter(Boolean)
  const industry = parts[1] || key
  const kind = parts[2] || ''
  const kindText = { official: '正式数据', demo: '演示数据', sandbox: '沙箱数据' }[kind] || kind
  return kindText ? `${industry} · ${kindText}` : industry
}

/** 日期 → 短标签：「11 月 19–25 日」/「11 月 19 日 – 12 月 2 日」/「11 月 19 日」 */
export function scopeShortDate(scope) {
  if (!scope) return ''
  const from = scope.from || ''
  const to = scope.to || ''
  const pick = (text) => {
    const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(text || '')
    if (!m) return null
    return { y: Number(m[1]), m: Number(m[2]), d: Number(m[3]) }
  }
  const a = pick(from) || pick(scope.date)
  const b = pick(to) || a
  if (!a) return ''
  if (a.y === b.y && a.m === b.m) {
    return a.d === b.d ? `${a.m} 月 ${a.d} 日` : `${a.m} 月 ${a.d}–${b.d} 日`
  }
  if (a.y === b.y) return `${a.m} 月 ${a.d} 日 – ${b.m} 月 ${b.d} 日`
  return `${a.y}-${a.m}-${a.d} 至 ${b.y}-${b.m}-${b.d}`
}

/**
 * 紧凑短标签：输入框上方只留这一行（数据集 + 商品 + 日期）。
 * 平台数量单独提示，不把名字全铺开——完整内容点开看。
 */
export function scopeShortText(scope, { datasetKey } = {}) {
  if (!scope) return ''
  const skus = Array.isArray(scope.skus) ? scope.skus : (scope.sku ? [scope.sku] : [])
  const parts = []
  const ds = scope.datasetKey || datasetKey || ''
  if (ds) parts.push(datasetLabel(ds))
  if (skus.length === 1) parts.push(`SKU ${skus[0]}`)
  else if (skus.length > 1) parts.push(`SKU ${skus.join('、')}`)
  else parts.push('全部商品')
  const dates = scopeShortDate(scope)
  parts.push(dates || '未限日期')
  const platforms = Array.isArray(scope.platforms) ? scope.platforms : []
  if (platforms.length) parts.push(`${platforms.length} 个平台`)
  return parts.join(' · ')
}

/**
 * 范围 → 中文一行文案（不含前缀）。
 * @param {object} scope 提交前范围或后端确认范围
 */
export function scopeText(scope) {
  if (!scope) return ''
  const parts = []
  if (scope.datasetKey) parts.push(String(scope.datasetKey))
  const skus = Array.isArray(scope.skus)
    ? scope.skus
    : (scope.sku ? [scope.sku] : [])
  if (skus.length === 1) parts.push(`SKU ${skus[0]}`)
  else if (skus.length > 1) parts.push(`SKU ${skus.join('、')}`)
  const platforms = Array.isArray(scope.platforms) ? scope.platforms : (scope.platform ? [scope.platform] : [])
  if (platforms.length) parts.push(`平台 ${platforms.join('、')}`)
  const dates = scopeDateText(scope)
  if (dates) parts.push(dates)
  const text = parts.join(' · ')
  // 时区紧跟在日期后面，不另起一段（「2026-11-24（Asia/Shanghai）」）
  if (scope.timezone) return text ? `${text}（${scope.timezone}）` : `（${scope.timezone}）`
  return text
}
