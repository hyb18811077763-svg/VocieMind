/**
 * NLP 复核文档导出（JSON / Markdown）。
 *
 * <p>导出的唯一来源是已保存的文档版本（MySQL {@code nlp_review_doc.doc_json}），
 * 已由 {@code GET /api/nlp/tasks/{id}} 按任务 + 数据集 + SKU 授权返回；
 * 这里不再发任何请求，也不调用百度 / DeepSeek——「下载」不能顺手产生一次新的复核。
 *
 * <p>三个原则：
 * <ol>
 *   <li>严格对应当前选中的那一个文档版本；历史版本 JSON 解析失败就导出原文并标记不可用，
 *       绝不静默换成相邻版本（那会让人以为旧结论是新的）。</li>
 *   <li>只导出用户可见的业务字段：内部提示词、javaNote、堆栈、内网地址、密钥参数一律剔除。</li>
 *   <li>字段缺失写「未记录」，人工结论单独成段并标明来源版本，旧版不混入后续结论。</li>
 * </ol>
 */

export const EXPORT_SCHEMA = 'voicemind-nlp-review/v1'

const blank = (v) => v === undefined || v === null || String(v).trim() === ''

const SOURCE_LABEL = { DEEPSEEK: 'DeepSeek 复核', HUMAN: '人工结论', TEST: '联调占位' }

export function sourceLabelOf(kind) {
  const key = blank(kind) ? '' : String(kind).trim().toUpperCase()
  if (!key) return '未记录'
  return SOURCE_LABEL[key] || `其他来源（${kind}）`
}

const GATE_REASON = {
  TAG_UNMAPPED: '标签无法映射到标签树',
  LOW_CONFIDENCE: '百度置信度低于阈值',
  MIXED_SENTIMENT: '混合情感',
  NO_SENTIMENT: '百度未给出情感结论',
  EMPTY_TAGS: '标签为空'
}

export function gateReasonLabel(reason) {
  if (blank(reason)) return '未记录'
  const key = String(reason).trim().toUpperCase()
  return GATE_REASON[key] || `其他复核触发原因（${reason}）`
}

const SENTIMENT_NUM = { 1: '好评', 0: '中性', '-1': '差评' }

function sentimentText(v) {
  if (blank(v)) return ''
  if (typeof v === 'number' || /^-?\d+$/.test(String(v))) {
    const label = SENTIMENT_NUM[String(Number(v))]
    return label ? `${label}（${v}）` : String(v)
  }
  return String(v)
}

/**
 * 清理不适合外发的文本：URL、查询串里的密钥、Authorization、堆栈行。
 * 导出文件会被转发到邮件和 IM，脱敏必须在这里做，不能指望使用方自己删。
 */
export function sanitizeText(value, limit = 2000) {
  if (blank(value)) return ''
  let s = String(value)
  s = s.replace(/\r/g, '')
  s = s.split('\n').filter((line) => !/^\s*(at\s+[\w.$]+\(|at\s+[\w.$]+\s*\()/.test(line)).join('\n')
  s = s.replace(/[A-Za-z][A-Za-z0-9+.-]*:\/\/[^\s"'）)]+/g, '［内部地址已移除］')
  s = s.replace(/((?:access[_-]?key|secret|token|sign|signature|password|passwd|api[_-]?key)\s*[=:]\s*)[^\s&"',;]+/gi, '$1***')
  s = s.replace(/\bBearer\s+[A-Za-z0-9._-]+/gi, 'Bearer ***')
  s = s.replace(/\n{3,}/g, '\n\n').trim()
  return s.length > limit ? `${s.slice(0, limit)}…（已截断）` : s
}

/** 后端把 doc_json 解析成对象；解析失败时它是原始字符串。两种都要能处理 */
export function parseDoc(doc) {
  if (!doc) return { ok: false, value: null, raw: '' }
  const raw = doc.doc
  if (raw && typeof raw === 'object') return { ok: true, value: raw, raw: '' }
  if (blank(raw)) return { ok: false, value: null, raw: '' }
  try {
    const parsed = JSON.parse(String(raw))
    if (parsed && typeof parsed === 'object') return { ok: true, value: parsed, raw: '' }
    return { ok: false, value: null, raw: String(raw) }
  } catch (e) {
    return { ok: false, value: null, raw: String(raw) }
  }
}

function docsOf(detail) {
  return Array.isArray(detail?.docs) ? detail.docs : []
}

/** 按 id 找到选中的版本；找不到就返回 null（绝不回落到最新版） */
export function pickDoc(detail, docId) {
  if (blank(docId)) return null
  return docsOf(detail).find((d) => String(d.id) === String(docId)) || null
}

export function docVersionText(doc) {
  if (!doc || blank(doc.version)) return '未记录'
  return `v${doc.version}`
}

/**
 * 导出时间给本地时区偏移（2026-11-26T20:08:30+08:00），不用 toISOString：
 * toISOString 是 UTC，和版本里服务端给的本地时间（19:12:49）并排出现会差 8 小时。
 */
function isoLocal(d) {
  const p = (n) => String(n).padStart(2, '0')
  const off = -d.getTimezoneOffset()
  const sign = off >= 0 ? '+' : '-'
  const abs = Math.abs(off)
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}T${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}${sign}${p(Math.floor(abs / 60))}:${p(abs % 60)}`
}

function fmtTime(v) {
  if (blank(v)) return ''
  return String(v).replace('T', ' ').slice(0, 19)
}

function baiduOf(docValue, detail) {
  const baidu = (docValue && docValue.baidu) || {}
  const sentiment = blank(baidu.sentiment) ? (blank(detail?.baiduSentiment) ? '' : detail.baiduSentiment) : baidu.sentiment
  const confidence = blank(baidu.confidence) ? detail?.baiduConfidence : baidu.confidence
  const status = blank(baidu.status) ? (blank(detail?.baiduSkipReason) ? '' : detail.baiduSkipReason) : baidu.status
  return {
    sentiment: blank(sentiment) ? '' : String(sentiment),
    confidence: blank(confidence) ? '' : Number(confidence),
    status: blank(status) ? '' : String(status)
  }
}

/** 该版本之后是否存在人工结论：用于「旧版不混入后续结论」的提示 */
function laterHumanDoc(detail, doc) {
  const v = Number(doc?.version)
  return docsOf(detail).find(
    (d) => String(d.sourceKind).toUpperCase() === 'HUMAN' && Number(d.version) > v
  ) || null
}

function reviewFields(doc, parsed) {
  if (!parsed.ok) {
    return {
      available: false,
      reason: blank(parsed.raw) ? '该版本没有可解析的复核正文' : '该版本正文无法解析，已按原文导出',
      raw: sanitizeText(parsed.raw, 8000)
    }
  }
  const v = parsed.value || {}
  const ds = (v.deepseek && typeof v.deepseek === 'object') ? v.deepseek : null
  const out = {}
  if (!blank(v.maskedContent)) out.maskedContent = sanitizeText(v.maskedContent)
  if (!blank(v.triggerReason)) out.triggerReason = String(v.triggerReason)
  if (!blank(v.govVersion)) out.govVersion = v.govVersion
  if (!blank(v.sourceCommentId)) out.sourceCommentId = String(v.sourceCommentId)
  if (!blank(v.decision)) out.decision = String(v.decision)
  if (!blank(v.operator)) out.operator = String(v.operator)
  if (!blank(v.note)) out.note = sanitizeText(v.note)
  if (!blank(v.checkedAt)) out.checkedAt = String(v.checkedAt)
  if (Array.isArray(v.tags)) out.tags = v.tags.map((t) => String(t))
  if (typeof v.validated === 'boolean') out.validated = v.validated
  if (ds) {
    if (!blank(ds.decision)) out.deepseekDecision = String(ds.decision)
    if (!blank(ds.sentiment)) out.deepseekSentiment = ds.sentiment
    if (Array.isArray(ds.tags)) out.deepseekTags = ds.tags.map((t) => String(t))
    if (Array.isArray(ds.evidence)) out.deepseekEvidence = ds.evidence.map((e) => sanitizeText(e, 200))
    if (!blank(ds.note)) out.deepseekNote = sanitizeText(ds.note)
    if (!blank(ds.reason)) out.deepseekReason = sanitizeText(ds.reason)
  }
  // 没有任何可读字段：明确写不可用，而不是给一份空对象
  if (!Object.keys(out).length) {
    return { available: false, reason: '该版本正文没有可导出的业务字段', raw: '' }
  }
  return { available: true, ...out }
}

export function exportFileName(detail, doc, ext) {
  const taskId = blank(detail?.id) ? 'unknown' : String(detail.id)
  const version = blank(doc?.version) ? '0' : String(doc.version)
  return `nlp-review-${taskId}-v${version}.${ext}`
}

/** 结构化 JSON：留存与二次整理用，字段与界面同一份版本 */
export function buildReviewJson(detail, doc, now = new Date()) {
  const parsed = parseDoc(doc)
  const review = reviewFields(doc, parsed)
  const baidu = baiduOf(parsed.value, detail)
  const human = String(doc?.sourceKind || '').toUpperCase() === 'HUMAN'
  const payload = {
    schema: EXPORT_SCHEMA,
    exportedAt: isoLocal(now),
    document: {
      docId: doc?.id ?? null,
      taskId: detail?.id ?? null,
      version: doc?.version ?? null,
      sourceKind: doc?.sourceKind || '',
      sourceLabel: sourceLabelOf(doc?.sourceKind),
      model: doc?.model || '',
      docStatus: doc?.status || '',
      generatedAt: doc?.createdAt || ''
    },
    task: {
      sku: detail?.sku ?? null,
      govVersion: detail?.govVersion ?? null,
      sourceCommentId: detail?.sourceCommentId ?? '',
      sourceKind: detail?.sourceKind ?? '',
      publishTime: detail?.publishTime ?? '',
      reviewStatus: detail?.reviewStatus ?? '',
      tags: blank(detail?.tags) ? '' : String(detail.tags),
      content: sanitizeText(detail?.content)
    },
    baidu: {
      sentiment: baidu.sentiment,
      confidence: Number.isFinite(baidu.confidence) ? baidu.confidence : null,
      status: baidu.status
    },
    gate: {
      reason: blank(detail?.gateReason) ? '' : String(detail.gateReason),
      reasonLabel: gateReasonLabel(detail?.gateReason),
      sentiment: detail?.gateSentiment ?? '',
      tag: detail?.gateTag ?? '',
      threshold: detail?.gateThreshold ?? ''
    },
    review,
    humanConclusion: human
      ? { decision: review.decision || '', operator: review.operator || '', note: review.note || '', tags: review.tags || [] }
      : null
  }
  if (!human) {
    const later = laterHumanDoc(detail, doc)
    if (later) {
      payload.note = `该任务存在后续人工结论（v${later.version}），本文件仅对应 v${doc?.version}`
    }
  }
  return payload
}

const NA = '未记录'

function listText(arr) {
  if (!Array.isArray(arr) || !arr.length) return NA
  return arr.map((x) => String(x)).join('、')
}

/** Markdown：给人读的版本，字段缺失写「未记录」而不是留空 */
export function exportMarkdown(detail, doc, now = new Date()) {
  const parsed = parseDoc(doc)
  const review = reviewFields(doc, parsed)
  const baidu = baiduOf(parsed.value, detail)
  const human = String(doc?.sourceKind || '').toUpperCase() === 'HUMAN'
  const lines = []
  lines.push(`# NLP 复核文档 · 任务 ${detail?.id ?? '—'} · ${docVersionText(doc)}`)
  lines.push('')
  lines.push('> 由 VoiceMind 已保存的复核版本生成；导出过程不调用百度 / DeepSeek，也不修改任务状态。')
  lines.push('')

  lines.push('## 版本信息')
  lines.push('')
  lines.push('| 项目 | 内容 |')
  lines.push('| --- | --- |')
  lines.push(`| 任务 ID | ${blank(detail?.id) ? NA : detail.id} |`)
  lines.push(`| 文档 ID | ${blank(doc?.id) ? NA : doc.id} |`)
  lines.push(`| 文档版本 | ${docVersionText(doc)} |`)
  lines.push(`| 来源 | ${sourceLabelOf(doc?.sourceKind)} |`)
  lines.push(`| 模型 | ${blank(doc?.model) ? NA : doc.model} |`)
  lines.push(`| 文档状态 | ${blank(doc?.status) ? NA : doc.status} |`)
  lines.push(`| 生成时间 | ${blank(doc?.createdAt) ? NA : fmtTime(doc.createdAt)} |`)
  lines.push(`| 商品 SKU | ${blank(detail?.sku) ? '全盘' : detail.sku} |`)
  lines.push(`| 治理版本 | ${blank(detail?.govVersion) ? NA : detail.govVersion} |`)
  lines.push(`| 导出于 | ${fmtTime(isoLocal(now))} |`)
  lines.push('')

  lines.push('## 原评论')
  lines.push('')
  const content = sanitizeText(detail?.content)
  lines.push(content ? `> ${content.replace(/\n/g, '\n> ')}` : NA)
  if (review.available && review.maskedContent && review.maskedContent !== content) {
    lines.push('')
    lines.push(`脱敏副本：${review.maskedContent}`)
  }
  lines.push('')

  lines.push('## 百度初判')
  lines.push('')
  if (baidu.sentiment) {
    lines.push(`- 情感：${baidu.sentiment}`)
    lines.push(`- 置信度：${blank(baidu.confidence) ? NA : baidu.confidence}`)
  } else {
    lines.push(`- 初判：${NA}`)
  }
  if (baidu.status) lines.push(`- 状态：${baidu.status}`)
  if (!blank(detail?.baiduSkipReason)) lines.push(`- 跳过原因：${detail.baiduSkipReason}`)
  lines.push('')

  lines.push('## 触发兜底原因')
  lines.push('')
  lines.push(`- 触发原因：${gateReasonLabel(detail?.gateReason)}${blank(detail?.gateReason) ? '' : `（${detail.gateReason}）`}`)
  if (!blank(detail?.gateSentiment)) lines.push(`- 触发时情感：${detail.gateSentiment}`)
  if (!blank(detail?.gateTag)) lines.push(`- 触发时标签：${detail.gateTag}`)
  if (!blank(detail?.gateThreshold)) lines.push(`- 阈值：${detail.gateThreshold}`)
  lines.push('')

  lines.push('## 复核结论')
  lines.push('')
  if (!review.available) {
    lines.push(`- 状态：${review.reason}`)
    if (review.raw) {
      lines.push('')
      lines.push('```')
      lines.push(review.raw)
      lines.push('```')
    }
  } else if (human) {
    lines.push(`- 结论来源：人工结论（${docVersionText(doc)}）`)
    lines.push(`- 结论：${review.decision || NA}`)
    lines.push(`- 操作人：${review.operator || NA}`)
    lines.push(`- 标签：${listText(review.tags)}`)
    lines.push(`- 说明：${review.note || NA}`)
    lines.push(`- 确认时间：${blank(review.checkedAt) ? NA : fmtTime(review.checkedAt)}`)
  } else {
    lines.push(`- 结论来源：DeepSeek 复核（${docVersionText(doc)}）`)
    lines.push(`- 结论：${review.deepseekDecision || review.decision || NA}`)
    if (!blank(review.deepseekSentiment)) lines.push(`- 情感：${sentimentText(review.deepseekSentiment)}`)
    lines.push(`- 标签：${listText(review.deepseekTags && review.deepseekTags.length ? review.deepseekTags : review.tags)}`)
    lines.push(`- 证据片段：${listText(review.deepseekEvidence)}`)
    lines.push(`- 说明：${review.deepseekNote || review.note || NA}`)
    lines.push(`- 是否通过校验：${typeof review.validated === 'boolean' ? (review.validated ? '是' : '否') : NA}`)
  }
  lines.push('')

  if (!human) {
    const later = laterHumanDoc(detail, doc)
    if (later) {
      lines.push(`> 注：该任务存在后续人工结论（v${later.version}），本文件仅对应 ${docVersionText(doc)}，未纳入后续改动。`)
      lines.push('')
    }
  }
  return lines.join('\n')
}

/** 下载：本地 Blob，不经过后端；UTF-8 显式声明，中文文件名由调用方传入 */
export function downloadText(filename, text, mime) {
  const blob = new Blob([text], { type: `${mime};charset=utf-8` })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = filename
  document.body.appendChild(a)
  a.click()
  a.remove()
  setTimeout(() => URL.revokeObjectURL(url), 5000)
}
