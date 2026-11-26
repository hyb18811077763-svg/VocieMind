<template>
  <div class="source-panel">
    <div class="source-panel__head">
      <div>
        <h3>采集来源</h3>
        <p class="hint">
          来源决定「这个平台从哪里取评论」。同一平台只允许一个启用来源；配置文件中登记的来源在这里只读展示。
          试抓只读第一页，不建批次、不写 Hive、不发 NLP。
        </p>
      </div>
      <el-button type="primary" @click="openCreate">新增来源</el-button>
    </div>

    <el-alert v-if="loadError" type="error" :closable="false" show-icon class="mb">
      <template #title>{{ loadError }}</template>
      <el-button link type="primary" @click="load">重试</el-button>
    </el-alert>

    <el-table v-loading="loading" :data="rows" size="small" border>
      <el-table-column label="来源" min-width="170">
        <template #default="{ row }">
          <div class="cell-name">{{ row.name }}</div>
          <div class="cell-sub">
            <code>{{ row.code }}</code>
            <!-- 版本放在来源标识旁边：改过模板的来源一眼能看出是哪一版，不用再占一列 -->
            <el-tag size="small" type="info">v{{ row.configVersion }}</el-tag>
            <el-tag v-if="row.builtin" size="small" type="info">配置文件·只读</el-tag>
            <el-tag v-if="row.effective" size="small" type="success">生效中</el-tag>
          </div>
        </template>
      </el-table-column>
      <el-table-column prop="platform" label="绑定平台" width="112" />
      <el-table-column prop="sourceType" label="类型" width="68" />
      <el-table-column label="目标" min-width="172">
        <template #default="{ row }">
          <div class="cell-url">{{ row.baseUrl || '—' }}</div>
          <div class="cell-sub"><code>{{ row.targetTemplate || '—' }}</code></div>
        </template>
      </el-table-column>
      <el-table-column label="启停" width="78">
        <template #default="{ row }">
          <el-switch
            v-if="!row.builtin"
            :model-value="row.enabled"
            :loading="toggling === row.id"
            @change="(val) => toggle(row, val)"
          />
          <span v-else class="cell-sub">只读</span>
        </template>
      </el-table-column>
      <el-table-column label="最近试抓" min-width="190">
        <template #default="{ row }">
          <template v-if="row.lastResult">
            <el-tag :type="row.lastResult.ok ? 'success' : 'danger'" size="small">
              {{ row.lastResult.ok ? '通过' : row.lastResult.errorCode }}
            </el-tag>
            <span class="cell-sub"> {{ row.lastResult.totalItems }} 条 / {{ row.lastResult.elapsedMs }}ms</span>
            <div class="cell-sub">{{ row.lastResult.message }}</div>
          </template>
          <span v-else class="cell-sub">未试抓</span>
          <!-- 不可用原因写在「最近试抓」下面：它和「能不能抓、抓哪儿」是同一件事，放操作列会被挤成竖排 -->
          <div v-if="row.issue" class="cell-sub issue">{{ row.issue }}</div>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="120">
        <template #default="{ row }">
          <el-button link type="primary" @click="openProbe(row)">试抓</el-button>
          <el-button v-if="!row.builtin" link type="primary" @click="openEdit(row)">编辑</el-button>
        </template>
      </el-table-column>
    </el-table>

    <!-- 编辑/新增 -->
    <el-dialog v-model="formOpen" :title="editingId ? '编辑采集来源' : '新增采集来源'" width="620px">
      <el-form :model="form" label-width="120px" size="default">
        <el-form-item label="显示名" required>
          <el-input v-model="form.name" placeholder="例如：中文评论测试站" maxlength="80" />
        </el-form-item>
        <el-form-item label="稳定来源标识" required>
          <el-input v-model="form.code" :disabled="!!editingId" placeholder="例如 test-station（写进任务与归档，创建后不可改）" />
        </el-form-item>
        <el-form-item label="平台" required>
          <el-input v-model="form.platform" placeholder="例如 TEST（与手动采集/定时计划里的平台一致）" />
        </el-form-item>
        <el-form-item label="允许前缀" required>
          <el-input v-model="form.baseUrl" placeholder="http://127.0.0.1:18082/reviews" />
        </el-form-item>
        <el-form-item label="目标模板" required>
          <el-input
            v-model="form.targetTemplate"
            type="textarea"
            :rows="2"
            placeholder="http://127.0.0.1:18082/reviews?sku={sku}&date={date}"
          />
          <div class="hint">支持 {sku}（必填）与 {date}（可选，定时按业务日填充）；分页参数由采集器追加。</div>
        </el-form-item>
        <el-form-item label="启用">
          <el-switch v-model="form.enabled" />
        </el-form-item>
        <el-form-item label="备注">
          <el-input v-model="form.note" type="textarea" :rows="2" placeholder="为什么这么配、谁批的（排障时有用）" />
        </el-form-item>
      </el-form>
      <div class="hint">
        保存时会校验：协议只允许 http/https，主机与端口必须在白名单内，模板必须以允许前缀开头。
      </div>
      <template #footer>
        <el-button @click="formOpen = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>

    <!-- 试抓 -->
    <el-dialog v-model="probeOpen" title="试抓一页" width="640px">
      <div class="probe-target">
        <span class="cell-sub">来源</span>
        <code>{{ probeSource }}</code>
      </div>
      <el-form :inline="true" size="small" class="probe-form">
        <el-form-item label="商品 SKU">
          <el-input v-model="probeForm.sku" placeholder="TEST-9601" style="width: 160px" />
        </el-form-item>
        <el-form-item label="日期">
          <el-input v-model="probeForm.date" placeholder="2026-11-24" style="width: 140px" />
        </el-form-item>
        <el-form-item>
          <el-button type="primary" :loading="probing" @click="runProbe">试抓</el-button>
        </el-form-item>
      </el-form>

      <el-alert v-if="probeResult" :type="probeResult.ok ? (probeResult.emptyPage ? 'warning' : 'success') : 'error'"
                :closable="false" show-icon class="mb">
        <template #title>{{ probeResult.message }}</template>
        <div class="cell-sub">
          {{ probeResult.finalUrl }} · HTTP {{ probeResult.httpStatus }} · {{ probeResult.elapsedMs }}ms
          <span v-if="probeResult.errorCode"> · {{ probeResult.errorCode }}</span>
        </div>
      </el-alert>

      <el-table v-if="probeResult && probeResult.items?.length" :data="probeResult.items" size="small" border>
        <el-table-column prop="id" label="评论 ID" width="150" />
        <el-table-column prop="content" label="正文" min-width="260" show-overflow-tooltip />
        <el-table-column prop="publishTime" label="发布时间" width="160" />
        <el-table-column prop="score" label="评分" width="70" />
      </el-table>
      <template #footer>
        <el-button @click="probeOpen = false">关闭</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { onMounted, reactive, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { collectApi } from '../api'

const rows = ref([])
const loading = ref(false)
const loadError = ref('')
const toggling = ref(null)

const formOpen = ref(false)
const saving = ref(false)
const editingId = ref(null)
const form = reactive({
  name: '', code: '', platform: '', baseUrl: '', targetTemplate: '', enabled: true, note: ''
})

const probeOpen = ref(false)
const probing = ref(false)
const probeSource = ref('')
const probeId = ref(null)
const probeForm = reactive({ sku: 'TEST-9601', date: '2026-11-24' })
const probeResult = ref(null)

async function load () {
  loading.value = true
  loadError.value = ''
  try {
    rows.value = await collectApi.sources()
  } catch (e) {
    loadError.value = e.message || '采集来源加载失败'
  } finally {
    loading.value = false
  }
}

function openCreate () {
  editingId.value = null
  Object.assign(form, {
    name: '', code: '', platform: '', baseUrl: '', targetTemplate: '', enabled: true, note: ''
  })
  formOpen.value = true
}

function openEdit (row) {
  editingId.value = row.id
  Object.assign(form, {
    name: row.name,
    code: row.code,
    platform: row.platform,
    baseUrl: row.baseUrl || '',
    targetTemplate: row.targetTemplate || '',
    enabled: row.enabled,
    note: ''
  })
  formOpen.value = true
}

async function save () {
  saving.value = true
  try {
    const payload = { ...form }
    if (editingId.value) {
      await collectApi.saveSource(editingId.value, payload)
    } else {
      await collectApi.saveSource(null, payload)
    }
    ElMessage.success('已保存')
    formOpen.value = false
    await load()
  } catch (e) {
    ElMessage.error(e.message || '保存失败')
  } finally {
    saving.value = false
  }
}

async function toggle (row, enabled) {
  toggling.value = row.id
  try {
    await collectApi.toggleSource(row.id, enabled)
    await load()
  } catch (e) {
    ElMessage.error(e.message || '启停失败')
  } finally {
    toggling.value = null
  }
}

function openProbe (row) {
  probeSource.value = row.code
  probeId.value = row.id
  probeResult.value = row.lastResult || null
  probeOpen.value = true
}

async function runProbe () {
  probing.value = true
  try {
    probeResult.value = await collectApi.testSource({
      id: probeId.value,
      sku: probeForm.sku,
      date: probeForm.date
    })
    await load()
  } catch (e) {
    probeResult.value = {
      ok: false, message: e.message || '试抓失败', finalUrl: '', httpStatus: 0, elapsedMs: 0, items: []
    }
  } finally {
    probing.value = false
  }
}

onMounted(load)
defineExpose({ load })
</script>

<style scoped>
.source-panel { padding: 4px 0 12px; }
.source-panel__head { display: flex; align-items: flex-start; justify-content: space-between; gap: 16px; }
.source-panel__head h3 { margin: 0 0 4px; font-size: 15px; }
.hint { margin: 4px 0 12px; color: #7c8aa5; font-size: 12px; line-height: 1.6; }
.cell-name { font-weight: 600; }
.cell-sub { color: #7c8aa5; font-size: 12px; line-height: 1.5; }
.cell-url { font-size: 12px; word-break: break-all; }
.issue { color: #c2410c; margin-left: 6px; }
.mb { margin-bottom: 12px; }
.probe-target { display: flex; gap: 8px; align-items: center; margin-bottom: 8px; }
.probe-form { margin-bottom: 4px; }
code { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; font-size: 12px; }
</style>
