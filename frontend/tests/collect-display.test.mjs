/**
 * 任务管理与治理记录的中文化展示。
 *
 * 这些用例锁死的是「看起来只是文案」但会误导人的地方：
 *  - 触发方式/失败原因必须给中文，未知值要有按字段区分的兜底，缺值给「—」；
 *  - 失败详情里不许原样回显完整内部 URL、查询串凭证和异常堆栈；
 *  - 「已重试 N 次」按 attempt 的实际含义换算（后端每次派发 +1，首发 attempt=1 → 0 次重试）；
 *  - 归档条数缺失 != 实际归档 0 条，不能把「没拿到」写成「归档了 0 条」；
 *  - 门禁、去重、风险三种结论互不替代，多风险原因要逐项展示；
 *  - 筛选用的值仍然是英文枚举，映射只发生在显示层。
 */
import { test } from 'node:test'
import assert from 'node:assert/strict'
import {
  triggerTypeLabel,
  failureReason,
  failureTitle,
  sanitizeErrorDetail,
  attemptText,
  frequencyLabel,
  archiveSummary,
  triggerBatchLink,
  taskTypeLabel,
  gateLabel,
  gateTagType,
  dedupeLabel,
  riskFlagsLabel,
  reviewStatusLabel
} from '../src/utils/collectDisplay.mjs'

test('触发方式：MANUAL/SCHEDULE 给中文，未知与缺值分开兜底', () => {
  assert.equal(triggerTypeLabel('MANUAL'), '手动触发')
  assert.equal(triggerTypeLabel('SCHEDULE'), '定时触发')
  assert.equal(triggerTypeLabel('manual'), '手动触发', '大小写不该让映射失效')
  assert.equal(triggerTypeLabel('CRON_V2'), '未知触发方式')
  assert.equal(triggerTypeLabel(null), '—')
  assert.equal(triggerTypeLabel('  '), '—')
})

test('失败原因：四种正式码给标题+说明，未知码不冒充已知', () => {
  const unreachable = failureReason('SOURCE_UNREACHABLE')
  assert.equal(unreachable.title, '无法连接采集来源')
  assert.match(unreachable.hint, /超时/)
  assert.equal(failureReason('RESULT_DELIVERY_FAILED').title, '采集结果回传失败')
  assert.equal(failureReason('TASK_DEADLINE_EXCEEDED').title, '采集任务超时')
  assert.equal(failureReason('SOURCE_FORMAT_CHANGED').title, '来源数据格式异常')
  assert.equal(failureReason('SOMETHING_NEW').title, '其他失败原因')
  assert.equal(failureReason('SOMETHING_NEW').hint, '')
  assert.equal(failureReason(null).title, '—')
  assert.equal(failureTitle('SOURCE_UNREACHABLE'), '无法连接采集来源')
})

test('失败详情脱敏：完整 URL、查询串凭证、堆栈都不直接回显', () => {
  const raw = '无响应或响应为空（超时/连接失败）: http://127.0.0.1:8080/api/collect/demo-source/reviews?sku=8001&mode=slow&page=1'
  const out = sanitizeErrorDetail(raw)
  assert.match(out, /无响应或响应为空/)
  assert.ok(!out.includes('http://127.0.0.1:8080'), `不许回显完整地址: ${out}`)
  assert.ok(!out.includes('sku=8001'), `不许回显查询串: ${out}`)
  assert.ok(out.includes('来源地址（已隐藏）'), out)

  const withToken = '请求失败 url=https://internal.example.com/x?access_token=abc123&sign=deadbeef'
  const masked = sanitizeErrorDetail(withToken)
  assert.ok(!masked.includes('abc123'), masked)
  assert.ok(!masked.includes('deadbeef'), masked)

  const stack = 'java.net.SocketTimeoutException: Read timed out\n\tat okhttp3.internal.http2.Http2Stream$StreamTimeout.newTimeoutException(Http2Stream.kt:675)\n\tat java.base/java.lang.Thread.run(Thread.java:840)'
  const plain = sanitizeErrorDetail(stack)
  assert.ok(!/\n\s*at\s/.test(plain), `堆栈必须去掉: ${plain}`)
  assert.match(plain, /SocketTimeoutException/)
})

test('失败详情脱敏：空值与超长文本', () => {
  assert.equal(sanitizeErrorDetail(null), '')
  assert.equal(sanitizeErrorDetail('   '), '')
  const long = '啊'.repeat(400)
  const out = sanitizeErrorDetail(long, 60)
  assert.ok(out.length <= 61, `超长要截断: ${out.length}`)
  assert.ok(out.endsWith('…'), out)
})

test('版本 / 重试：attempt 每次派发 +1，首发是 0 次重试，数字如实显示 0', () => {
  assert.equal(attemptText(1, 2), '版本 1 · 已重试 1 次')
  assert.equal(attemptText(1, 1), '版本 1 · 已重试 0 次')
  assert.equal(attemptText(3, 4), '版本 3 · 已重试 3 次')
  assert.equal(attemptText(1, null), '版本 1 · 已重试 —')
  assert.equal(attemptText(null, 2), '—')
  assert.equal(attemptText(1, 0), '版本 1 · 已重试 0 次', '异常数据不显示负数')
})

test('执行频率：优先后端中文，缺失时按已核实字段推导，解释不了就是自定义', () => {
  assert.equal(frequencyLabel({ frequencyText: '每天 11:07', scheduleType: 'DAILY' }), '每天 11:07')
  assert.equal(frequencyLabel({ scheduleType: 'DAILY', runAt: '03:00' }), '每天 03:00')
  assert.equal(frequencyLabel({ scheduleType: 'WEEKLY', runAt: '07:30', weekday: 3 }), '每周周三 07:30')
  assert.equal(frequencyLabel({ scheduleType: 'HOURLY', runAt: '00:15' }), '每小时第 15 分')
  assert.equal(frequencyLabel({ scheduleType: 'CUSTOM', cronExpr: '0 0/5 * * * ?' }), '自定义执行规则')
  assert.equal(frequencyLabel({}), '自定义执行规则')
  assert.equal(frequencyLabel(null), '—')
})

test('归档摘要把「没拿到条数」和「归档 0 条」分开', () => {
  assert.equal(
    archiveSummary({ archiveStatus: 'ARCHIVED', archivedComments: 5, archivedProducts: 1 }),
    '已归档 5 条评论、1 个商品'
  )
  assert.equal(
    archiveSummary({ archiveStatus: 'ARCHIVED', archivedComments: 0, archivedProducts: 0 }),
    '已归档 0 条评论、0 个商品'
  )
  assert.equal(
    archiveSummary({ archiveStatus: 'ARCHIVED', archivedComments: null, archivedProducts: null }),
    '归档已完成，条数未返回'
  )
  assert.equal(
    archiveSummary({ archiveStatus: 'IN_PROGRESS', archivedComments: 2, archivedProducts: 0 }),
    '抓取/归档进行中：已归档 2 条评论、0 个商品'
  )
  assert.equal(
    archiveSummary({ archiveStatus: 'PARTIAL', archivedComments: 3, archivedProducts: 1 }),
    '部分归档（有任务失败）：已归档 3 条评论、1 个商品'
  )
  assert.equal(
    archiveSummary({ archiveStatus: 'FAILED', archivedComments: 0, archivedProducts: 0 }),
    '归档失败：已归档 0 条评论、0 个商品'
  )
  assert.equal(archiveSummary({ archiveStatus: 'NOT_STARTED' }), '归档未开始（等待员工领取任务）')
  assert.equal(archiveSummary({ archiveStatus: 'UNKNOWN' }), '批次已不存在')
  assert.equal(archiveSummary({}), '还没有触发记录')
})

test('批次链接：没有批次不渲染链接，有批次给「查看批次 #id」', () => {
  assert.equal(triggerBatchLink({ lastBatchId: null }), null)
  assert.equal(triggerBatchLink({ lastBatchId: 19, lastBatchNo: 'CB2026' }), '查看批次 #19')
  assert.equal(triggerBatchLink({ lastBatchId: '19' }), '查看批次 #19')
  assert.equal(triggerBatchLink(null), null)
})

test('采集类型：任务和水位共用同一套中文', () => {
  assert.equal(taskTypeLabel('PRODUCT'), '商品详情')
  assert.equal(taskTypeLabel('COMMENT'), '商品评论')
  assert.equal(taskTypeLabel('comment'), '商品评论')
  assert.equal(taskTypeLabel('SKU_LIST'), '未知采集类型')
  assert.equal(taskTypeLabel(null), '—')
})

test('门禁/去重：中文标签与标签色互不替代', () => {
  assert.equal(gateLabel('PASS'), '已通过')
  assert.equal(gateLabel('REVIEW'), '待复核')
  assert.equal(gateLabel('REJECT'), '未通过')
  assert.equal(gateLabel('DUP'), '重复记录')
  assert.equal(gateLabel('WHATEVER'), '未知门禁结果')
  assert.equal(gateLabel(null), '—')
  assert.equal(gateTagType('PASS'), 'success')
  assert.equal(gateTagType('REVIEW'), 'warning')
  assert.equal(gateTagType('REJECT'), 'danger')
  assert.equal(gateTagType('DUP'), 'info')
  assert.equal(dedupeLabel('UNIQUE'), '未判为重复')
  assert.equal(dedupeLabel('DUPLICATE'), '判为重复')
  assert.equal(dedupeLabel('OTHER'), '未知去重结论')
  assert.equal(dedupeLabel(''), '—')
})

test('风险原因：单值、多值、空值与未知值', () => {
  assert.equal(riskFlagsLabel('SIMILAR_TEXT'), '文本相似')
  assert.equal(riskFlagsLabel('SKU_UNRESOLVED'), '商品 SKU 未识别')
  assert.equal(riskFlagsLabel('SKU_UNRESOLVED,SIMILAR_TEXT'), '商品 SKU 未识别、文本相似')
  assert.equal(riskFlagsLabel('SIMILAR_TEXT、SKU_UNRESOLVED'), '文本相似、商品 SKU 未识别', '中文顿号也要能拆')
  assert.equal(riskFlagsLabel('SIMILAR_TEXT,BRAND_NEW'), '文本相似、其他风险标记')
  assert.equal(riskFlagsLabel('BRAND_NEW'), '其他风险标记')
  assert.equal(riskFlagsLabel(null), '—')
  assert.equal(riskFlagsLabel('  '), '—')
})

test('人工复核状态：英文枚举转中文，未知不冒充', () => {
  assert.equal(reviewStatusLabel('PENDING'), '待处理')
  assert.equal(reviewStatusLabel('CONFIRMED'), '已确认')
  assert.equal(reviewStatusLabel('APPLIED'), '已回流')
  assert.equal(reviewStatusLabel('SUPERSEDED'), '已被替代')
  assert.equal(reviewStatusLabel('NEW'), '未知状态')
  assert.equal(reviewStatusLabel(null), '—')
})
