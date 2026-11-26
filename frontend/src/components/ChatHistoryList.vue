<script setup>
import { whenText } from '@/utils/chatHistory'

/**
 * 历史会话列表（完整页侧栏与窄屏抽屉共用）。
 *
 * 只负责展示与发事件：加载、分页、选中、清空语义都在 useAskStore，
 * 免得两处列表各写一套分页把「加载更多」点成重复页。
 * 会话标题用服务端的 title（首问摘要），没有就写明「未命名会话」而不是留空白行。
 */
defineProps({
  sessions: { type: Array, default: () => [] },
  total: { type: Number, default: 0 },
  state: { type: String, default: 'IDLE' }, // IDLE | LOADING | DONE | ERROR
  error: { type: String, default: '' },
  activeId: { type: String, default: '' }
})

const emit = defineEmits(['select', 'new', 'retry', 'more'])
</script>

<template>
  <div class="hist">
    <div class="hist__head">
      <span class="hist__title">历史会话</span>
      <button class="hist__new" type="button" aria-label="新建会话" @click="emit('new')">新建会话</button>
    </div>

    <div class="hist__body">
      <div v-if="state === 'LOADING' && !sessions.length" class="hist__state">加载中…</div>

      <div v-else-if="state === 'ERROR'" class="hist__state hist__state--error">
        <p>{{ error }}</p>
        <button class="hist__retry" type="button" @click="emit('retry')">重试</button>
      </div>

      <div v-else-if="!sessions.length" class="hist__state">
        <p>还没有历史会话</p>
      </div>

      <ul v-else class="hist__list">
        <li v-for="s in sessions" :key="s.id">
          <button
            type="button"
            class="hist__item"
            :class="{ 'is-active': s.id === activeId }"
            :aria-current="s.id === activeId ? 'true' : undefined"
            @click="emit('select', s.id)"
          >
            <span class="hist__item-title">{{ s.title || '未命名会话' }}</span>
            <span class="hist__item-time">{{ whenText(s.updatedAt || s.createdAt) }}</span>
          </button>
        </li>
      </ul>

      <button
        v-if="sessions.length && sessions.length < total"
        class="hist__more"
        type="button"
        :disabled="state === 'LOADING'"
        @click="emit('more')"
      >加载更多（{{ sessions.length }}/{{ total }}）</button>
    </div>
  </div>
</template>

<style scoped>
.hist {
  display: flex;
  flex-direction: column;
  min-height: 0;
  height: 100%;
  background: #fff;
  border: 1px solid var(--eagle-border, #e6eaf2);
  border-radius: var(--eagle-radius, 10px);
}
.hist__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 12px 12px 10px;
  border-bottom: 1px solid #eef2f8;
}
.hist__title { font-size: 13px; font-weight: 600; color: #1f2937; }
.hist__new {
  padding: 2px 8px;
  font-size: 12px;
  color: #315dda;
  background: #f2f7ff;
  border: 1px solid #dce8ff;
  border-radius: 999px;
  cursor: pointer;
}
.hist__new:hover { background: #e8f1ff; }
.hist__new:focus-visible { outline: 2px solid #315dda; outline-offset: 1px; }

.hist__body { flex: 1; min-height: 0; overflow-y: auto; padding: 8px; }
.hist__state { padding: 18px 8px; font-size: 12.5px; color: #8a93a3; text-align: center; }
.hist__state p { margin: 0 0 8px; }
.hist__retry {
  padding: 3px 10px;
  font-size: 12px;
  color: #315dda;
  background: #fff;
  border: 1px solid #cfdcf7;
  border-radius: 6px;
  cursor: pointer;
}

.hist__list { margin: 0; padding: 0; list-style: none; }
.hist__item {
  display: flex;
  flex-direction: column;
  gap: 2px;
  width: 100%;
  padding: 8px 10px;
  margin-bottom: 2px;
  text-align: left;
  background: none;
  border: 1px solid transparent;
  border-radius: 8px;
  cursor: pointer;
}
.hist__item:hover { background: #f6f9ff; }
.hist__item:focus-visible { outline: 2px solid #315dda; outline-offset: 1px; }
.hist__item.is-active { background: #eef4ff; border-color: #d5e3ff; }
.hist__item-title {
  font-size: 12.5px;
  color: #1f2937;
  line-height: 1.5;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}
.hist__item.is-active .hist__item-title { color: #315dda; font-weight: 600; }
.hist__item-time { font-size: 11px; color: #9aa3b2; }

.hist__more {
  width: 100%;
  margin-top: 6px;
  padding: 6px 0;
  font-size: 12px;
  color: #315dda;
  background: #f7faff;
  border: 1px dashed #d5e3ff;
  border-radius: 8px;
  cursor: pointer;
}
.hist__more:disabled { color: #9aa3b2; cursor: wait; }
</style>
