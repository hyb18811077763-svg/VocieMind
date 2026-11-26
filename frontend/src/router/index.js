import { createRouter, createWebHashHistory } from 'vue-router'

/**
 * 七菜单信息架构（L8）：
 *   舆情监控 / AI 分析师 / 报告中心 / 风险预警 / 人工审核 / 模型数据管理 / 任务管理
 *
 * 旧路径一律重定向并保留 query，深链接（sku / 日期 / tagId / batchNo）不会失效。
 * 商品分析、评论搜索、研判中心不是一级菜单，但仍是可深链接的独立页面。
 */
const routes = [
  { path: '/', redirect: '/monitor' },

  // ---------------- 一级菜单 ----------------
  {
    path: '/monitor',
    name: 'monitor',
    component: () => import('@/views/Dashboard.vue'),
    meta: { title: '舆情监控', group: '业务监测', icon: 'Odometer', desc: '' }
  },
  {
    path: '/chat',
    name: 'chat',
    component: () => import('@/views/AiChat.vue'),
    meta: { title: 'AI 分析师', group: 'AI 分析', icon: 'ChatLineRound', desc: '基于当前数据范围提问' }
  },
  {
    path: '/reports',
    name: 'reports',
    component: () => import('@/views/ReportCenter.vue'),
    meta: { title: '报告中心', group: 'AI 分析', icon: 'Document', desc: '版本、正文与文件状态' }
  },
  {
    path: '/risk',
    name: 'risk',
    component: () => import('@/views/Alert.vue'),
    meta: { title: '风险预警', group: '处置', icon: 'Bell', desc: '指定日期扫描、处理与留痕' }
  },
  {
    path: '/review',
    name: 'review',
    component: () => import('@/views/ReviewCenter.vue'),
    meta: { title: '人工审核', group: '处置', icon: 'DocumentChecked', desc: '' }
  },
  {
    path: '/model-data',
    name: 'model-data',
    component: () => import('@/views/ModelData.vue'),
    meta: { title: '模型数据管理', group: '数据与任务', icon: 'Coin', desc: '' }
  },
  {
    path: '/tasks',
    name: 'tasks',
    component: () => import('@/views/CollectManagement.vue'),
    meta: { title: '任务管理', group: '数据与任务', icon: 'Download', desc: '按范围采集、批次进度、连续水位与失败补偿' }
  },

  // ---------------- 二级 / 深链接页面（不进菜单） ----------------
  {
    path: '/analysis',
    name: 'analysis',
    component: () => import('@/views/Analysis.vue'),
    meta: { title: '商品分析', group: '业务监测', icon: 'TrendCharts', desc: '统一筛选、指标状态与证据下钻' }
  },
  {
    path: '/search',
    name: 'search',
    component: () => import('@/views/Search.vue'),
    meta: { title: '评论搜索', group: '业务监测', icon: 'Search', desc: '条件检索、详情与导出' }
  },
  {
    path: '/ai',
    name: 'ai',
    component: () => import('@/views/AiInsight.vue'),
    meta: { title: '研判中心', group: 'AI 分析', icon: 'MagicStick', desc: '生成日报与查看发布版本' }
  },
  {
    path: '/ai-runs',
    name: 'ai-runs',
    component: () => import('@/views/AiRuns.vue'),
    meta: { title: 'AI 调用记录', group: 'AI 分析', icon: 'DataLine', desc: '模型调用与降级记录' }
  },
  {
    path: '/admin',
    name: 'admin',
    component: () => import('@/views/Admin.vue'),
    meta: { title: '基础配置', group: '数据与任务', icon: 'Setting', desc: '公司、品牌、品类、商品、渠道、标签与规则' }
  },
  {
    path: '/imports',
    name: 'imports',
    component: () => import('@/views/ReviewImports.vue'),
    meta: { title: '评论导入', group: '数据与任务', icon: 'UploadFilled', desc: 'Excel 模板、批次导入、逐行错误与重试' }
  },

  // ---------------- 旧路径重定向（保留 query） ----------------
  { path: '/dashboard', redirect: (to) => ({ path: '/monitor', query: to.query }) },
  { path: '/warning', redirect: (to) => ({ path: '/risk', query: to.query }) },
  { path: '/alert', redirect: (to) => ({ path: '/risk', query: to.query }) },
  { path: '/gov', redirect: (to) => ({ path: '/review', query: { ...to.query, tab: 'gov' } }) },
  { path: '/nlp', redirect: (to) => ({ path: '/review', query: { ...to.query, tab: 'nlp' } }) },
  { path: '/collect', redirect: (to) => ({ path: '/tasks', query: to.query }) },
  { path: '/schedule', redirect: (to) => ({ path: '/tasks', query: to.query }) },
  { path: '/cleaned', redirect: (to) => ({ path: '/monitor', query: to.query }) },
  { path: '/insight', redirect: (to) => ({ path: '/analysis', query: to.query }) },
  { path: '/history', redirect: (to) => ({ path: '/analysis', query: to.query }) },
  { path: '/competitive', redirect: (to) => ({ path: '/analysis', query: to.query }) },
  { path: '/qa', redirect: (to) => ({ path: '/chat', query: to.query }) },
  { path: '/report-versions', redirect: (to) => ({ path: '/reports', query: to.query }) },
  { path: '/:pathMatch(.*)*', redirect: '/monitor' }
]

const router = createRouter({
  history: createWebHashHistory(),
  routes
})

router.afterEach((to) => {
  document.title = `${to.meta.title || '舆情监控'} - 美妆舆情监控`
})

export default router
