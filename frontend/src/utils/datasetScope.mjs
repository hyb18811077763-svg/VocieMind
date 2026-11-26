/** 根据当前行业生成数据集范围，避免跨行业沿用旧浏览器缓存。 */
export function datasetScopeOptions(industry) {
  // ① 元信息尚未载入时沿用项目原有行业默认值。
  const name = String(industry || '美妆').trim() || '美妆'
  return [
    { value: `ds:${name}:official`, label: `${name} · 官方数据` },
    { value: `ds:${name}:demo`, label: `${name} · 演示数据` }
  ]
}

/** 校验已保存范围；行业变更时仅保留用户选择的官方/演示域。 */
export function resolveDatasetScope(industry, savedScope) {
  const options = datasetScopeOptions(industry)
  // ② 当前行业的合法选择直接保留。
  if (options.some(option => option.value === savedScope)) return savedScope
  // ③ 旧行业缓存迁移到当前行业；非法缓存默认进入官方域。
  return options[String(savedScope || '').endsWith(':demo') ? 1 : 0].value
}
