<template>
  <div class="runs">
    <header class="runs__head">
      <h2>AI 调用记录</h2>
      <p>显示当前浏览器的请求。统计范围为最近 7 天。</p>
    </header>

    <el-alert v-if="loadError" type="error" :closable="false" :title="loadError" show-icon />

    <template v-else>
      <div class="runs__stats" v-loading="loading">
        <div class="stat"><span>请求总数</span><b>{{ stats.total }}</b></div>
        <div class="stat"><span>成功</span><b>{{ stats.succeeded }}</b></div>
        <div class="stat"><span>失败 / 取消</span><b>{{ stats.failed }} / {{ stats.cancelled }}</b></div>
      </div>

      <el-table :data="runs" size="small" empty-text="暂无记录">
        <el-table-column prop="startedAt" label="开始时间" width="180" />
        <el-table-column prop="state" label="状态" width="110" />
        <el-table-column prop="modelCalls" label="模型调用" width="110" />
        <el-table-column prop="toolCalls" label="工具调用" width="110" />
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
const loadError = ref('')
const runs = ref([])
const stats = ref({ total: 0, succeeded: 0, failed: 0, cancelled: 0 })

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
    loadError.value = e?.response?.data?.message || e.message || '加载调用记录失败'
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
