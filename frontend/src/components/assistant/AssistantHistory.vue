<script setup>
import { computed } from 'vue'

/**
 * 左侧会话历史：新对话 / 今天·昨天·更早分组 / 选中态 / 悬停删除 / 清空。
 *
 * 点会话只回看（父组件切 currentSessionId），绝不在这里发请求。
 */
const props = defineProps({
  sessions: { type: Array, default: () => [] },
  activeId: { type: String, default: '' }
})

const emit = defineEmits(['new', 'select', 'delete', 'clear'])

function startOfDay(date) {
  const d = new Date(date)
  d.setHours(0, 0, 0, 0)
  return d.getTime()
}

function groupOf(value) {
  const time = new Date(value).getTime()
  if (Number.isNaN(time)) return 'earlier'
  const today = startOfDay(new Date())
  const day = startOfDay(value)
  if (day === today) return 'today'
  if (day === today - 24 * 3600 * 1000) return 'yesterday'
  return 'earlier'
}

function timeText(value) {
  const d = new Date(value)
  if (Number.isNaN(d.getTime())) return ''
  const hh = String(d.getHours()).padStart(2, '0')
  const mm = String(d.getMinutes()).padStart(2, '0')
  const group = groupOf(value)
  if (group === 'today') return `今天 ${hh}:${mm}`
  if (group === 'yesterday') return `昨天 ${hh}:${mm}`
  return `${d.getMonth() + 1}-${d.getDate()} ${hh}:${mm}`
}

const groups = computed(() => {
  const buckets = { today: [], yesterday: [], earlier: [] }
  props.sessions.forEach((session) => {
    buckets[groupOf(session.updatedAt)].push(session)
  })
  return [
    { key: 'today', label: '今天', items: buckets.today },
    { key: 'yesterday', label: '昨天', items: buckets.yesterday },
    { key: 'earlier', label: '更早', items: buckets.earlier }
  ].filter((group) => group.items.length)
})

function onClear() {
  // 历史只在本机，但仍然要二次确认，避免误点清掉全部记录
  const ok = window.confirm('清空全部历史记录？记录只在本机，不会写入服务器。')
  if (ok) emit('clear')
}
</script>

<template>
  <aside class="ai-hist">
    <div class="ai-hist__top">
      <button class="btn-new" type="button" @click="emit('new')">＋ 新追问</button>
    </div>
    <div class="ai-hist__list">
      <div v-if="!sessions.length" class="hist-empty">暂无历史。点「新追问」或下方快捷问题开始。</div>
      <template v-for="group in groups" :key="group.key">
        <div class="ai-hist__group">{{ group.label }}</div>
        <button
          v-for="session in group.items"
          :key="session.id"
          class="hist-item"
          :class="{ 'is-active': session.id === activeId }"
          type="button"
          @click="emit('select', session.id)"
        >
          <span class="hist-item__q">{{ session.title }}</span>
          <span class="hist-item__t">{{ timeText(session.updatedAt) }}</span>
          <span
            class="hist-item__del"
            role="button"
            title="删除"
            aria-label="删除"
            @click.stop="emit('delete', session.id)"
          >×</span>
        </button>
      </template>
    </div>
    <div class="ai-hist__foot">
      <button class="link-btn" type="button" :disabled="!sessions.length" @click="onClear">清空历史</button>
    </div>
  </aside>
</template>

<style scoped>
.ai-hist {
  display: flex;
  flex-direction: column;
  width: 240px;
  flex-shrink: 0;
  background: #fbfcfe;
  border-right: 1px solid #eef2f8;
}
.ai-hist__top {
  padding: 14px 12px 10px;
}
.btn-new {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  width: 100%;
  height: 34px;
  font-size: 13px;
  font-weight: 600;
  color: #315dda;
  background: #f2f7ff;
  border: 1px solid #dce8ff;
  border-radius: 8px;
  cursor: pointer;
}
.btn-new:hover {
  background: #e8f1ff;
}
.ai-hist__list {
  flex: 1;
  overflow-y: auto;
  padding: 4px 8px 12px;
}
.ai-hist__group {
  padding: 10px 8px 6px;
  font-size: 11px;
  color: #9ca3af;
  letter-spacing: 0.6px;
}
.hist-item {
  position: relative;
  width: 100%;
  margin-bottom: 4px;
  padding: 8px 28px 8px 10px;
  font-size: 13px;
  color: #1f2937;
  text-align: left;
  background: transparent;
  border: 1px solid transparent;
  border-radius: 8px;
  cursor: pointer;
}
.hist-item:hover {
  background: #fff;
  border-color: #eef2f8;
}
.hist-item.is-active {
  background: #fff;
  border-color: #c7d8ff;
  box-shadow: 0 1px 2px rgba(49, 93, 218, 0.08);
}
.hist-item__q {
  display: -webkit-box;
  overflow: hidden;
  font-size: 13px;
  line-height: 1.4;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
}
.hist-item__t {
  display: block;
  margin-top: 3px;
  font-size: 11px;
  color: #9ca3af;
}
.hist-item__del {
  display: none;
  position: absolute;
  top: 8px;
  right: 6px;
  align-items: center;
  justify-content: center;
  width: 20px;
  height: 20px;
  padding: 0;
  font-size: 14px;
  line-height: 1;
  color: #9ca3af;
  background: transparent;
  border: 0;
  border-radius: 4px;
  cursor: pointer;
}
.hist-item:hover .hist-item__del {
  display: inline-flex;
}
.hist-item__del:hover {
  color: #ef4444;
  background: #fff1f0;
}
.ai-hist__foot {
  padding: 10px 12px 12px;
  border-top: 1px solid #eef2f8;
}
.link-btn {
  padding: 0;
  font-size: 12px;
  color: #6b7280;
  background: none;
  border: 0;
  cursor: pointer;
}
.link-btn:hover {
  color: #ef4444;
}
.link-btn:disabled {
  color: #cbd5e1;
  cursor: not-allowed;
}
.hist-empty {
  padding: 24px 12px;
  font-size: 12px;
  line-height: 1.6;
  color: #9ca3af;
  text-align: center;
}
@media (max-width: 900px) {
  .ai-hist {
    position: absolute;
    top: 0;
    bottom: 0;
    left: 0;
    z-index: 3;
    transform: translateX(-100%);
    transition: transform 0.2s ease;
    box-shadow: 8px 0 24px rgba(16, 24, 40, 0.12);
  }
}
</style>
