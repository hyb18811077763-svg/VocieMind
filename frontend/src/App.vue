<template>
  <div class="eagle-layout" :class="{ 'is-collapsed': collapsed, 'is-ask-docked': askDocked }">
    <aside class="eagle-sidebar">
      <!-- 展开侧栏：图形 + 字标 + 标语；窄栏只放图形（图标旁有文字时图片对读屏隐藏，避免重复播报） -->
      <div class="eagle-logo">
        <div class="eagle-logo__mark">
          <img :src="brandMark" alt="" aria-hidden="true" />
        </div>
        <div class="eagle-logo__text">
          <b>VoiceMind</b>
          <span class="eagle-logo__slogan">LISTEN · UNDERSTAND · INSIGHT</span>
        </div>
      </div>
      <button
        type="button"
        class="eagle-sidebar__toggle"
        :aria-label="collapsed ? '展开导航' : '收起导航'"
        :title="collapsed ? '展开导航' : '收起导航'"
        @click="toggleCollapsed"
      >
        <el-icon><component :is="collapsed ? 'Expand' : 'Fold'" /></el-icon>
        <span v-if="!collapsed">收起</span>
      </button>
      <nav class="eagle-menu">
        <template v-for="group in menuGroups" :key="group.name">
          <div class="eagle-menu__group">{{ group.name }}</div>
          <router-link
            v-for="item in group.items"
            :key="item.path"
            :to="item.path"
            class="eagle-menu__item"
            :class="{ 'is-active': isActive(item.path) }"
            :title="collapsed ? item.title : undefined"
            :aria-label="collapsed ? item.title : undefined"
          >
            <el-icon><component :is="item.icon" /></el-icon>
            <span>{{ item.title }}</span>
          </router-link>
        </template>
      </nav>
    </aside>

    <div class="eagle-main">
      <header class="eagle-header">
        <div class="eagle-header__title">
          <span v-if="parentTitle" class="eagle-header__crumb">{{ parentTitle }} /</span>
          {{ currentTitle }}
          <small>{{ currentDesc }}</small>
        </div>
        <div class="eagle-header__right">
          <!-- 数据集切换：官方正式数据与演示数据是两套范围，不切就永远看到 0 -->
          <el-select v-model="scopeKey" size="small" style="width: 168px" placeholder="数据集">
            <el-option v-for="opt in scopeOptions" :key="opt.value" :label="opt.label" :value="opt.value" />
          </el-select>
          <el-tag v-if="datasetRange" type="info" effect="plain" size="small">{{ datasetRange }}</el-tag>
          <el-tooltip content="站内消息" placement="bottom">
            <el-badge :value="unreadCount" :hidden="unreadCount <= 0" :max="99">
              <el-button circle size="small" aria-label="站内消息" @click="openInbox">
                <el-icon><Bell /></el-icon>
              </el-button>
            </el-badge>
          </el-tooltip>
          <el-tooltip content="接口文档" placement="bottom">
            <el-button circle size="small" @click="openSwagger">
              <el-icon><Document /></el-icon>
            </el-button>
          </el-tooltip>
          <el-dropdown>
            <span class="eagle-user">
              <el-avatar :size="28" style="background: linear-gradient(135deg,#315dda,#4cbad9)">演</el-avatar>
              演示操作
              <el-icon><ArrowDown /></el-icon>
            </span>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item @click="$router.push('/model-data?tab=config')">基础配置（演示填写项，非登录身份）</el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </div>
      </header>
      <main class="eagle-content">
        <div v-if="!appReady" class="eagle-booting" role="status" aria-live="polite">
          <div class="eagle-booting__card">
            <span class="eagle-booting__dot" />
            <b>{{ readinessTitle }}</b>
            <p>{{ readinessMessage }}</p>
          </div>
        </div>
        <router-view v-else />
      </main>
    </div>

    <!-- 全站 AI 分析师（追问入口）：数据就绪后再开放，避免在半包数据上提问 -->
    <AiAssistantPanel v-if="appReady" />

    <el-drawer v-model="inboxOpen" title="站内消息" size="400px">
      <div class="inbox-toolbar">
        <span class="inbox-toolbar__count">未读 {{ unreadCount }} 条</span>
        <el-button link type="primary" size="small" :disabled="unreadCount <= 0" @click="markAllInboxRead">全部已读</el-button>
      </div>
      <div v-if="inboxLoading" class="inbox-empty">加载中…</div>
      <div v-else-if="!inboxMessages.length" class="inbox-empty">暂无报告发布通知</div>
      <div v-else class="inbox-list">
        <button
          v-for="msg in inboxMessages"
          :key="msg.id"
          type="button"
          class="inbox-item"
          :class="{ 'is-unread': !msg.read }"
          @click="openInboxItem(msg)"
        >
          <div class="inbox-item__top">
            <span class="inbox-item__title">{{ msg.title }}</span>
            <el-tag size="small" :type="msg.read ? 'info' : 'primary'" effect="plain">{{ msg.read ? '已读' : '未读' }}</el-tag>
          </div>
          <div v-if="msg.summary" class="inbox-item__summary">{{ msg.summary }}</div>
          <div class="inbox-item__meta">{{ msg.reportScopeRef }} · 版本 #{{ msg.reportVersionId }}</div>
        </button>
      </div>
    </el-drawer>
  </div>
</template>

<script setup>
import { computed, onMounted, provide, ref, watch } from 'vue'
import axios from 'axios'
import { useRoute, useRouter } from 'vue-router'
import { ArrowDown, Bell, Document } from '@element-plus/icons-vue'
import brandMark from '@/assets/brand/voicemind-mark-dark.svg'
import { demoApi } from '@/api'
import { notificationApi } from '@/api/notificationApi'
import { datasetScopeOptions, resolveDatasetScope } from '@/utils/datasetScope.mjs'
import AiAssistantPanel from '@/components/AiAssistantPanel.vue'
import { useAskStore } from '@/composables/useAskStore'

const route = useRoute()
const router = useRouter()
const dataset = ref(null)
const appReady = ref(false)
const readinessTitle = ref('正在准备数据')
const readinessMessage = ref('服务已启动，正在确认业务数据可用性…')
const inboxOpen = ref(false)
const inboxLoading = ref(false)
const inboxMessages = ref([])
const unreadCount = ref(0)

async function refreshUnreadCount() {
  try {
    const res = await notificationApi.unreadCount()
    const payload = res?.data?.data ?? res?.data
    unreadCount.value = Number(payload?.unreadCount ?? payload ?? 0)
  } catch (_) {
    // 未鉴权或后端未开启时保持静默
  }
}

async function openInbox() {
  inboxOpen.value = true
  inboxLoading.value = true
  try {
    const res = await notificationApi.list(20)
    const list = res?.data?.data ?? res?.data
    inboxMessages.value = Array.isArray(list) ? list : []
    await refreshUnreadCount()
  } catch (_) {
    inboxMessages.value = []
  } finally {
    inboxLoading.value = false
  }
}

async function openInboxItem(msg) {
  if (!msg) return
  if (!msg.read && msg.id) {
    try {
      await notificationApi.markRead(msg.id)
      msg.read = true
      unreadCount.value = Math.max(0, unreadCount.value - 1)
    } catch (_) { /* ignore */ }
  }
  inboxOpen.value = false
  router.push({ path: '/reports', query: { versionId: String(msg.reportVersionId) } })
}

async function markAllInboxRead() {
  try {
    await notificationApi.markAllRead()
    inboxMessages.value = inboxMessages.value.map((m) => ({ ...m, read: true }))
    unreadCount.value = 0
  } catch (_) { /* ignore */ }
}
// 浮窗停靠在右侧时，主内容区让出同宽：否则面板会压住首屏的 PSI 卡片和筛选条
const askStore = useAskStore()
const askDocked = computed(() => !!askStore.panelOpen.value && route.path !== '/chat')
// 导航折叠：窄栏只留图形，状态记在本地，刷新后保持
const COLLAPSE_KEY = 'eagle-nav-collapsed'
const collapsed = ref(localStorage.getItem(COLLAPSE_KEY) === '1')
function toggleCollapsed() {
  collapsed.value = !collapsed.value
  localStorage.setItem(COLLAPSE_KEY, collapsed.value ? '1' : '0')
}
const SCOPE_KEY = 'eagle-dataset'
// ① 选项使用后端当前行业，切换电商等数据集时不再固定查询美妆。
const scopeOptions = computed(() => datasetScopeOptions(dataset.value?.industry))
const scopeKey = ref(resolveDatasetScope(null, localStorage.getItem(SCOPE_KEY)))
// 页头切换即全站生效：分析/监控/报告都读同一个 datasetKey，避免各页各查一套范围
const datasetView = computed(() => ({ ...(dataset.value || {}), datasetKey: scopeKey.value }))
provide('dataset', datasetView)

/** 七菜单：与路由 meta 同步，只改这一处就能调整导航 */
const menuGroups = [
  {
    name: '业务监测',
    items: [
      { path: '/monitor', title: '舆情监控', icon: 'Odometer' }
    ]
  },
  {
    name: 'AI 分析',
    items: [
      { path: '/chat', title: 'AI 分析师', icon: 'ChatLineRound' },
      { path: '/reports', title: '报告中心', icon: 'Document' }
    ]
  },
  {
    name: '处置',
    items: [
      { path: '/risk', title: '风险预警', icon: 'Bell' },
      { path: '/review', title: '人工审核', icon: 'DocumentChecked' }
    ]
  },
  {
    name: '数据与任务',
    items: [
      { path: '/model-data', title: '模型数据管理', icon: 'Coin' },
      { path: '/tasks', title: '任务管理', icon: 'Download' }
    ]
  }
]

const flatMenu = menuGroups.flatMap((g) => g.items.map((i) => ({ ...i, group: g.name })))

/** 一级菜单之外仍可深链接的页面：parent 用于面包屑，说明它挂在哪个入口下 */
const secondary = {
  '/analysis': { parent: '/monitor' },
  '/search': { parent: '/monitor' },
  '/ai': { parent: '/reports' },
  '/ai-runs': { parent: '/chat' },
  '/admin': { parent: '/model-data' },
  '/imports': { parent: '/model-data' }
}

function isActive(path) {
  if (route.path === path) return true
  const parent = secondary[route.path]?.parent
  return parent === path
}

const currentTitle = computed(() => route.meta?.title || flatMenu.find((m) => m.path === route.path)?.title || '舆情监控')
const currentDesc = computed(() => route.meta?.desc || '')
const parentTitle = computed(() => {
  const parentPath = secondary[route.path]?.parent
  return parentPath ? flatMenu.find((m) => m.path === parentPath)?.title || '' : ''
})

const datasetRange = computed(() => {
  const d = dataset.value
  if (!d?.startDate || !d?.endDate) return ''
  return `${d.startDate} 至 ${d.endDate}`
})

function openSwagger() {
  window.open('/swagger-ui.html', '_blank')
}

let datasetEpoch = 0
async function reloadDatasetScope(key) {
  const request = ++datasetEpoch
  try {
    const data = await demoApi.dataset({ datasetKey: key })
    if (request === datasetEpoch) dataset.value = data
  } catch (_) { /* 保留已展示的信息，业务查询会显示具体错误 */ }
}
watch(scopeKey, (v) => {
  if (v) {
    localStorage.setItem(SCOPE_KEY, v)
    if (dataset.value) reloadDatasetScope(v)
  }
})

// 深链接在同一标签页内切换时 App 不会重新挂载，页头范围也要同步。
watch(() => route.query.datasetKey, (key) => {
  if (key && dataset.value?.industry) {
    scopeKey.value = resolveDatasetScope(dataset.value.industry, String(key))
  }
})

/**
 * 业务就绪不同于「端口已开」：演示数据包导入期间后端返回 503。
 * 这里先等 /api/readiness 的 ready=true，再加载页头数据集和业务页面，避免首屏连环报错。
 */
async function waitForBusinessReady() {
  for (;;) {
    try {
      const { data } = await axios.get('/api/readiness', { timeout: 4000 })
      if (data?.ready) {
        appReady.value = true
        return
      }
      readinessTitle.value = data?.state === 'FAILED' ? '业务数据不可用' : '正在准备数据'
      readinessMessage.value = data?.reason || '数据包导入中，请稍候…'
    } catch (e) {
      const body = e?.response?.data
      readinessTitle.value = body?.state === 'FAILED' ? '业务数据不可用' : '正在等待服务'
      readinessMessage.value = body?.message || '正在连接服务，请稍候…'
    }
    await new Promise((resolve) => setTimeout(resolve, 2000))
  }
}

onMounted(async () => {
  await waitForBusinessReady()
  refreshUnreadCount()
  try {
    dataset.value = await demoApi.dataset()
    // ② 迁移旧行业缓存，确保页头选择与业务请求的数据集范围一致。
    scopeKey.value = resolveDatasetScope(dataset.value?.industry, route.query.datasetKey || scopeKey.value)
    await reloadDatasetScope(scopeKey.value)
  } catch (e) {
    dataset.value = null
  }
})
</script>

<style scoped>
/* 右侧停靠面板吃掉 420px：只给内容区让位，页头保持原宽（否则标题和筛选被挤成一列） */
.eagle-layout.is-ask-docked .eagle-content {
  padding-right: 444px;
  transition: padding-right 0.18s ease;
}
@media (max-width: 900px) {
  /* 窄屏是整屏抽屉，不需要让位 */
  .eagle-layout.is-ask-docked .eagle-content { padding-right: 22px; }
}
.eagle-booting {
  display: flex;
  align-items: center;
  justify-content: center;
  min-height: 60vh;
  padding: 24px;
}
.eagle-booting__card {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 12px;
  max-width: 460px;
  padding: 32px 40px;
  border-radius: 16px;
  background: var(--el-bg-color, #fff);
  box-shadow: 0 12px 40px rgba(31, 56, 112, 0.12);
  text-align: center;
}
.eagle-booting__card p {
  margin: 0;
  color: var(--el-text-color-secondary, #6b7280);
  line-height: 1.6;
}
.eagle-booting__dot {
  width: 28px;
  height: 28px;
  border-radius: 50%;
  border: 3px solid #315dda;
  border-top-color: transparent;
  animation: eagle-spin 0.9s linear infinite;
}
@keyframes eagle-spin {
  to { transform: rotate(360deg); }
}
.eagle-user {
  display: flex;
  align-items: center;
  gap: 8px;
  cursor: pointer;
  font-size: 13px;
  color: #374151;
}
.eagle-header__crumb {
  color: #9aa3af;
  font-weight: 400;
  font-size: 14px;
}
/* 页头副标题（路由 desc）不能换行：1000px 时「基于当前数据范围提问」只剩「问」在第二行 */
.eagle-header__title small { white-space: nowrap; }
@media (max-width: 1100px) {
  /* 窄一些就把副标题收起来：优先让标题和右侧数据集/日期保持一行 */
  .eagle-header__title small { display: none; }
}
.inbox-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 12px;
  font-size: 13px;
  color: #6b7280;
}
.inbox-empty {
  padding: 28px 0;
  text-align: center;
  color: #9ca3af;
  font-size: 13px;
}
.inbox-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.inbox-item {
  width: 100%;
  text-align: left;
  background: #f9fafb;
  border: 1px solid #e5e7eb;
  border-radius: 8px;
  padding: 10px 12px;
  cursor: pointer;
}
.inbox-item.is-unread {
  background: #eff6ff;
  border-color: #bfdbfe;
}
.inbox-item__top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.inbox-item__title {
  font-weight: 600;
  font-size: 13px;
  color: #111827;
}
.inbox-item__summary {
  margin-top: 4px;
  font-size: 12px;
  color: #4b5563;
}
.inbox-item__meta {
  margin-top: 6px;
  font-size: 11px;
  color: #9ca3af;
}
</style>
