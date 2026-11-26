<script setup>
import { computed } from 'vue'
import AnswerEvidence from './AnswerEvidence.vue'
import AssistantMiniChart from './AssistantMiniChart.vue'

/**
 * 单条消息：用户气泡 或 助手卡片。
 *
 * 助手卡片按研判报告固定四段：结论（带风险等级）/ 证据 / 影响 / 建议，
 * 末尾口径脚注，再跟数据回显。老历史只有 headline + points 时降级渲染，不出现空白卡。
 */
const props = defineProps({
  message: { type: Object, required: true }
})

const emit = defineEmits(['jump', 'retry', 'ask'])

const isUser = computed(() => props.message.role === 'user')

const INTENT_LABEL = {
  RANKING: '商品排名',
  SKU_STATUS: '单品状态',
  TREND: '趋势变化',
  NEGATIVE_REASON: '差评原因',
  OVERVIEW: '全盘概览',
  ALERT_FOLLOW: '预警跟进',
  AGENT: '工具分析'
}

const status = computed(() => props.message.status || 'OK')

const conclusion = computed(() => props.message.conclusion || props.message.headline || '')
/** 路由视图（旧消息没有该字段）：只展示公开范围与覆盖结论，不展示证据正文。 */
const route = computed(() => props.message.route || null)
const TASK_LABELS = {
  OVERVIEW: '总览',
  SKU_STATUS: '单品状态',
  TREND: '趋势',
  NEGATIVE_REASON: '差评原因',
  ALERT_FOLLOW: '预警跟进',
  RANKING: '商品排行',
  ACTION_ADVICE: '行动建议'
}
const routeSummary = computed(() => {
  const r = route.value
  if (!r || !r.scope) return ''
  const scope = r.scope
  const who = scope.scopeKind === 'SKU'
    ? String(scope.sku || '').replace(/^演示/, '')
    : (scope.scopeKind === 'CATEGORY' ? `${scope.category || ''} 品类` : '全盘')
  const when = scope.startDate === scope.endDate
    ? scope.startDate
    : `${scope.startDate} 至 ${scope.endDate}`
  const tasks = (r.tasks || []).map(t => TASK_LABELS[t.type] || t.type)
  const names = tasks.length ? ` · ${tasks.join('、')}` : ''
  return `分析范围：${who}${when ? ` · ${when}` : ''}${names}`
})
const routeIncomplete = computed(() => {
  const r = route.value
  if (!r || !Array.isArray(r.tasks)) return ''
  return r.tasks
    .filter(t => t.state !== 'COMPLETED')
    .map(t => TASK_LABELS[t.type] || t.type)
    .join('、')
})

const evidencePoints = computed(() => {
  const list = props.message.evidencePoints
  if (Array.isArray(list) && list.length) return list
  // 旧记录只有 points：当成依据渲染，其余段落留空
  return Array.isArray(props.message.points) ? props.message.points : []
})

const causes = computed(() => (Array.isArray(props.message.causes) ? props.message.causes : []))
/** 影响段：新回答用 impact；旧记录只有 causes 时降级展示，不留空白卡 */
const impact = computed(() => {
  const text = String(props.message.impact || '').trim()
  return text || causes.value.join('')
})
const actions = computed(() => (Array.isArray(props.message.actions) ? props.message.actions : []))

/**
 * 建议动作按规则库的三层渲染：立即处理 / 短期优化 / 持续观察。
 * 旧历史没有 layer 字段时按优先级勉强归层（P0 / high 归立即，其余归短期），
 * 避免老记录整段空白。
 */
const LAYERS = [
  { key: 'immediate', label: '立即处理', window: '24 小时内' },
  { key: 'short_term', label: '短期优化', window: '1～2 周' },
  { key: 'watch', label: '持续观察', window: '' }
]

function layerOf(action) {
  if (action?.layer) return action.layer
  const priority = String(action?.priority || '').toUpperCase()
  return priority === 'P0' || priority === 'HIGH' ? 'immediate' : 'short_term'
}

const actionGroups = computed(() => {
  const groups = LAYERS.map((layer) => ({ ...layer, items: [] }))
  for (const action of actions.value) {
    const key = layerOf(action)
    // 未知层兜底到短期：宁可多展示，也不要把一条动作丢掉
    const group = groups.find((item) => item.key === key) || groups[1]
    group.items.push(action)
  }
  return groups
    .filter((group) => group.items.length)
    .map((group) => ({
      ...group,
      label: group.items[0].layerLabel || group.label
    }))
})

/** 段末声明：接口给了就用接口的固定句，旧记录降级到同一句。 */
const adviceText = computed(() => {
  if (props.message.adviceDisclaimer) return props.message.adviceDisclaimer
  if (props.message.evidence?.disclaimer) return props.message.evidence.disclaimer
  return 'AI 建议，仅供参考，不替代人工决策。'
})
/** 趋势图、标签占比、逐项交付：旧答案没有这些字段，全部按空处理。 */
const chartData = computed(() => props.message.chartData || null)
const tagStats = computed(() => (Array.isArray(props.message.tagStats) ? props.message.tagStats.slice(0, 6) : []))
const deliverables = computed(() => (Array.isArray(props.message.deliverables) ? props.message.deliverables : []))
const conditionNote = computed(() => deliverables.value.find((d) => d.name === 'reason_condition') || null)
const incompleteDeliverables = computed(() =>
  deliverables.value.filter((d) => d.name !== 'reason_condition' && d.status && d.status !== 'DELIVERED')
)
const DELIVERABLE_STATUS = {
  DELIVERED: '已完成',
  PARTIAL: '部分完成',
  SKIPPED: '按规则跳过',
  NOT_TRIGGERED: '未触发',
  UNKNOWN: '无法判定',
  FAILED: '取数失败',
  TRUE: '已触发',
  FALSE: '未触发'
}
function statusText(value) {
  return DELIVERABLE_STATUS[value] || value || ''
}

const guides = computed(() => (Array.isArray(props.message.suggestedQuestions) ? props.message.suggestedQuestions.slice(0, 3) : []))

/** provider 只映射 agent / rule；历史里的 python、java 等旧值原样展示，不硬翻译。 */
const providerText = computed(() => {
  const value = props.message.provider || ''
  if (value === 'agent') return '工具调用'
  if (value === 'rule') return '规则意图'
  return value || (status.value === 'ERROR' ? '请求失败' : 'AI 分析师')
})

const providerType = computed(() => (props.message.provider === 'agent' ? 'success' : 'info'))

const riskText = computed(() => {
  const map = { high: '高', medium: '中', mid: '中', low: '低' }
  return map[props.message.riskLevel] || ''
})

const riskClass = computed(() => {
  const level = props.message.riskLevel
  if (level === 'high') return 'risk--high'
  if (level === 'medium' || level === 'mid') return 'risk--mid'
  if (level === 'low') return 'risk--low'
  return ''
})

const intentText = computed(() => INTENT_LABEL[props.message.intent] || props.message.intent || '')

const alertResolved = computed(() => {
  const value = String(props.message.alertStatus || '').toUpperCase()
  return value.includes('RESOLVED')
})

const timeText = computed(() => {
  const raw = props.message.askedAt
  if (!raw) return ''
  const d = new Date(raw)
  if (Number.isNaN(d.getTime())) return ''
  return `${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')}`
})

const footnote = computed(() => {
  const start = props.message.windowStart || props.message.date || ''
  const end = props.message.windowEnd || props.message.date || ''
  const scope = start && end && start !== end ? `统计窗口 ${start} 至 ${end}` : `统计日期 ${end || start}`
  // 后端回传的 rangeLabel 带数据集，优先用它：同一句话在演示/导入数据集下数字不同，必须能看出来
  const range = props.message.rangeLabel ? `${props.message.rangeLabel}` : scope
  return `口径：${range}，模拟数据。PSI = (好评 − 差评) / (好评 + 差评) × 100，不含中评。`
})

const hasStructure = computed(() =>
  Boolean(conclusion.value) || evidencePoints.value.length > 0 || Boolean(impact.value) || actions.value.length > 0
)

/** 新窗口优先显示 P0 / P1 / P2；旧记录里的 high / medium / low 映射到同一套。 */
function priorityText(priority) {
  const value = String(priority || '').toUpperCase()
  if (value === 'P0' || value === 'P1' || value === 'P2') return value
  return { HIGH: 'P0', MEDIUM: 'P1', MID: 'P1', LOW: 'P2' }[value] || 'P1'
}
</script>

<template>
  <!-- 用户气泡靠右 -->
  <div v-if="isUser" class="msg msg--user">
    <div>
      <div class="msg__bubble">{{ message.text }}</div>
      <div class="msg__time">{{ timeText }}</div>
    </div>
  </div>

  <!-- 助手卡片靠左 -->
  <div v-else class="msg msg--ai">
    <div class="msg__avatar">助</div>
    <div class="msg__card">
      <div class="msg__tags">
        <span class="el-tag el-tag--plain" :class="`el-tag--${providerType}`">{{ providerText }}</span>
        <span v-if="intentText" class="el-tag el-tag--plain el-tag--info">{{ intentText }}</span>
        <span v-if="status === 'NO_DATA'" class="el-tag el-tag--plain el-tag--info">无数据</span>
        <span v-if="status === 'MODEL_UNAVAILABLE'" class="el-tag el-tag--plain el-tag--info">模型不可用</span>
        <span v-if="status === 'NEEDS_CLARIFICATION'" class="el-tag el-tag--plain el-tag--warning">待补充信息</span>
        <span v-if="status === 'PARTIAL'" class="el-tag el-tag--plain el-tag--warning">部分完成</span>
        <span v-if="message.alertStatus" class="el-tag el-tag--plain el-tag--warning">
          {{ alertResolved ? '预警已解决' : `预警 ${message.alertStatus}` }}
        </span>
        <span v-if="message.tagDispersion" class="el-tag el-tag--plain el-tag--warning">差评点分散</span>
      </div>

      <!-- 实际分析范围与任务完成情况：让"答了什么、少答了什么"可见 -->
      <div v-if="routeSummary" class="sec">
        <div class="sec__body">
          <p class="muted">{{ routeSummary }}</p>
          <p v-if="routeIncomplete" class="muted">未完成：{{ routeIncomplete }}</p>
        </div>
      </div>

      <!-- 追问与拒答：都不是异常，不能画成红色报错 -->
      <template v-if="status === 'UNSUPPORTED' || status === 'NEEDS_CLARIFICATION'">
        <div class="sec">
          <div class="sec__label">{{ status === 'NEEDS_CLARIFICATION' ? '需要你补充' : '说明' }}</div>
          <div class="sec__body">
            <p>{{ conclusion || '我只能根据已有统计回答商品、差评和预警问题。' }}</p>
          </div>
        </div>
        <div v-if="guides.length" class="guides">
          <div class="guides__h">你可以这样问：</div>
          <button
            v-for="guide in guides"
            :key="guide"
            type="button"
            class="chip"
            @click="emit('ask', guide)"
          >
            {{ guide }}
          </button>
        </div>
      </template>

      <!-- 网络/接口失败 -->
      <template v-else-if="status === 'ERROR'">
        <div class="sec">
          <div class="sec__body">
            <p>{{ message.errorMessage || '这次没有得到分析结果。' }}</p>
            <p class="muted">这次没有得到分析结果，统计数字仍以页面图表为准。</p>
          </div>
        </div>
        <button type="button" class="btn btn--retry" @click="emit('retry', message)">再问一次</button>
      </template>

      <template v-else>
        <div v-if="conclusion" class="sec">
          <div class="sec__label">结论</div>
          <div class="sec__body">
            <p>
              {{ conclusion }}
              <span v-if="riskText" class="risk" :class="riskClass">风险等级 {{ riskText }}</span>
            </p>
          </div>
        </div>

        <div v-if="evidencePoints.length" class="sec">
          <div class="sec__label">证据</div>
          <div class="sec__body">
            <ol>
              <li v-for="(point, index) in evidencePoints" :key="index">{{ point }}</li>
            </ol>
          </div>
        </div>

        <div v-if="chartData" class="sec">
          <div class="sec__label">趋势</div>
          <div class="sec__body">
            <AssistantMiniChart :chart="chartData" />
          </div>
        </div>

        <div v-if="tagStats.length" class="sec">
          <div class="sec__label">标签占比</div>
          <div class="sec__body">
            <ul class="tagstat">
              <li v-for="tag in tagStats" :key="tag.tagName">
                <b>{{ tag.tagName }}</b>：{{ tag.negativeCount }} / {{ tag.negativeTotal }} 条负面评论
                <span class="tagstat__pct">占 {{ tag.sharePct }}%</span>
                <span class="muted" v-if="tag.tagOnlyNegative">（该标签只出现在负面评论中，差评率无区分度）</span>
                <span class="muted" v-else>（该标签差评率 {{ tag.tagBadRate }}%）</span>
              </li>
            </ul>
            <p class="muted">占比分母是同一范围内的全部负面评论，多个标签之和可能超过 100%。</p>
          </div>
        </div>

        <div v-if="conditionNote || incompleteDeliverables.length" class="sec">
          <div class="sec__label">交付说明</div>
          <div class="sec__body">
            <p v-if="conditionNote" class="muted">{{ conditionNote.reason }}</p>
            <ul>
              <li v-for="item in incompleteDeliverables" :key="item.name">
                {{ item.label }}：{{ statusText(item.status) }}<span v-if="item.reason">——{{ item.reason }}</span>
              </li>
            </ul>
          </div>
        </div>

        <div v-if="impact" class="sec">
          <div class="sec__label">影响</div>
          <div class="sec__body">
            <p>{{ impact }}</p>
            <p v-if="!message.impact && causes.length" class="muted">旧记录只保存了原因，这里按影响段展示。</p>
          </div>
        </div>

        <div v-if="actions.length" class="sec">
          <div class="sec__label">建议</div>
          <div class="sec__body">
            <div v-for="group in actionGroups" :key="group.key" class="act-layer">
              <div class="act-layer__h">
                {{ group.label }}<span v-if="group.window">（{{ group.window }}）</span>
              </div>
              <ul>
                <li v-for="(action, index) in group.items" :key="action.actionId || index">
                  <b>{{ priorityText(action.priority) }}</b> · <b>{{ action.owner || '相关同学' }}</b>：{{ action.text }}
                  <div v-if="action.watchMetric || action.expectedEffect" class="act-meta">
                    <span v-if="action.watchMetric">盯：{{ action.watchMetric }}</span>
                    <span v-if="action.expectedEffect">目标：{{ action.expectedEffect }}</span>
                  </div>
                </li>
              </ul>
            </div>
            <div class="advice">{{ adviceText }}</div>
          </div>
        </div>

        <div v-else-if="status === 'OK'" class="sec">
          <div class="sec__label">建议</div>
          <div class="sec__body">
            <p class="muted">数据不足，暂无法给出针对性建议。</p>
          </div>
        </div>

        <div v-if="!hasStructure" class="sec">
          <div class="sec__body">
            <p>接口没有给出可展示的说明，统计数字以页面图表为准。</p>
          </div>
        </div>

        <div class="footnote">{{ footnote }}</div>

        <AnswerEvidence
          :evidence="message.evidence"
          :sku-name="message.skuName || ''"
          :window-start="message.windowStart || ''"
          :window-end="message.windowEnd || ''"
          @jump="(link) => emit('jump', link)"
        />

        <!-- 「再问一次」放次要位置，不挤掉回显里的两个跳转主按钮 -->
        <button type="button" class="btn btn--retry" @click="emit('retry', message)">再问一次</button>
      </template>
    </div>
  </div>
</template>

<style scoped>
.msg {
  max-width: 100%;
  margin-bottom: 12px;
}
.msg--user {
  display: flex;
  justify-content: flex-end;
}
.msg--user > div {
  display: flex;
  flex-direction: column;
  align-items: flex-end;
  max-width: 80%;
}
.msg__bubble {
  padding: 8px 14px;
  font-size: 13.5px;
  line-height: 1.55;
  color: #fff;
  background: #315dda;
  border-radius: 12px 12px 4px 12px;
  white-space: pre-wrap;
  word-break: break-word;
}
.msg__time {
  margin-top: 4px;
  font-size: 11px;
  color: #9ca3af;
  text-align: right;
}
.msg--ai {
  display: flex;
  gap: 10px;
  align-items: flex-start;
}
.msg__avatar {
  flex-shrink: 0;
  display: flex;
  align-items: center;
  justify-content: center;
  width: 28px;
  height: 28px;
  margin-top: 2px;
  font-size: 12px;
  font-weight: 700;
  color: #fff;
  background: linear-gradient(135deg, #315dda, #4cbad9);
  border-radius: 8px;
}
.msg__card {
  flex: 1;
  min-width: 0;
  padding: 12px 16px;
  background: #fff;
  border: 1px solid #eef2f8;
  border-radius: 12px;
  box-shadow: 0 1px 2px rgba(16, 24, 40, 0.04), 0 4px 16px rgba(16, 24, 40, 0.06);
}
.msg__tags {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-bottom: 8px;
}
.el-tag {
  display: inline-flex;
  align-items: center;
  height: 22px;
  padding: 0 8px;
  font-size: 12px;
  line-height: 1;
  white-space: nowrap;
  border-radius: 4px;
}
.el-tag--info {
  color: #909399;
  background: #fff;
  border: 1px solid #d3d4d6;
}
.el-tag--success {
  color: #67c23a;
  background: #fff;
  border: 1px solid #e1f3d8;
}
.el-tag--warning {
  color: #e6a23c;
  background: #fff;
  border: 1px solid #f3d19e;
}
.sec {
  margin-top: 8px;
}
.sec:first-of-type {
  margin-top: 0;
}
.sec__label {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 6px;
  font-size: 12px;
  font-weight: 700;
  color: #315dda;
  letter-spacing: 0.4px;
}
.sec__label::before {
  content: '';
  width: 3px;
  height: 12px;
  background: #315dda;
  border-radius: 2px;
}
.sec__body {
  font-size: 13px;
  line-height: 1.65;
  color: #374151;
}
.sec__body p {
  margin: 0;
}
.sec__body p + p {
  margin-top: 4px;
}
.sec__body ol,
.sec__body ul {
  margin: 0;
  padding-left: 18px;
}
.sec__body li + li {
  margin-top: 4px;
}
.muted {
  color: #6b7280;
}
.act-layer + .act-layer {
  margin-top: 8px;
}
.act-layer__h {
  margin-bottom: 3px;
  font-size: 12px;
  font-weight: 700;
  color: #1f2937;
}
.act-layer__h span {
  font-weight: 500;
  color: #6b7280;
}
.act-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
  margin-top: 2px;
  font-size: 11.5px;
  color: #9ca3af;
}
.advice {
  margin-top: 8px;
  font-size: 11px;
  color: #9ca3af;
}
.risk {
  display: inline-flex;
  align-items: center;
  margin-left: 6px;
  padding: 1px 8px;
  font-size: 12px;
  font-weight: 700;
  vertical-align: 1px;
  border-radius: 16px;
}
.risk--high {
  color: #cf1322;
  background: #fff1f0;
  border: 1px solid #ffccc7;
}
.risk--mid {
  color: #b45309;
  background: #fff7ed;
  border: 1px solid #fed7aa;
}
.risk--low {
  color: #15803d;
  background: #f0fdf4;
  border: 1px solid #bbf7d0;
}
.footnote {
  margin-top: 8px;
  padding-top: 8px;
  font-size: 11px;
  line-height: 1.55;
  color: #9ca3af;
  border-top: 1px dashed #eef2f8;
}
.guides {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 10px;
}
.guides__h {
  width: 100%;
  font-size: 12px;
  color: #6b7280;
}
.chip {
  padding: 3px 10px;
  font-size: 12px;
  color: #315dda;
  background: #f2f7ff;
  border: 1px solid #dce8ff;
  border-radius: 999px;
  cursor: pointer;
}
.chip:hover {
  background: #e8f1ff;
}
.btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  height: 28px;
  padding: 0 12px;
  font-size: 12px;
  color: #374151;
  background: #fff;
  border: 1px solid #dcdfe6;
  border-radius: 4px;
  cursor: pointer;
}
.btn:hover {
  color: #315dda;
  border-color: #b3d0ff;
  background: #f7faff;
}
.btn--retry {
  margin-top: 8px;
}
.tagstat {
  margin: 0;
  padding-left: 16px;
  font-size: 12px;
  line-height: 1.7;
}
.tagstat__pct {
  color: #ef4444;
  font-weight: 600;
  margin-left: 4px;
}
</style>
