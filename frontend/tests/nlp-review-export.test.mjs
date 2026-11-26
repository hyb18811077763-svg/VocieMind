import test from 'node:test'
import assert from 'node:assert/strict'
import {
  EXPORT_SCHEMA,
  sourceLabelOf,
  gateReasonLabel,
  sanitizeText,
  parseDoc,
  pickDoc,
  exportFileName,
  buildReviewJson,
  exportMarkdown
} from '../src/utils/nlpReviewExport.mjs'

/** 真实任务 1129 的形状：一版 DeepSeek 兜底 + 后续人工结论 */
const detail = {
  id: 1129,
  govVersion: 15,
  sourceCommentId: 'demo-9601-2026-11-25-9',
  sku: '9601',
  sourceKind: 'PROD',
  status: 'NEED_HUMAN',
  reviewStatus: 'NEED_HUMAN',
  content: '整体一般，广告有点多，其他功能正常。',
  gateReason: 'TAG_UNMAPPED',
  gateSentiment: '差评',
  baiduSentiment: '差评',
  baiduConfidence: 0.988135,
  baiduSkipReason: null,
  tags: null,
  publishTime: '2026-11-25 09:00:00',
  docs: [
    {
      id: 901,
      version: 1,
      status: 'NEED_HUMAN',
      sourceKind: 'DEEPSEEK',
      model: 'deepseek-chat',
      createdAt: '2026-11-26T09:09:16.498303',
      doc: {
        taskKey: '373a6d0623f47a51',
        govVersion: 15,
        sourceCommentId: 'demo-9601-2026-11-25-9',
        sourceKind: 'PROD',
        maskedContent: '整体一般，广告有点多，其他功能正常。',
        triggerReason: 'TAG_UNMAPPED',
        baidu: { sentiment: '差评', confidence: 0.988135, status: 'DONE' },
        deepseek: {
          decision: 'NEED_HUMAN',
          sentiment: -1,
          tags: ['广告骚扰'],
          evidence: ['广告有点多'],
          note: '评论主诉为广告过多，标签树无对应项，转人工确认。'
        },
        javaNote: 'java 校验：标签不在标签树，转人工',
        validated: false,
        checkedAt: '2026-11-26T09:09:16.498303'
      }
    },
    {
      id: 902,
      version: 2,
      status: 'PASSED',
      sourceKind: 'HUMAN',
      model: null,
      createdAt: '2026-11-26T10:00:00',
      doc: { decision: 'PASS', operator: 'hermes', note: '人工确认：广告骚扰', checkedAt: '2026-11-26T10:00:00', tags: ['广告骚扰'] }
    }
  ]
}

test('来源与触发原因：中文化 + 未知兜底 + 空值', () => {
  assert.equal(sourceLabelOf('DEEPSEEK'), 'DeepSeek 复核')
  assert.equal(sourceLabelOf('human'), '人工结论')
  assert.equal(sourceLabelOf('ODD'), '其他来源（ODD）')
  assert.equal(sourceLabelOf(''), '未记录')
  assert.equal(gateReasonLabel('TAG_UNMAPPED'), '标签无法映射到标签树')
  assert.equal(gateReasonLabel('LOW_CONFIDENCE'), '百度置信度低于阈值')
  assert.equal(gateReasonLabel('NEW_REASON'), '其他复核触发原因（NEW_REASON）')
  assert.equal(gateReasonLabel(null), '未记录')
})

test('脱敏：URL、密钥参数、Bearer、堆栈行都清掉', () => {
  const dirty = [
    '请求失败：http://127.0.0.1:8080/api/nlp/run?token=abc123&sku=9601',
    'Authorization: Bearer eyJhbGciOi.xxx.yyy',
    'java.lang.IllegalStateException: boom',
    '\tat com.xiaomi.eagle.nlp.DeepSeekReviewService.call(DeepSeekReviewService.java:88)'
  ].join('\n')
  const clean = sanitizeText(dirty)
  assert.doesNotMatch(clean, /127\.0\.0\.1/)
  assert.doesNotMatch(clean, /abc123/)
  assert.doesNotMatch(clean, /eyJhbGci/)
  assert.doesNotMatch(clean, /^\s*at /m)
  assert.match(clean, /地址已移除/)
  assert.match(sanitizeText('重试 token=abc123&sku=9601'), /token=\*\*\*/)
})

test('解析：对象与字符串都支持，坏 JSON 不抛异常', () => {
  assert.equal(parseDoc({ doc: { a: 1 } }).ok, true)
  assert.equal(parseDoc({ doc: '{"a":1}' }).ok, true)
  const bad = parseDoc({ doc: '{not json' })
  assert.equal(bad.ok, false)
  assert.equal(bad.raw, '{not json')
  assert.equal(parseDoc(null).ok, false)
})

test('版本选择：按 id 精确命中，找不到返回 null（不回落最新版）', () => {
  assert.equal(pickDoc(detail, 901).version, 1)
  assert.equal(pickDoc(detail, '902').version, 2)
  assert.equal(pickDoc(detail, 999), null)
  assert.equal(pickDoc(detail, ''), null)
})

test('导出时间带本地时区偏移，不用 UTC 的 toISOString', () => {
  const now = new Date(2026, 10, 26, 20, 8, 30)
  const json = buildReviewJson(detail, detail.docs[0], now)
  assert.match(json.exportedAt, /^2026-11-26T20:08:30[+-]\d{2}:\d{2}$/)
  const md = exportMarkdown(detail, detail.docs[0], now)
  assert.match(md, /\| 导出于 \| 2026-11-26 20:08:30 \|/)
})

test('文件名：任务 + 版本 + 扩展名', () => {
  assert.equal(exportFileName(detail, detail.docs[0], 'json'), 'nlp-review-1129-v1.json')
  assert.equal(exportFileName(detail, detail.docs[1], 'md'), 'nlp-review-1129-v2.md')
  assert.equal(exportFileName({ id: 7 }, { version: null }, 'md'), 'nlp-review-7-v0.md')
})

test('JSON 导出：带追溯信息，不含 javaNote / taskKey', () => {
  const json = buildReviewJson(detail, detail.docs[0], new Date('2026-11-26T10:00:00Z'))
  assert.equal(json.schema, EXPORT_SCHEMA)
  assert.equal(json.document.taskId, 1129)
  assert.equal(json.document.docId, 901)
  assert.equal(json.document.version, 1)
  assert.equal(json.document.sourceLabel, 'DeepSeek 复核')
  assert.equal(json.document.generatedAt, '2026-11-26T09:09:16.498303')
  assert.equal(json.task.sku, '9601')
  assert.equal(json.baidu.confidence, 0.988135)
  assert.equal(json.review.deepseekDecision, 'NEED_HUMAN')
  assert.equal(json.review.deepseekTags[0], '广告骚扰')
  assert.equal(json.review.triggerReason, 'TAG_UNMAPPED')
  assert.equal(json.humanConclusion, null)
  const text = JSON.stringify(json)
  assert.doesNotMatch(text, /javaNote/)
  assert.doesNotMatch(text, /taskKey/)
  assert.match(json.note, /后续人工结论（v2）/)
})

test('JSON 导出：人工版本单独成块，等于该版本自身内容', () => {
  const json = buildReviewJson(detail, detail.docs[1])
  assert.equal(json.document.sourceLabel, '人工结论')
  assert.equal(json.humanConclusion.decision, 'PASS')
  assert.equal(json.humanConclusion.operator, 'hermes')
  assert.equal(json.note, undefined)
})

test('JSON 导出：坏版本按原文导出并标不可用，不换成另一版', () => {
  const broken = { ...detail, docs: [{ id: 903, version: 3, sourceKind: 'DEEPSEEK', status: 'FAILED', createdAt: '2026-11-26T11:00:00', doc: '{"unfinished":' }] }
  const json = buildReviewJson(broken, broken.docs[0])
  assert.equal(json.document.version, 3)
  assert.equal(json.review.available, false)
  assert.match(json.review.reason, /无法解析/)
  assert.equal(json.review.raw, '{"unfinished":')
  assert.equal(json.review.deepseekDecision, undefined)
})

test('Markdown：四个板块齐全，缺失字段写未记录', () => {
  const md = exportMarkdown(detail, detail.docs[0], new Date('2026-11-26T10:00:00Z'))
  assert.match(md, /^# NLP 复核文档 · 任务 1129 · v1/m)
  assert.match(md, /## 版本信息/)
  assert.match(md, /## 原评论/)
  assert.match(md, /## 百度初判/)
  assert.match(md, /## 触发兜底原因/)
  assert.match(md, /## 复核结论/)
  assert.match(md, /整体一般，广告有点多/)
  assert.match(md, /情感：差评/)
  assert.match(md, /置信度：0\.988135/)
  assert.match(md, /标签无法映射到标签树（TAG_UNMAPPED）/)
  assert.match(md, /DeepSeek 复核（v1）/)
  assert.match(md, /情感：差评（-1）/)
  assert.match(md, /是否通过校验：否/)
  assert.match(md, /后续人工结论（v2）/)
  assert.doesNotMatch(md, /java 校验/)
})

test('Markdown：人工结论标明来源版本，不混入 DeepSeek 段', () => {
  const md = exportMarkdown(detail, detail.docs[1])
  assert.match(md, /结论来源：人工结论（v2）/)
  assert.match(md, /操作人：hermes/)
  assert.doesNotMatch(md, /DeepSeek 复核（v2）/)
})

test('Markdown：空任务字段不产生 undefined / null 字面量', () => {
  const empty = { id: 5, docs: [{ id: 1, version: 1, sourceKind: 'DEEPSEEK', doc: {} }] }
  const md = exportMarkdown(empty, empty.docs[0])
  assert.doesNotMatch(md, /undefined/)
  assert.doesNotMatch(md, /\bnull\b/)
  assert.match(md, /未记录/)
  assert.match(md, /该版本正文没有可导出的业务字段/)
})

test('Markdown：商品与治理版本写入版本信息表', () => {
  const md = exportMarkdown(detail, detail.docs[0])
  assert.match(md, /\| 商品 SKU \| 9601 \|/)
  assert.match(md, /\| 治理版本 \| 15 \|/)
})
