/**
 * 任务管理（批次/补偿/定时计划）与治理记录的中文展示映射。
 *
 * 只做「值 → 中文」的显示转换：筛选、路由、状态判断和请求体继续用英文枚举。
 * 未知值按字段分别兜底（未知触发方式 / 其他失败原因 / 其他风险标记），缺值统一「—」，
 * 不许把未知值原样丢到页面上——用户看到 `SOURCE_UNREACHABLE` 只会以为是页面坏了。
 */

const TRIGGER_TYPES = {
  MANUAL: '手动触发',
  SCHEDULE: '定时触发'
}

/** 失败原因：标题 + 一句说明（说明只讲「发生了什么」，不写内部实现）。 */
const FAILURE_REASONS = {
  SOURCE_UNREACHABLE: {
    title: '无法连接采集来源',
    hint: '来源请求超时、连接失败，或没有收到有效响应。'
  },
  RESULT_DELIVERY_FAILED: {
    title: '采集结果回传失败',
    hint: '采集已执行，但系统没有成功接收任务结果。'
  },
  TASK_DEADLINE_EXCEEDED: {
    title: '采集任务超时',
    hint: '任务超过截止时间仍未结束，已按失败收敛。'
  },
  SOURCE_FORMAT_CHANGED: {
    title: '来源数据格式异常',
    hint: '来源返回的数据格式不符合当前的解析要求。'
  },
  TARGET_REJECTED: {
    title: '采集目标被拒绝',
    hint: '目标地址不在受控白名单内，或地址格式不合规。'
  },
  REDIRECT_NOT_ALLOWED: {
    title: '来源跳转被拒绝',
    hint: '来源把请求跳转到未授权地址，已按规则拦截。'
  },
  SOURCE_HTTP_ERROR: {
    title: '来源返回错误状态',
    hint: '来源返回了非成功状态码，没有取到评论。'
  },
  SOURCE_EMPTY_BODY: {
    title: '来源响应为空',
    hint: '来源返回了空内容，不足以解析出评论。'
  },
  COLLECT_FAILED: {
    title: '采集执行失败',
    hint: '采集过程中断，未取到完整结果。'
  }
}

const GATES = { PASS: '已通过', REVIEW: '待复核', REJECT: '未通过', DUP: '重复记录' }
const GATE_TAGS = { PASS: 'success', REVIEW: 'warning', REJECT: 'danger', DUP: 'info' }
const DEDUPE = { UNIQUE: '未判为重复', DUPLICATE: '判为重复' }
const RISKS = {
  SIMILAR_TEXT: '文本相似',
  SKU_UNRESOLVED: '商品 SKU 未识别',
  SHORT_TEXT: '文本过短',
  EMOJI_ONLY: '仅表情符号'
}
const REVIEW_STATUS = {
  PENDING: '待处理',
  CONFIRMED: '已确认',
  APPLIED: '已回流',
  SUPERSEDED: '已被替代'
}
const WEEKDAY_CN = ['周一', '周二', '周三', '周四', '周五', '周六', '周日']

function text(v) {
  if (v === null || v === undefined) return ''
  return String(v).trim()
}

function upper(v) {
  return text(v).toUpperCase()
}

/** 触发方式：批次由谁发起。 */
export function triggerTypeLabel(v) {
  const key = upper(v)
  if (!key) return '—'
  return TRIGGER_TYPES[key] || '未知触发方式'
}

/** 失败原因：返回 { code, title, hint }，未知码不冒充已知码。 */
export function failureReason(code) {
  const key = upper(code)
  if (!key) return { code: '', title: '—', hint: '' }
  const hit = FAILURE_REASONS[key]
  if (hit) return { code: key, title: hit.title, hint: hit.hint }
  return { code: key, title: '其他失败原因', hint: '' }
}

export function failureTitle(code) {
  return failureReason(code).title
}

/**
 * 技术详情脱敏：去堆栈、去完整 URL（含查询串与账号信息）、遮住常见凭证参数。
 * 保留异常类型和中文描述，够排查但不外泄内网结构。
 */
export function sanitizeErrorDetail(raw, maxLen = 160) {
  let s = text(raw)
  if (!s) return ''
  // 堆栈行整行删除
  s = s.split(/\r?\n/).filter((line) => !/^\s*at\s+/.test(line)).join(' ')
  s = s.replace(/^(Caused by|Suppressed):\s*/gim, '')
  // URL：整个替换，不留 host/path/query
  s = s.replace(/[a-z][a-z0-9+.-]*:\/\/[^\s"'）)]+/gi, '来源地址（已隐藏）')
  // 常见凭证参数（即使不在 URL 里也遮）
  s = s.replace(/\b(token|access_token|api_key|apikey|secret|password|passwd|sign|signature|access_key)\s*=\s*[^&\s,;]+/gi, '$1=***')
  s = s.replace(/\s+/g, ' ').trim()
  if (s.length > maxLen) s = `${s.slice(0, maxLen)}…`
  return s
}

/**
 * 「版本 / 重试」文案。
 *
 * attempt 是后端每次派发任务时 +1（含首次），所以已重试次数 = attempt - 1；
 * 直接用 attempt 会凭空多算一次，运维会对不上审计里的重派发记录。
 */
export function attemptText(version, attempt) {
  const v = text(version)
  if (!v) return '—'
  const n = Number(attempt)
  if (attempt === null || attempt === undefined || attempt === '' || !Number.isFinite(n)) {
    return `版本 ${v} · 已重试 —`
  }
  return `版本 ${v} · 已重试 ${Math.max(0, n - 1)} 次`
}

/** 执行频率：优先后端中文，缺失时按已核实字段推导。 */
export function frequencyLabel(row) {
  if (!row) return '—'
  const backend = text(row.frequencyText)
  if (backend) return backend
  const type = upper(row.scheduleType)
  const runAt = text(row.runAt)
  const minute = text(row.runAt).slice(3)
  if (type === 'HOURLY') {
    return minute ? `每小时第 ${Number(minute)} 分` : '每小时'
  }
  if (type === 'DAILY' && runAt) return `每天 ${runAt}`
  if (type === 'WEEKLY' && runAt) {
    const day = WEEKDAY_CN[Number(row.weekday) - 1]
    return day ? `每周${day} ${runAt}` : `每周 ${runAt}`
  }
  return '自定义执行规则'
}

function countsText(row) {
  const c = row?.archivedComments
  const p = row?.archivedProducts
  const hasC = c !== null && c !== undefined && c !== ''
  const hasP = p !== null && p !== undefined && p !== ''
  if (!hasC && !hasP) return null
  const cs = hasC ? `${Number(c)} 条评论` : '评论数未知'
  const ps = hasP ? `${Number(p)} 个商品` : '商品数未知'
  return `${cs}、${ps}`
}

/**
 * 归档摘要：提交回执 ≠ 抓取归档。
 * 条数缺失写「条数未返回」，不写 0——否则「没拿到数字」被读成「一条都没归档」。
 */
export function archiveSummary(row) {
  if (!row) return '—'
  if (!row.lastBatchId && !row.archiveStatus) return '还没有触发记录'
  const counts = countsText(row)
  switch (upper(row.archiveStatus)) {
    case 'ARCHIVED':
      return counts ? `已归档 ${counts}` : '归档已完成，条数未返回'
    case 'IN_PROGRESS':
      return counts ? `抓取/归档进行中：已归档 ${counts}` : '抓取/归档进行中，条数未返回'
    case 'PARTIAL':
      return counts ? `部分归档（有任务失败）：已归档 ${counts}` : '部分归档（有任务失败），条数未返回'
    case 'FAILED':
      return counts ? `归档失败：已归档 ${counts}` : '归档失败，条数未返回'
    case 'UNKNOWN':
      return '批次已不存在'
    case 'NOT_STARTED':
      return '归档未开始（等待员工领取任务）'
    default:
      return '归档状态未知'
  }
}

/** 批次链接文案：没有批次返回 null，由模板决定不渲染链接。 */
export function triggerBatchLink(row) {
  if (!row) return null
  const id = text(row.lastBatchId)
  if (!id) return null
  return `查看批次 #${id}`
}

/** 采集类型：任务与水位的类型列共用。 */
export function taskTypeLabel(v) {
  const key = upper(v)
  if (!key) return '—'
  return { PRODUCT: '商品详情', COMMENT: '商品评论' }[key] || '未知采集类型'
}

export function gateLabel(v) {
  const key = upper(v)
  if (!key) return '—'
  return GATES[key] || '未知门禁结果'
}

export function gateTagType(v) {
  return GATE_TAGS[upper(v)] || 'info'
}

export function dedupeLabel(v) {
  const key = upper(v)
  if (!key) return '—'
  return DEDUPE[key] || '未知去重结论'
}

/** 风险原因：接口给 CSV（SKU_UNRESOLVED,SIMILAR_TEXT），逐项映射后按顿号连接。 */
export function riskFlagsLabel(v) {
  const raw = text(v)
  if (!raw) return '—'
  const parts = raw.split(/[,，、;；|]/).map((x) => x.trim()).filter(Boolean)
  if (!parts.length) return '—'
  return parts.map((p) => RISKS[upper(p)] || '其他风险标记').join('、')
}

export function reviewStatusLabel(v) {
  const key = upper(v)
  if (!key) return '—'
  return REVIEW_STATUS[key] || '未知状态'
}
