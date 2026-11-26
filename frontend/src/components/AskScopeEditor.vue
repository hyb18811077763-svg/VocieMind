<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { dimensionApi } from '@/api'
import { datasetLabel, scopeDateText, scopeShortText } from '@/utils/askScope'

/**
 * 完整页的「查询范围」入口：一枚可点的摘要标签 + 一个可编辑面板。
 *
 * 为什么单独做一个组件而不改 AskScopeBar：
 * - 浮窗与历史回答需要的是**只读**展示（同一段渲染，别处不能顺手改范围）；
 * - 完整页需要编辑，但编辑结果只能写回 useAskStore 的那一份待提交范围。
 * 两者职责不同，混在一个组件里迟早出现「浮窗也能改范围」的越界。
 *
 * 面板打开时才把 store 的值复制进草稿：点「取消」只要关掉面板，
 * 草稿丢弃即可，绝不会出现「改了一半没应用却已经生效」。
 */
const props = defineProps({
  /** 待提交范围（useAskStore.scope 的副本） */
  scope: { type: Object, default: () => ({}) },
  /** 后端确认范围：有就说明上一轮实际按它取数 */
  confirmed: { type: Object, default: null },
  /** 请求进行中：本轮范围已冻结，这里改的只影响下一轮 */
  frozen: { type: Boolean, default: false }
})

const emit = defineEmits(['apply'])

const visible = ref(false)
const draft = ref({ sku: '', mode: 'day', date: '', from: '', to: '', platforms: [] })
const error = ref('')
const platformOptions = ref([])

const datasetText = computed(() => datasetLabel(props.scope?.datasetKey))
const short = computed(() => scopeShortText(props.scope) || datasetText.value)
// 输入区的范围永远是「下一次」要用的那一份：正在跑的时候说冻结，
// 跑完之后不能还挂着「待提交」——那句话在用户眼里等于「刚才那次还没提交」
const badge = computed(() => {
  if (props.frozen) return '本轮已冻结'
  return props.confirmed ? '已确认' : '下一次'
})
const dateText = computed(() => scopeDateText(props.scope) || '未限日期')
/** 区间控件只认 [from, to] 数组；从草稿派生，避免再维护第三份状态 */
const rangeValue = computed(() => (draft.value.from && draft.value.to ? [draft.value.from, draft.value.to] : []))

/** 打开面板：把当前范围抄进草稿（单日/区间按现有字段判断，空字段不倒填） */
function copyDraft() {
  const s = props.scope || {}
  const hasRange = !!(s.from || s.to)
  draft.value = {
    sku: s.sku || '',
    mode: hasRange ? 'range' : 'day',
    date: s.date || '',
    from: s.from || '',
    to: s.to || '',
    platforms: Array.isArray(s.platforms) ? [...s.platforms] : []
  }
  error.value = ''
}

/**
 * 可见状态只有一个来源：el-popover 自己的开关。
 *
 * 之前标签上还挂了一个 @click="visible = true"，等于两套开关同时写同一个布尔值——
 * 点「取消」把它置 false，紧接着 popover 的 click 处理又抬回 true，面板就关不掉了。
 * 现在点击/点外部全交给 popover，本组件只在打开时抄草稿、送焦点，关闭时还焦点。
 */
watch(visible, (open) => {
  if (open) {
    copyDraft()
    focusPanel()
  } else {
    returnFocus()
  }
})

/**
 * 面板是 el-popover（内容 teleport 到 body 末尾），键盘 Tab 从标签往后走会直接跳到输入框/侧栏，
 * 永远进不了面板。所以打开后主动把焦点送进面板，关掉再还给标签——
 * 否则「能用键盘改范围」只是句口号，实际按 Tab 十几次都到不了「应用」。
 */
const chipEl = ref(null)
const anchorEl = ref(null)
const panelEl = ref(null)

/** 打开后把焦点送进面板；v-if 渲染完才有 DOM，所以等 nextTick */
function focusPanel() {
  nextTick(() => {
    const first = panelEl.value?.querySelector('input')
    if (first) first.focus()
  })
}

function toggle() {
  visible.value = !visible.value
}

/** 点面板以外的地方 = 放弃这次改动（与「取消」同一语义，不静默生效） */
function onDocumentMouseDown(event) {
  if (!visible.value) return
  if (anchorEl.value && !anchorEl.value.contains(event.target)) cancel()
}

onMounted(() => document.addEventListener('mousedown', onDocumentMouseDown))
onBeforeUnmount(() => document.removeEventListener('mousedown', onDocumentMouseDown))

function returnFocus() {
  nextTick(() => {
    const el = chipEl.value?.$el || chipEl.value
    if (el && typeof el.focus === 'function') el.focus()
  })
}

// 切换日期模式是互斥的：留两套值会让提交时同时带 date 与 from/to，后端只能猜一个
watch(() => draft.value.mode, (mode) => {
  if (mode === 'day') {
    draft.value.from = ''
    draft.value.to = ''
  } else {
    draft.value.date = ''
  }
})

function apply() {
  const d = draft.value
  const sku = String(d.sku || '').trim()
  let patch = { sku }
  if (d.mode === 'day') {
    patch = { ...patch, date: String(d.date || ''), from: '', to: '' }
  } else {
    // 区间只选了一端不算区间：宁可让人补完，也不要把「11-04 至 空」发出去
    if (!d.from || !d.to) {
      error.value = '起止日期要都选，或切回「单日」'
      return
    }
    if (d.from > d.to) {
      error.value = '开始日期不能晚于结束日期'
      return
    }
    patch = { ...patch, date: '', from: d.from, to: d.to }
  }
  patch.platforms = Array.isArray(d.platforms) ? d.platforms.filter(Boolean) : []
  error.value = ''
  emit('apply', patch)
  visible.value = false
}

function cancel() {
  error.value = ''
  visible.value = false
}

onMounted(async () => {
  const opts = await dimensionApi.filters().catch(() => null)
  platformOptions.value = (opts?.channels || []).map((c) => c.name).filter(Boolean)
})
</script>

<template>
  <!--
    面板用自带定位的 div，不用 el-popover：
    popover 的内容会 teleport 到 body 末尾，键盘 Tab 永远进不去面板；
    而且它的内部开关和组件的 visible 会互相抢，点「取消」关不掉。
    这里自己管开关（点击标签、点外部、Esc）+ 自带锚点定位，键盘与鼠标走同一条路。
  -->
  <div ref="anchorEl" class="range-anchor">
    <button
      ref="chipEl"
      type="button"
      class="range-chip"
      :class="{ 'is-frozen': frozen }"
      :aria-label="`查询范围：${short}，点击修改`"
      :aria-expanded="visible ? 'true' : 'false'"
      :title="`${short}（${badge}）`"
      @click="toggle"
    >
      <span class="range-chip__label">查询范围</span>
      <span class="range-chip__text">{{ short }}</span>
      <span class="range-chip__badge">{{ badge }}</span>
      <span class="range-chip__edit" aria-hidden="true">修改</span>
    </button>

    <div
      v-if="visible"
      ref="panelEl"
      class="scope-editor"
      role="dialog"
      aria-label="查询范围"
      @keydown.esc.stop.prevent="cancel"
    >
      <div class="scope-editor__title">查询范围</div>
      <div class="scope-editor__row">
        <span class="scope-editor__label">数据集</span>
        <span class="scope-editor__static">{{ datasetText }}</span>
      </div>
      <div class="scope-editor__row">
        <span class="scope-editor__label">商品</span>
        <el-input v-model="draft.sku" size="small" clearable placeholder="留空 = 全部商品" />
      </div>
      <div class="scope-editor__row">
        <span class="scope-editor__label">日期</span>
        <el-radio-group v-model="draft.mode" size="small">
          <el-radio-button label="day">单日</el-radio-button>
          <el-radio-button label="range">起止</el-radio-button>
        </el-radio-group>
      </div>
      <div class="scope-editor__row">
        <span class="scope-editor__label"></span>
        <el-date-picker
          v-if="draft.mode === 'day'"
          v-model="draft.date"
          type="date"
          size="small"
          value-format="YYYY-MM-DD"
          placeholder="留空 = 后端默认近 7 天"
          style="width: 100%"
        />
        <el-date-picker
          v-else
          :model-value="rangeValue"
          type="daterange"
          size="small"
          value-format="YYYY-MM-DD"
          range-separator="至"
          start-placeholder="开始"
          end-placeholder="结束"
          style="width: 100%"
          @update:model-value="(v) => { draft.from = v?.[0] || ''; draft.to = v?.[1] || '' }"
        />
      </div>
      <div class="scope-editor__row">
        <span class="scope-editor__label">平台</span>
        <el-select
          v-model="draft.platforms"
          multiple
          collapse-tags
          collapse-tags-tooltip
          filterable
          allow-create
          clearable
          size="small"
          placeholder="不限平台"
          style="width: 100%"
        >
          <el-option v-for="p in platformOptions" :key="p" :label="p" :value="p" />
        </el-select>
      </div>

      <p class="scope-editor__hint">
        {{ frozen ? '正在生成回答：这里改的范围只用于下一轮，本轮已冻结。' : '应用后立即更新上面的摘要；未填日期按后端默认近 7 天。' }}
      </p>
      <p v-if="error" class="scope-editor__error">{{ error }}</p>

      <div class="scope-editor__actions">
        <el-button size="small" @click="cancel">取消</el-button>
        <el-button size="small" type="primary" @click="apply">应用</el-button>
      </div>
    </div>
  </div>
</template>

<style scoped>
/* 面板贴在标签上方，左对齐；宽度固定 360，窄屏时跟着视口收 */
.range-anchor { position: relative; display: inline-flex; max-width: 100%; }
.scope-editor {
  position: absolute;
  left: 0;
  bottom: calc(100% + 8px);
  z-index: 40;
  box-sizing: border-box;
  width: 360px;
  max-width: min(360px, calc(100vw - 48px));
  padding: 12px;
  background: #fff;
  border: 1px solid #e3e8f0;
  border-radius: 10px;
  box-shadow: 0 10px 28px rgba(8, 13, 23, 0.14);
}
.range-chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  max-width: 100%;
  padding: 3px 8px;
  font-size: 12px;
  line-height: 1.5;
  color: #1f2937;
  text-align: left;
  background: #f4f7fd;
  border: 1px solid #e2e9f6;
  border-radius: 999px;
  cursor: pointer;
}
.range-chip:hover { border-color: #315dda; color: #315dda; }
.range-chip:focus-visible { outline: 2px solid #315dda; outline-offset: 1px; }
.range-chip.is-frozen { background: #f7f9fc; border-style: dashed; }
.range-chip__label { color: #64748b; font-weight: 600; }
.range-chip__text {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.range-chip__badge {
  flex-shrink: 0;
  padding: 0 6px;
  font-size: 10.5px;
  color: #315dda;
  background: #eaf1ff;
  border-radius: 999px;
}
.range-chip__edit { flex-shrink: 0; color: #315dda; }

.scope-editor__title {
  margin-bottom: 8px;
  font-size: 13px;
  font-weight: 600;
  color: #1f2937;
}
.scope-editor__row {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 8px;
}
.scope-editor__label {
  flex: 0 0 48px;
  font-size: 12px;
  color: #8a93a4;
}
.scope-editor__static { font-size: 12.5px; color: #1f2937; }
.scope-editor__hint {
  margin: 4px 0 0;
  font-size: 11.5px;
  line-height: 1.6;
  color: #8a93a4;
}
.scope-editor__error { margin: 4px 0 0; font-size: 12px; color: #dc2626; }
.scope-editor__actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  margin-top: 10px;
}
</style>
