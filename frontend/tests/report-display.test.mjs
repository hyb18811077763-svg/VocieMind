import test from 'node:test'
import assert from 'node:assert/strict'
import {
  reportTypeLabel,
  modeLabel,
  validationLabel,
  validationMeta,
  fileStateMeta,
  coreMetrics,
  conclusionOf,
  factsOf,
  analysisOf,
  severityLabel,
  trendRows,
  evidenceRows,
  comparisonOf,
  periodOf,
  scopeOf,
  degradedOf,
  isEmptyReport,
  jobStatusText,
  validationErrorLabel,
  waitBlockText,
  formatPercent
} from '../src/utils/reportDisplay.mjs'

/** 真实版本 10（SKU 9601 / 2026-11-24 / 8 条评论）的正文结构，字段名照抄后端 */
const full = {
  report: {
    headline: 'SKU 9601 2026-11-24 评论 8 条，负面 2 条，差评率 25.00%',
    factsSentence: '本期评论 8 条，负面 2 条，差评率 25.00%。',
    comparison: { available: true, previousDate: '2026-11-23', previous: { T: '8', N: '2', badRateNC: 25.0 }, badRateDelta: 0.0 },
    metrics: { totalComments: '8', badCount: '2', T: '8', C: '8', N: '2', K: '0', badRateNT: 25.0, badRateNC: 25.0, sentimentCoverage: 1.0 },
    trend: [
      { period: '2026-11-18' },
      { period: '2026-11-20', total: '2', badCount: '0', badRate: 0.0 },
      { period: '2026-11-24', total: '8', badCount: '2', badRate: 25.0 }
    ]
  },
  analysis: {
    summary: '本期评论 8 条，负面 2 条。',
    trend: '与对比期相比基本持平。',
    risks: [{ title: '差评率维持高位', detail: '…', severity: 'medium' }],
    evidenceIds: ['57', '27']
  },
  metrics: { T: '8', C: '8', N: '2', K: '0', badRateNT: 25.0, badRateNC: 25.0, sentimentCoverage: 1.0 },
  metricStatus: { T: 'OK', C: 'OK', N: 'OK', K: 'ZERO', 'N/C': 'OK' },
  conclusion: '本期差评率 25.00%，较对比期 持平 0.00 个百分点（对比期差评率 25.00%）。',
  range: { start: '2026-11-24', end: '2026-11-24' },
  zeroComments: false,
  evidence: [
    { id: '57', sku: '9601', sentimentLabel: '差评', content: '发热明显，充电慢。', commentDate: '2026-11-24' }
  ]
}

test('报告类型与版本模式：已知中文、未知兜底、空值 —', () => {
  assert.equal(reportTypeLabel('DAILY'), '日报')
  assert.equal(reportTypeLabel('weekly'), '周报')
  assert.equal(reportTypeLabel('MONTHLY'), '未知报告类型')
  assert.equal(reportTypeLabel(''), '—')
  assert.equal(modeLabel('FULL'), '完整版')
  assert.equal(modeLabel('BASIC'), '基础版')
  assert.equal(modeLabel('TURBO'), '未知版本类型')
  assert.equal(modeLabel(null), '—')
})

test('校验结论：DEGRADED 是降级不是失败，与版本模式独立', () => {
  assert.equal(validationLabel('PASSED'), '校验通过')
  assert.equal(validationLabel('DEGRADED'), '校验降级')
  assert.equal(validationLabel('FAILED'), '校验未通过')
  assert.equal(validationLabel('WHATEVER'), '未知校验状态')
  assert.equal(validationLabel(''), '—')
  assert.equal(validationMeta('DEGRADED').type, 'warning')
  assert.equal(validationMeta('PASSED').type, 'success')
})

test('文件状态：NOT_ENQUEUED 是未生成文件，不能落成「未知」', () => {
  assert.equal(fileStateMeta('READY').label, '文件已生成')
  assert.equal(fileStateMeta('NOT_ENQUEUED').label, '未生成文件')
  assert.equal(fileStateMeta('not_enqueued').label, '未生成文件')
  assert.equal(fileStateMeta('FAILED').type, 'danger')
  assert.equal(fileStateMeta('').label, '文件状态未知')
})

test('核心指标：值与单位来自正文，K 为 0 时说明是真实 0', () => {
  const rows = coreMetrics(full)
  const byKey = Object.fromEntries(rows.map((r) => [r.key, r]))
  assert.equal(byKey.T.value, '8')
  assert.equal(byKey.C.value, '8')
  assert.equal(byKey.N.value, '2')
  assert.equal(byKey.K.value, '0')
  assert.equal(byKey.K.note, '本期为 0')
  assert.equal(byKey.NC.value, '25.00%')
  assert.equal(byKey.NT.value, '25.00%')
  assert.equal(byKey.COV.value, '100.00%')
})

test('核心指标：有效评论为 0 时负面占比给原因，不写 0.00%', () => {
  const zero = { metrics: { T: '0', C: '0', N: '0', K: '0', badRateNC: 0, badRateNT: 0, sentimentCoverage: null }, zeroComments: true }
  const byKey = Object.fromEntries(coreMetrics(zero).map((r) => [r.key, r]))
  assert.equal(byKey.NC.value, '—')
  assert.match(byKey.NC.note, /本期无有效评论，无法计算负面占比/)
  assert.equal(byKey.NT.value, '—')
  assert.match(byKey.NT.note, /本期无评论/)
  assert.equal(byKey.COV.value, '—')
})

test('核心指标：字段缺失不伪装成 0', () => {
  const byKey = Object.fromEntries(coreMetrics({ metrics: {} }).map((r) => [r.key, r]))
  assert.equal(byKey.T.value, '—')
  assert.equal(byKey.NC.value, '—')
  assert.match(byKey.NC.note, /未返回/)
})

test('结论优先级：权威结论 > 事实句 > 旧版内层结论 > headline', () => {
  assert.match(conclusionOf(full), /本期差评率 25\.00%/)
  assert.equal(conclusionOf({ factsSentence: '本期评论 8 条' }), '本期评论 8 条')
  assert.equal(conclusionOf({ report: { conclusion: '旧版结论' } }), '旧版结论')
  assert.equal(conclusionOf({ headline: '标题句' }), '标题句')
  assert.equal(conclusionOf({}), '')
  assert.equal(factsOf(full), '本期评论 8 条，负面 2 条，差评率 25.00%。')
})

test('分析段：缺失时给空数组/空串，不产生 undefined', () => {
  const a = analysisOf(full)
  assert.equal(a.risks.length, 1)
  assert.equal(a.evidenceIds.length, 2)
  const empty = analysisOf({})
  assert.deepEqual(empty.risks, [])
  assert.equal(empty.summary, '')
  assert.equal(severityLabel('medium'), '中')
  assert.equal(severityLabel('critical'), 'critical')
  assert.equal(severityLabel(''), '风险')
})

test('趋势行：跳过没有数据的日期，最多 7 行', () => {
  const rows = trendRows(full)
  assert.equal(rows.length, 2)
  assert.equal(rows[1].period, '2026-11-24')
  assert.equal(rows[1].badRate, '25.00%')
  const many = { report: { trend: Array.from({ length: 12 }, (_, i) => ({ period: `2026-11-${String(i + 1).padStart(2, '0')}`, total: '1', badCount: '0', badRate: 0 })) } }
  assert.equal(trendRows(many).length, 7)
})

test('证据：缺失字段有占位，不渲染 undefined', () => {
  const rows = evidenceRows({ evidence: [{ id: 57, content: '发热明显' }, {}] , })
  assert.equal(rows[0].sentiment, '未标注')
  assert.equal(rows[1].content, '（正文缺失）')
  assert.equal(rows[1].id, '—')
  assert.equal(rows[0].date, '')
})

test('对比期：不可比必须写原因，不能用 0% 代替', () => {
  assert.match(comparisonOf(full).text, /对比期 2026-11-23/)
  assert.match(comparisonOf(full).text, /持平 0\.00 个百分点/)
  const up = comparisonOf({ report: { comparison: { available: true, previousDate: '2026-11-23', previous: { T: '8', N: '2', badRateNC: 25 }, badRateDelta: 12.5 } } })
  assert.match(up.text, /上升 12\.50/)
  const no = comparisonOf({ report: { comparison: { available: false, reason: '对比期无数据' } } })
  assert.equal(no.available, false)
  assert.match(no.text, /上期不可比：对比期无数据/)
  assert.equal(comparisonOf({}).available, false)
})

test('周期与范围：唯一日期不写 2026-11-24 ~ 2026-11-24', () => {
  assert.equal(periodOf(full, {}), '2026-11-24')
  assert.equal(periodOf({ range: { start: '2026-11-17', end: '2026-11-23' } }, {}), '2026-11-17 ~ 2026-11-23')
  assert.equal(periodOf({}, { scopeDetail: { windowStart: '2026-11-17', windowEndExclusive: '2026-11-24' } }), '2026-11-17 ~ 2026-11-24')
  assert.equal(scopeOf({ scopeDetail: { label: 'SKU 9601' } }, full), 'SKU 9601')
  assert.equal(scopeOf({ scopeSku: '9601' }, {}), '9601')
  assert.equal(scopeOf({}, {}), '全盘（不限商品）')
})

test('降级与空报告：只有真降级才显示原因；0 条评论单独判定', () => {
  assert.equal(degradedOf(full), '')
  assert.equal(degradedOf({ degraded: true, degradedReason: 'LEGACY_METRIC_SOURCE' }), 'LEGACY_METRIC_SOURCE')
  assert.equal(degradedOf({ degraded: true }), '已标记降级，未记录原因')
  assert.equal(isEmptyReport(full), false)
  assert.equal(isEmptyReport({ zeroComments: true }), true)
  assert.equal(isEmptyReport({ metrics: { T: '0' } }), true)
})

test('任务进度文案：等待数据/生成中/发布/失败 + 模式中文', () => {
  assert.equal(jobStatusText({ status: 'WAITING_DATA', stage: 'CHECKING_DATA', blocking: 'SPARK_WATERMARK' }), '等待数据 · 检查数据')
  assert.equal(jobStatusText({ status: 'RUNNING', stage: 'ANALYZING' }), '生成中 · 模型解读')
  assert.equal(jobStatusText({ status: 'PUBLISHED', mode: 'FULL', versionNo: 2 }), '已发布 · 完整版 v2')
  assert.equal(jobStatusText({ status: 'PUBLISHED', mode: 'BASIC', versionNo: 1 }), '已发布 · 基础版 v1')
  assert.equal(jobStatusText({ status: 'FAILED' }), '生成失败')
  assert.equal(jobStatusText(null), '')
  assert.match(waitBlockText('SPARK_WATERMARK'), /Spark/)
  assert.equal(waitBlockText('IMPORT_BATCH'), '导入批次未完成')
  assert.match(waitBlockText('SOMETHING_NEW'), /SOMETHING_NEW/)
})

test('校验未通过项：中文结论 + 保留原始码，未知码不吞掉', () => {
  assert.equal(validationErrorLabel('RISK_WITHOUT_EVIDENCE'), '风险未附证据')
  assert.equal(validationErrorLabel('BAD_SEVERITY:x'), '其他校验问题（BAD_SEVERITY:x）')
  assert.equal(validationErrorLabel('EVIDENCE_OUT_OF_RANGE:57@2026-11-24'), '证据超出报告周期（EVIDENCE_OUT_OF_RANGE:57@2026-11-24）')
  assert.equal(validationErrorLabel(''), '')
})

test('周期兜底：周报无 range 时按业务日期回推 7 天，日报直接给业务日期', () => {
  assert.equal(periodOf({}, { bizDate: '2026-11-24', reportType: 'WEEKLY' }), '2026-11-18 ~ 2026-11-24')
  assert.equal(periodOf({}, { bizDate: '2026-11-24', reportType: 'DAILY' }), '2026-11-24')
  assert.equal(periodOf({}, {}), '—')
  // 正文自带 range 时以正文为准
  assert.equal(periodOf({ range: { start: '2026-11-01', end: '2026-11-07' } }, { bizDate: '2026-11-24' }), '2026-11-01 ~ 2026-11-07')
})

test('对比期没有日期时明确写「对比期」，不让人读成本期', () => {
  const text = comparisonOf({ comparison: { available: true, previous: { T: 1, N: 1, badRateNC: 100 } } }).text
  assert.match(text, /^对比期：/)
  const withDate = comparisonOf({ comparison: { available: true, previousDate: '2026-11-23', previous: { T: 8 } } }).text
  assert.match(withDate, /^对比期 2026-11-23/)
})

test('百分比：非数字给 —，不出现 NaN%', () => {
  assert.equal(formatPercent(25), '25.00%')
  assert.equal(formatPercent('0'), '0.00%')
  assert.equal(formatPercent(null), '—')
  assert.equal(formatPercent('abc'), '—')
})
