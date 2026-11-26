<template>
  <div class="runs">
    <header class="runs__head">
      <h2>AI 调用记录</h2>
      <p>只显示当前浏览器的记录；未开启 <code>EAGLE_AI_DEMO_MONITOR_ENABLED</code> 时接口返回 404。</p>
    </header>

    <el-alert v-if="disabled" type="info" :closable="false" title="运行记录未开启" show-icon />

    <template v-else>
      <div class="runs__stats" v-loading="loading">
        <div class="stat"><span>请求总数</span><b>{{ stats.total }}</b></div>
        <div class="stat"><span>AI 成功</span><b>{{ stats.aiSucceeded }}</b></div>
        <div class="stat"><span>规则兜底</span><b>{{ stats.ruleFallback }}</b></div>
        <div class="stat"><span>失败 / 取消</span><b>{{ stats.failed }} / {{ stats.cancelled }}</b></div>
        <div class="stat"><span>平均 / P95 耗时</span><b>{{ stats.avgElapsedMs }} / {{ stats.p95ElapsedMs }} ms</b></div>
        <div class="stat"><span>Token（输入/输出）</span><b>{{ stats.inputTokens }} / {{ stats.outputTokens }}</b></div>
        <div class="stat"><span>usage 缺失</span><b>{{ stats.usageMissing }}</b></div>
      </div>

      <el-table :data="runs" size="small" empty-text="暂无记录">
        <el-table-column prop="startedAt" label="开始时间" width="180" />
        <el-table-column prop="state" label="状态" width="110" />
        <el-table-column prop="provider" label="来源" width="110" />
        <el-table-column label="数据源" width="120">
          <template #default="{ row }">
            <el-tag v-for="s in row.dataSources || []" :key="s" size="small" :type="s === 'ES' ? 'success' : 'info'" effect="plain">
              {{ s }}
            </el-tag>
            <span v-if="!(row.dataSources || []).length" class="muted">—</span>
          </template>
        </el-table-column>
        <el-table-column label="工具轨迹" min-width="220">
          <template #default="{ row }">{{ (row.tools || []).join(' → ') || '—' }}</template>
        </el-table-column>
        <el-table-column prop="elapsedMs" label="耗时(ms)" width="100" />
        <el-table-column label="兜底/错误" min-width="200">
          <template #default="{ row }">{{ row.fallbackReason || row.errorCode || '—' }}</template>
        </el-table-column>
      </el-table>
    </template>
  </div>
</template>

<script setup>
import { onMounted, ref } from 'vue'
import { conversationApi } from '@/api'

const loading = ref(false)
const disabled = ref(false)
const runs = ref([])
const stats = ref({
  total: 0, aiSucceeded: 0, ruleFallback: 0, failed: 0, cancelled: 0,
  avgElapsedMs: 0, p95ElapsedMs: 0, inputTokens: 0, outputTokens: 0, usageMissing: 0
})

onMounted(async () => {
  loading.value = true
  try {
    const [list, summary] = await Promise.all([
      conversationApi.runs({ page: 0, size: 20 }),
      conversationApi.runStats({ days: 7 })
    ])
    runs.value = (list?.items || []).map((item) => ({
      ...item,
      startedAt: item.startedAt ? new Date(item.startedAt).toLocaleString('zh-CN') : ''
    }))
    stats.value = { ...stats.value, ...(summary || {}) }
  } catch (e) {
    if (e?.response?.status === 404) {
      disabled.value = true
    }
  } finally {
    loading.value = false
  }
})
</script>

<style scoped>
.runs { padding: 20px; }
.runs__head h2 { margin: 0 0 6px; }
.runs__head p { margin: 0 0 16px; color: #8a8f99; font-size: 13px; }
.runs__stats { display: grid; grid-template-columns: repeat(auto-fit, minmax(150px, 1fr)); gap: 12px; margin-bottom: 16px; }
.stat { border: 1px solid #ececf1; border-radius: 10px; padding: 10px 12px; }
.stat span { display: block; font-size: 12px; color: #8a8f99; }
.stat b { font-size: 18px; }
</style>
