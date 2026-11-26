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
    deliverables: Array.isArray(engine.deliverables) ? engine.deliverables : [],
    dataStatus: engine.dataStatus || answer.dataStatus || p.dataStatus || '',
    dataStatusReasons: engine.dataStatusReasons || answer.dataStatusReasons || p.dataStatusReasons || [],
    raw: engine
  }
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
  const direct = engine.evidence
  if (Array.isArray(direct) && direct.length) return direct
  if (Array.isArray(engine.evidencePoints) && engine.evidencePoints.length) {
    return engine.evidencePoints.map((t) => (t && typeof t === 'object' ? t : { text: String(t) }))
  }
  if (Array.isArray(engine.items) && engine.items.length) return engine.items
  return []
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

