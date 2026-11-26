/**
 * 「查看原评论」抽屉的范围构造。
 *
 * 为什么单独抽出来：
 *  1. 抽屉和「在评论搜索中查看全部」必须是同一份筛选，两边各写一遍迟早会漂（比如抽屉按
 *     publishTime 左闭右开、搜索页按 bizDate 闭区间，差一天就会对不上总数）；
 *  2. 范围必须来自**最后一次成功查询的看板请求**，不是当前表单——用户改了筛选没查询时，
 *     点旧图表要按旧图表的范围看评论。
 */

/** 日期加减（按业务时区当成纯日期，不碰时区偏移）。 */
export function shiftDay(s, n) {
  const [y, m, d] = String(s).split('-').map(Number)
  const date = new Date(Date.UTC(y, (m || 1) - 1, d || 1))
  date.setUTCDate(date.getUTCDate() + n)
  return date.toISOString().slice(0, 10)
}

/** 负向证据口径：metricId N 由后端推出 sentiment=-1；看全部评论用 T（不加情感条件）。 */
export function evidenceMetric(scope) {
  return scope?.negativeOnly === false ? 'T' : 'N'
}

/**
 * 抽屉请求体。
 *
 * scope.query 是看板最后一次成功查询的请求体（含 datasetKey / scopeMode=ALL_PRODUCTS 或 sku /
 * from / to / platforms）。这里只做三件事：收窄到当天、收窄到单平台、加标签。
 */
export function buildEvidenceRequest(scope, { page = 1, size = 20 } = {}) {
  const q = scope?.query || {}
  const day = scope?.day || ''
  const platforms = scope?.platform ? [scope.platform] : (q.platforms || [])
  const query = {
    datasetKey: q.datasetKey,
    granularity: 'day',
    compare: false,
    from: day || q.from,
    // 单日：L6 证据是左闭右开，所以当天必须显式 +1 天，否则会取到空区间
    to: day ? shiftDay(day, 1) : q.to,
    platforms
  }
  // 商品条件原样带过去：全部商品会话里是 scopeMode=ALL_PRODUCTS（无 sku），单品会话里是 sku
  if (q.scopeMode) query.scopeMode = q.scopeMode
  if (q.sku) query.sku = q.sku
  if (q.spu) query.spu = q.spu
  if (q.series) query.series = q.series
  if (q.alias) query.alias = q.alias
  return {
    query,
    metricId: evidenceMetric(scope),
    tagIds: scope?.tagId === null || scope?.tagId === undefined ? [] : [scope.tagId],
    page,
    size
  }
}

/**
 * 评论搜索页的链接参数。
 *
 * 搜索接口的日期是 bizDate 闭区间（实测与 publishTime 的日期逐条一致），所以窗口末端要 -1 天；
 * 情感用「差评」而不是 -1，保持搜索页自己的表单能显示出来。
 */
export function buildSearchQuery(scope) {
  const q = scope?.query || {}
  const day = scope?.day || ''
  const from = day || q.from
  const to = day ? shiftDay(day, 1) : q.to
  const platforms = scope?.platform ? [scope.platform] : (q.platforms || [])
  const out = { datasetKey: q.datasetKey, startDate: from, endDate: shiftDay(to, -1) }
  // 全部商品时**不带** sku：搜索页没有 sku 就是整个数据集（与看板全局范围一致，且后端仍按数据集授权）
  if (q.sku) out.sku = q.sku
  if (scope?.negativeOnly !== false) out.sentiment = '差评'
  if (scope?.tagId !== null && scope?.tagId !== undefined) out.tagId = String(scope.tagId)
  if (platforms.length) out.platform = platforms.join(',')
  return out
}

/** 抽屉顶部的筛选标签（顺序固定：数据集 → 商品 → 平台 → 日期 → 标签 → 情感）。 */
/**
 * 抽屉失败态文案。为什么单独抽出来：403 要保留后端原文（「数据集不在授权范围内：ds:…」），
 * 断网要换成中文，其他错误直接透出；三种都必须显式写出「失败」而不是空列表——
 * 图表范围没变，空列表会被读成「该范围 0 条评论」。
 */
export function drawerErrorMessage(err) {
  const raw = String(err?.message || '')
  if (Number(err?.status) === 403) {
    return /授权/.test(raw) ? raw : '没有该数据集的访问权限'
  }
  if (/Network Error|timeout|Failed to fetch/i.test(raw)) {
    return '原评论加载失败：网络不可用或服务无响应'
  }
  return raw || '原评论加载失败'
}

export function scopeChips(scope) {
  const q = scope?.query || {}
  const chips = []
  chips.push({ key: 'dataset', label: '数据集', value: q.datasetKey || '默认数据集' })
  chips.push({
    key: 'scope',
    label: '商品',
    value: q.scopeMode === 'ALL_PRODUCTS' ? '全部商品' : (q.sku ? `SKU ${q.sku}` : (q.series ? `系列 ${q.series}` : (q.alias ? `别名 ${q.alias}` : '全部商品')))
  })
  const platforms = scope?.platform ? [scope.platform] : (q.platforms || [])
  chips.push({ key: 'platform', label: '平台', value: platforms.length ? platforms.join(' / ') : '全部平台' })
  chips.push({
    key: 'date',
    label: '日期',
    value: scope?.day ? scope.day : `${q.from} ~ ${shiftDay(q.to, -1)}`
  })
  if (scope?.tagId !== null && scope?.tagId !== undefined) {
    chips.push({ key: 'tag', label: '标签', value: scope?.tagLabel || `#${scope.tagId}` })
  }
  chips.push({
    key: 'sentiment',
    label: '情感',
    value: scope?.negativeOnly === false ? '全部情感' : '只看负面'
  })
  return chips
}

/** 一句话范围（标题右侧、搜索页范围条都用同一份）。 */
export function describeScope(scope) {
  return scopeChips(scope).map((c) => `${c.label} ${c.value}`).join(' · ')
}
