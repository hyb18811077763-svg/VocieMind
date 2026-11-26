/**
 * 指标芯片的展示顺序与上限。
 *
 * 后端会把契约里的派生指标（T/N/sampleT/RATIO_*）和中文指标一起塞进 metrics，
 * 原样铺开会变成二十多个 id 胶囊，把结论挤到屏幕外。这里只做两件事：
 * 1. 有中文名（name/label 与 metricId 不同）的排前面；
 * 2. 默认只露前 N 个，其余点「全部」再看——不删数据，只控制默认密度。
 */
export function visibleMetrics(metrics, open, limit = 8) {
  const list = Array.isArray(metrics)
    ? metrics.filter((m) => m && m.value !== null && m.value !== undefined && m.value !== 'unknown')
    : []
  const named = list.filter((m) => {
    const label = m.name || m.label || ''
    return label && label !== m.metricId
  })
  const rest = list.filter((m) => !named.includes(m))
  const merged = [...named, ...rest]
  return open ? merged : merged.slice(0, limit)
}

export function hiddenMetricCount(metrics, limit = 8) {
  const list = Array.isArray(metrics) ? metrics.filter((m) => m && m.value !== 'unknown') : []
  return Math.max(0, list.length - limit)
}
