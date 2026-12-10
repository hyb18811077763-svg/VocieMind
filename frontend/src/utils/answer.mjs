// 纯函数：把一次问答的回执（实时事件或历史记录）归一成卡片可渲染结构。
// 不依赖 vue / axios，历史上能在 node --test 里直接验。
/** 把 completed/answer 的负载摊平成卡片可渲染的结构（字段名兼容多种写法）。
 * 导出给历史消息复用：同一份回答，实时与回放必须走同一套归一化，否则历史卡片会比实时少字段。 */
export function normalizeAnswer(payload) {
  const p = payload || {}
  const answer = p.answer || p.result || p.output || p
  // 历史消息多一层：content.answer 是整份回执，真正的引擎回答在 content.answer.answer 里。
  // 不往下走这一层，回放出来的卡片就只有一行文本，指标/证据/影响全丢。
  const engine = answer.answer && typeof answer.answer === 'object' ? answer.answer : answer
  const conditions = Array.isArray(engine.conditions)
    ? engine.conditions
    : (Array.isArray(answer.conditions) ? answer.conditions : (Array.isArray(p.conditions) ? p.conditions : []))
  const candidates = engine.candidates || answer.candidates || p.candidates
    || engine.clarification?.candidates || answer.clarification?.candidates || p.clarification?.candidates || []
  const metrics = metricsOfAnswer(engine.metrics)
  const evidence = evidenceOfAnswer(engine)
  const sections = Array.isArray(engine.sections)
    ? engine.sections
    : sectionsFromFields(engine)
  return {
    conclusion: engine.conclusion || engine.summary || engine.headline || engine.text || engine.answerText || '',
    sections,
    conditions,
    candidates: Array.isArray(candidates) ? candidates : [],
    metrics,
    evidence,
    // 图表只做形状适配：数字仍是后端给的，这里不重算差评率 / 占比
    charts: chartsOf(p, answer, engine),
    deliverables: Array.isArray(engine.deliverables) ? engine.deliverables : [],
    dataStatus: engine.dataStatus || answer.dataStatus || p.dataStatus || '',
    dataStatusReasons: engine.dataStatusReasons || answer.dataStatusReasons || p.dataStatusReasons || [],
    partial: engine.partial === true || answer.partial === true || p.partial === true,
    deliveryStatus: engine.deliveryStatus || answer.deliveryStatus || p.deliveryStatus || '',
    missingItems: engine.missingItems || answer.missingItems || p.missingItems || [],
    demoSource: engine.demoSource === true || answer.demoSource === true || p.demoSource === true,
    raw: engine
  }
}

/**
 * 可信图表优先（trusted.chartSeries，含 L6 逐日点）。
 * 窗口被判定不一致时只画可信序列，不再把旧引擎的 chartData 混进来。
 * 没有 trusted 的旧记录，退回 chartData / evidence.charts / tagStats。
 */
function chartsOf(payload, answer, engine) {
  const trusted = trustedOf(payload, answer)
  const series = Array.isArray(trusted?.chartSeries) ? trusted.chartSeries : null
  const out = []
  const seen = new Set()
  const push = (chart) => {
    const view = adaptChart(chart)
    if (!view) return
    const key = `${view.type}|${view.title}|${view.categories.join('|')}`
    if (seen.has(key)) return
    seen.add(key)
    out.push(view)
  }
  if (series) series.forEach(push)
  if (!series || !legacyChartsSuppressed(trusted, engine)) {
    push(engine.chartData)
    const block = engine.evidence
    if (block && Array.isArray(block.charts)) block.charts.forEach(push)
    if (Array.isArray(engine.charts)) engine.charts.forEach(push)
    if (!out.some((chart) => chart.type === 'pie')) push(pieFromTags(engine.tagStats))
  }
  return out
}

function trustedOf(payload, answer) {
  if (payload?.trusted && typeof payload.trusted === 'object') return payload.trusted
  if (answer?.trusted && typeof answer.trusted === 'object') return answer.trusted
  return null
}

function legacyChartsSuppressed(trusted, engine) {
  if (engine?.legacyDropped) return true
  if (engine?.evidence && engine.evidence.skipped === true) return true
  const missing = trusted?.missingData
  if (!Array.isArray(missing)) return false
  return missing.some((item) => {
    const text = String(item)
    return text.includes('已丢弃') || text.includes('口径不一致')
  })
}

/** 已是迷你图结构就原样用；L6 逐日点只有 date/total/negative，拆成两条计数序列，不算比率。 */
function adaptChart(chart) {
  if (!chart || typeof chart !== 'object') return null
  if (Array.isArray(chart.categories) && Array.isArray(chart.series)) {
    const series = chart.series
      .filter((item) => item && Array.isArray(item.data))
      .map((item) => ({ name: item.name || '', data: item.data }))
    if (!series.length || !chart.categories.length) return null
    if (!series.some((item) => item.data.some((value) => value !== null && value !== undefined))) return null
    return {
      type: chart.type || 'line',
      title: chart.title || '图表',
      unit: chart.unit || '',
      countUnit: chart.countUnit || '',
      dualAxis: chart.dualAxis === true,
      categories: chart.categories.map((item) => String(item)),
      series
    }
  }
  if (Array.isArray(chart.points) && chart.points.length) {
    const categories = chart.points.map((point) => axisDate(point?.date))
    const total = chart.points.map((point) => point?.total ?? null)
    const negative = chart.points.map((point) => point?.negative ?? null)
    if (![...total, ...negative].some((value) => value !== null && value !== undefined)) return null
    return {
      type: 'line',
      title: chart.title || '逐日评论量',
      unit: '条',
      countUnit: '',
      dualAxis: false,
      categories,
      series: [
        { name: '评论量', data: total },
        { name: '负面评论', data: negative }
      ]
    }
  }
  return null
}

function pieFromTags(tagStats) {
  if (!Array.isArray(tagStats) || !tagStats.length) return null
  const rows = tagStats.filter((row) => row && row.tagName && row.sharePct !== null && row.sharePct !== undefined).slice(0, 6)
  if (!rows.length) return null
  return {
    type: 'pie',
    title: '差评标签占比',
    unit: '%',
    categories: rows.map((row) => String(row.tagName)),
    series: [{ name: '占负面评论', data: rows.map((row) => row.sharePct) }]
  }
}

function axisDate(value) {
  const text = value == null ? '' : String(value)
  const match = text.match(/^\d{4}-(\d{2}-\d{2})/)
  return match ? match[1] : text
}

/** 指标：数组直接用；老回答是 {key: value|object} 映射；value 为 unknown 的不要冒充数字 */
function metricsOfAnswer(raw) {
  if (Array.isArray(raw)) return raw.filter((m) => m && m.value !== 'unknown')
  if (!raw || typeof raw !== 'object') return []
  return Object.entries(raw)
    .filter(([, v]) => v !== 'unknown' && v !== null && v !== undefined)
    .map(([key, v]) => (v && typeof v === 'object' ? { metricId: key, ...v } : { metricId: key, name: key, value: v }))
}

/** 证据：数组 / evidencePoints 字符串 / {skipped:true} 对象三种写法 */
function evidenceOfAnswer(engine) {
  if (!engine || typeof engine !== 'object') return []
  // 字段优先级：evidence > quotes（Harness 同时输出 answer.quotes）> evidencePoints > items。
  // 多字段同时存在时按稳定 ID 去重，避免同一评论出现两张卡。
  const sources = [engine.evidence, engine.quotes, engine.evidencePoints, engine.items]
  const out = []
  const seen = new Set()
  for (const source of sources) {
    if (!Array.isArray(source)) continue
    for (const raw of source) {
      const item = normalizeEvidence(raw)
      if (!item) continue
      const id = item.commentId ?? item.officialKey ?? item.id
      const key = id == null || id === '' ? `text:${item.text || item.content || ''}` : `id:${id}`
      if (seen.has(key)) continue
      seen.add(key)
      out.push(item)
    }
  }
  return out
}

function normalizeEvidence(raw) {
  if (raw == null) return null
  if (typeof raw === 'string') {
    const text = raw.trim()
    return text ? { text, content: text } : null
  }
  if (typeof raw !== 'object') return null
  const content = raw.content ?? raw.text ?? raw.quote ?? raw.review ?? ''
  const text = raw.text ?? content
  if (!String(content || text || '').trim() && raw.commentId == null && raw.id == null) return null
  return {
    ...raw,
    commentId: raw.commentId ?? raw.id,
    text: String(text || ''),
    content: String(content || text || '')
  }
}

/** 老回答没有 sections 数组，但有 impact / causes / actions 三段：拼成同样的卡片结构 */
function sectionsFromFields(engine) {
  const out = []
  if (typeof engine.impact === 'string' && engine.impact.trim()) out.push({ title: '影响', text: engine.impact })
  if (Array.isArray(engine.causes) && engine.causes.length) {
    out.push({ title: '可能原因', text: engine.causes.filter(Boolean).join('\n') })
  }
  if (typeof engine.trend === 'string' && engine.trend.trim()) out.push({ title: '趋势', text: engine.trend })
  if (Array.isArray(engine.actions) && engine.actions.length) {
    out.push({
      title: '建议',
      text: engine.actions.map((a) => {
        if (!a || typeof a !== 'object') return String(a)
        const tag = [a.priority, a.owner].filter(Boolean).join(' · ')
        return tag ? `${tag}：${a.text || ''}` : String(a.text || '')
      }).filter(Boolean).join('\n')
    })
  }
  if (typeof engine.suggestion === 'string' && engine.suggestion.trim()) out.push({ title: '建议', text: engine.suggestion })
  return out
}

