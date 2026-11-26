/**
 * 数值归一化工具。
 *
 * <p>后端为避免前端 JS 精度丢失，把所有 Long 序列化成了字符串（"4200"）。
 * 图表库（ECharts）拿到字符串会做内部算术，导致旭日图等角度类图形布局塌陷，
 * 因此在 API 层统一把「可安全转数字的字符串」转回数字。
 */

/** 这些字段保持字符串（ID 不参与图表计算，且需保留精度） */
const KEEP_AS_STRING = new Set(['id', 'platformCommentId'])

/** 安全转数字 */
export const num = (v, d = 0) => {
  if (v === null || v === undefined || v === '') return d
  const x = Number(v)
  return Number.isFinite(x) ? x : d
}

/** 递归把数字字符串转回数字 */
export function numify(value) {
  if (Array.isArray(value)) return value.map(numify)
  if (!value || typeof value !== 'object') return value
  const out = {}
  Object.keys(value).forEach((k) => {
    const v = value[k]
    if (KEEP_AS_STRING.has(k)) {
      out[k] = v
    } else if (typeof v === 'string' && v.trim() !== '' && !Number.isNaN(Number(v))) {
      out[k] = Number(v)
    } else if (v && typeof v === 'object') {
      out[k] = numify(v)
    } else {
      out[k] = v
    }
  })
  return out
}

/**
 * 标签树 → 图表树。
 *
 * <p>父节点的 value 是「命中该模块的评论数」，而子节点之和可能大于它
 * （一条评论可命中同一模块下的多个三级对象）。ECharts 要求父子 value 一致，
 * 否则角度计算塌陷。这里让父节点不带 value，由 ECharts 按子节点求和。
 */
export function chartTree(nodes) {
  const walk = (list) =>
    (list || [])
      .filter((n) => num(n.value) > 0 || (n.children && n.children.length))
      .map((n) => {
        const kids = walk(n.children)
        const o = { name: n.name }
        if (kids.length) {
          o.children = kids
        } else {
          o.value = num(n.value)
        }
        return o
      })
  return walk(nodes)
}
