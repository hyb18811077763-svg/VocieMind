/** 当前平台商品全集，ID仍使用字符串比较，避免Long精度与类型差异。 */
export function platformProducts(products, platform) {
  return (products || []).filter(product => product.channelName === platform)
}

/** ①校验选择，②展开商品×类型×业务日，③按真实任务数分批提交。 */
export function planSelections(form, products, limit = 20) {
  if (!form.platform) throw new Error('请选择平台')
  const ids = [...new Set((form.productIds || []).map(String))]
  const types = [...new Set(form.taskTypes || [])]
  if (!ids.length) throw new Error('请至少选择一个商品')
  if (!types.length || types.some(type => !['PRODUCT', 'COMMENT'].includes(type))) throw new Error('请选择有效的采集类型')
  const available = new Set(platformProducts(products, form.platform).map(product => String(product.id)))
  if (ids.some(id => !available.has(id))) throw new Error('所选商品不属于当前平台，请重新选择')
  const [from, to] = form.dates || []
  const parse = value => {
    if (!/^\d{4}-\d{2}-\d{2}$/.test(value || '')) throw new Error('请选择有效日期范围')
    const time = Date.parse(value + 'T00:00:00Z')
    if (!Number.isFinite(time) || new Date(time).toISOString().slice(0, 10) !== value) throw new Error('请选择有效日期范围')
    return time
  }
  const start = parse(from), end = parse(to)
  const days = Math.round((end - start) / 86400000) + 1
  if (days < 1 || days > 92) throw new Error('日期范围必须为1至92天')
  const tasks = []
  for (const id of ids) for (const type of types) for (let day = start; day <= end; day += 86400000) {
    tasks.push({platform: form.platform, productId: id, taskType: type,
      startDate: new Date(day).toISOString().slice(0, 10),
      endDate: new Date(day + 86400000).toISOString().slice(0, 10),
      source: form.source || null, maxItems: form.maxItems})
  }
  const batches = []
  const size = Math.max(1, Math.min(20, Number(limit) || 20))
  for (let i = 0; i < tasks.length; i += size) batches.push(tasks.slice(i, i + size))
  return batches
}
