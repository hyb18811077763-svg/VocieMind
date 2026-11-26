<template>
  <div class="nlp-doc-viewer">
    <div v-if="loading" class="nlp-doc-viewer__state">
      <el-skeleton :rows="4" animated />
    </div>

    <div v-else-if="forbidden" class="nlp-doc-viewer__state">
      <el-empty description="无权限查看这份复核文档">
        <div class="muted">需要报告读取身份或管理员口令；越权与不存在一样返回 403，不区分。</div>
      </el-empty>
    </div>

    <div v-else-if="error" class="nlp-doc-viewer__state">
      <el-alert :title="error" type="error" show-icon :closable="false" />
    </div>

    <template v-else-if="detail">
      <el-descriptions :column="2" border size="small">
        <el-descriptions-item label="任务 ID">{{ detail.id }}</el-descriptions-item>
        <el-descriptions-item label="评论 ID">{{ detail.sourceCommentId }}</el-descriptions-item>
        <el-descriptions-item label="SKU">{{ detail.sku || '全盘' }}</el-descriptions-item>
        <el-descriptions-item label="治理版本">{{ detail.govVersion || '—' }}</el-descriptions-item>
        <el-descriptions-item label="来源">
          <el-tag size="small" :type="detail.sourceKind === 'TEST' ? 'warning' : 'info'">{{ detail.sourceKind }}</el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="任务状态">
          <el-tag size="small" :type="statusType(detail.status)">{{ detail.status }}</el-tag>
        </el-descriptions-item>
        <el-descriptions-item label="百度初判">
          {{ detail.baiduSentiment ? `${detail.baiduSentiment} / 置信度 ${detail.baiduConfidence ?? '—'}` : (detail.baiduSkipReason || '未调用') }}
        </el-descriptions-item>
        <el-descriptions-item label="触发原因">{{ detail.gateReason || '—' }}</el-descriptions-item>
        <el-descriptions-item label="标签" :span="2">{{ detail.tags || '未确认' }}</el-descriptions-item>
        <el-descriptions-item label="原文" :span="2">
          <span class="nlp-doc-viewer__content">{{ detail.content || '—' }}</span>
        </el-descriptions-item>
      </el-descriptions>

      <h4 class="nlp-doc-viewer__title">
        复核文档（按版本保留 · {{ docs.length }} 版）
        <el-tag v-if="docs.length > 1" size="small" type="info" effect="plain">
          最新 v{{ latestVersion }}
        </el-tag>
      </h4>

      <el-empty v-if="!docs.length" description="暂无复核文档（百度已明确判定时不会生成复核文档）" />

      <template v-else>
        <!-- 下载严格对应「当前版本」：先看清是哪一版、什么来源，再点下载 -->
        <div class="nlp-doc-viewer__bar">
          <span class="nlp-doc-viewer__bar-text">
            当前版本：<b>{{ active ? `v${active.version}` : '—' }}</b>
            <template v-if="active"> · {{ sourceLabel(active.sourceKind) }} · {{ fmtTime(active.createdAt) }}</template>
          </span>
          <el-button size="small" :disabled="!active" @click="downloadJson(active)">下载 JSON</el-button>
          <el-button size="small" :disabled="!active" @click="downloadMarkdown(active)">下载 Markdown</el-button>
        </div>

        <el-collapse v-model="opened" @change="onOpened">
          <el-collapse-item v-for="doc in orderedDocs" :key="doc.id" :name="String(doc.id)">
            <template #title>
              <span class="nlp-doc-viewer__doc-title">
                v{{ doc.version }} · {{ doc.status }} · {{ sourceLabel(doc.sourceKind) }} · {{ doc.model || '—' }}
              </span>
              <!-- 每一版都能单独导出：旧版结论要按旧版留存，不能被最新版覆盖 -->
              <span class="nlp-doc-viewer__doc-actions" @click.stop>
                <el-button link size="small" @click.stop="downloadJson(doc)">JSON</el-button>
                <el-button link size="small" @click.stop="downloadMarkdown(doc)">Markdown</el-button>
              </span>
            </template>
            <div class="muted nlp-doc-viewer__time">{{ fmtTime(doc.createdAt) }}</div>
            <pre class="json">{{ pretty(doc.doc) }}</pre>
          </el-collapse-item>
        </el-collapse>

        <div class="nlp-doc-viewer__note">
          下载内容为所选版本已保存的复核结果：只读本页已加载的数据，不调用百度 / DeepSeek，不创建任务，也不改变任务状态。
          JSON 供留存与整理，Markdown 供阅读；字段缺失写「未记录」，旧版不会混入后续人工结论。
        </div>
      </template>

      <div v-if="readOnly" class="nlp-doc-viewer__note">
        只读视图：查看文档不会调用百度 / DeepSeek，也不会创建任务或推进状态。
      </div>
    </template>

    <div v-else class="nlp-doc-viewer__state">
      <el-empty description="选择一条记录查看复核文档" />
    </div>
  </div>
</template>

<script setup>
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import {
  buildReviewJson,
  exportMarkdown,
  exportFileName,
  downloadText,
  pickDoc
} from '@/utils/nlpReviewExport.mjs'

/**
 * 复核文档的只读展示（任务信息 + 全部版本 + 按版本导出）。
 *
 * <p>抽成组件的原因：审核页与首页卡片必须显示同一份东西。两边各抄一遍的后果是
 * 「首页说 v2 是人工、审核页说 v2 是 DeepSeek」这种对不上的事故。
 * 这里只有展示与本地导出，没有任何写操作入口——人工结论表单留在审核页。
 */
const props = defineProps({
  detail: { type: Object, default: null },
  loading: { type: Boolean, default: false },
  error: { type: String, default: '' },
  forbidden: { type: Boolean, default: false },
  readOnly: { type: Boolean, default: true }
})

const opened = ref([])
// 当前选中的版本 id：下载按钮和展开项都读它，保证「看到哪版就下哪版」
const activeId = ref('')

const docs = computed(() => (Array.isArray(props.detail?.docs) ? props.detail.docs : []))
const orderedDocs = computed(() => [...docs.value].sort((a, b) => Number(b.version) - Number(a.version)))
const latestVersion = computed(() => (orderedDocs.value[0]?.version ?? '—'))
const active = computed(() => pickDoc(props.detail, activeId.value) || orderedDocs.value[0] || null)

// 默认展开最新一版：审核页最常见的动作是「看最新的那份」
watch(
  () => props.detail?.id,
  () => {
    const first = orderedDocs.value[0]
    opened.value = first ? [String(first.id)] : []
    activeId.value = first ? String(first.id) : ''
  }
)

function onOpened(names) {
  if (Array.isArray(names) && names.length) {
    // 展开多版时以最后一版为准（el-collapse 按点击顺序追加）
    activeId.value = String(names[names.length - 1])
  }
}

function statusType(status) {
  if (!status) return 'info'
  if (status === 'PUBLISHED' || status === 'PASSED') return 'success'
  if (status === 'NEED_HUMAN' || status === 'FAILED') return 'danger'
  if (String(status).startsWith('WAITING')) return 'warning'
  return 'info'
}

function sourceLabel(kind) {
  if (kind === 'DEEPSEEK') return 'DeepSeek 复核'
  if (kind === 'HUMAN') return '人工结论'
  if (kind === 'TEST') return '联调占位'
  return kind || '—'
}

function fmtTime(v) {
  if (!v) return '—'
  return String(v).replace('T', ' ').slice(0, 19)
}

function pretty(obj) {
  try {
    return typeof obj === 'string' ? obj : JSON.stringify(obj, null, 2)
  } catch (e) {
    return String(obj)
  }
}

function downloadJson(doc) {
  if (!doc) {
    ElMessage.warning('没有可下载的版本')
    return
  }
  try {
    const payload = buildReviewJson(props.detail, doc)
    downloadText(exportFileName(props.detail, doc, 'json'), JSON.stringify(payload, null, 2), 'application/json')
  } catch (e) {
    ElMessage.error(`下载 JSON 失败：${e?.message || e}`)
  }
}

function downloadMarkdown(doc) {
  if (!doc) {
    ElMessage.warning('没有可下载的版本')
    return
  }
  try {
    const text = exportMarkdown(props.detail, doc)
    downloadText(exportFileName(props.detail, doc, 'md'), text, 'text/markdown')
  } catch (e) {
    ElMessage.error(`下载 Markdown 失败：${e?.message || e}`)
  }
}
</script>

<style scoped>
.nlp-doc-viewer__state {
  padding: 8px 0;
}
.nlp-doc-viewer__title {
  margin: 18px 0 8px;
  display: flex;
  align-items: center;
  gap: 8px;
}
.nlp-doc-viewer__bar {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 8px;
  padding: 8px 10px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 6px;
  background: var(--el-fill-color-lighter);
}
.nlp-doc-viewer__bar-text {
  font-size: 12px;
  color: var(--el-text-color-regular);
  margin-right: auto;
}
.nlp-doc-viewer__doc-title {
  font-size: 13px;
}
.nlp-doc-viewer__doc-actions {
  margin-left: auto;
  display: inline-flex;
  gap: 2px;
  padding-right: 4px;
}
.nlp-doc-viewer__time {
  margin-bottom: 6px;
  font-size: 12px;
}
.nlp-doc-viewer__content {
  display: block;
  max-height: 140px;
  overflow: auto;
  line-height: 1.6;
}
.nlp-doc-viewer__note {
  margin-top: 10px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
  line-height: 1.7;
}
.muted {
  color: var(--el-text-color-secondary);
  font-size: 12px;
}
.json {
  background: var(--el-fill-color-light);
  padding: 10px;
  border-radius: 4px;
  font-size: 12px;
  white-space: pre-wrap;
  margin: 0;
}
</style>
