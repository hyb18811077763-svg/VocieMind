<template>
  <div>
    <div class="metric-grid">
      <MetricCard label="定时任务总数" :value="schedules.length" unit="个" color="rgba(30,111,255,0.09)" />
      <MetricCard label="已启用" :value="enabledCount" unit="个" color="rgba(22,163,74,0.1)" />
      <MetricCard label="累计执行" :value="runCount" unit="次" color="rgba(0,180,166,0.1)" />
      <MetricCard label="覆盖平台" :value="platformCount" unit="个" color="rgba(255,106,0,0.1)" />
    </div>

    <div class="eagle-card">
      <el-alert type="info" :closable="false" show-icon style="margin: 16px 18px 0">
        <template #title>
          定时抓取 = 采风任务的调度参数。这里只配置「抓什么、多久抓一次、抓多少、失败怎么办」，
          真实的按周期调度在正式项目中接入；当前可用「立即执行」走一次完整采风链路。
        </template>
      </el-alert>

      <div class="eagle-card__head">
        <div class="eagle-card__title">定时抓取配置</div>
        <el-button type="primary" size="small" :icon="Plus" @click="openDialog()">新增配置</el-button>
      </div>
      <div class="eagle-card__body">
        <el-table :data="schedules" size="small" stripe v-loading="loading">
          <el-table-column prop="name" label="任务名称" min-width="180" show-overflow-tooltip />
          <el-table-column prop="platform" label="平台" width="90" />
          <el-table-column label="类型" width="90">
            <template #default="{ row }">{{ row.taskType === 'PRODUCT' ? '抓商品' : '抓评论' }}</template>
          </el-table-column>
          <el-table-column label="目标" min-width="150">
            <template #default="{ row }">
              <el-tag size="small" effect="plain" style="margin-right: 6px">{{ targetTypeText(row.targetType) }}</el-tag>
              {{ row.targetName || '-' }}
            </template>
          </el-table-column>
          <el-table-column label="调度周期" width="140">
            <template #default="{ row }">
              <div>{{ scheduleText(row) }}</div>
              <div class="sub">{{ row.scheduleType }}</div>
            </template>
          </el-table-column>
          <el-table-column label="抓取参数" width="170">
            <template #default="{ row }">
              <div class="sub">页数 ≤ {{ row.maxPages }} · 条数 ≤ {{ row.maxComments }}</div>
              <div class="sub">重试 {{ row.retryTimes }} 次 · {{ row.useProxy ? '用代理' : '不用代理' }}</div>
            </template>
          </el-table-column>
          <el-table-column label="状态" width="76">
            <template #default="{ row }">
              <el-switch :model-value="row.enabled" @change="(v) => toggle(row, v)" />
            </template>
          </el-table-column>
          <el-table-column label="下次执行" width="150">
            <template #default="{ row }">
              <span v-if="row.enabled">{{ row.nextRunTime || '—' }}</span>
              <span v-else class="muted">已停用</span>
            </template>
          </el-table-column>
          <el-table-column label="最近执行" width="200">
            <template #default="{ row }">
              <div class="sub">{{ row.lastRunTime || '未执行' }}<span v-if="row.runCount"> · 累计 {{ row.runCount }} 次</span></div>
              <div class="sub ellipsis" :title="row.lastMessage">{{ row.lastMessage || '' }}</div>
            </template>
          </el-table-column>
          <el-table-column label="操作" width="160" fixed="right">
            <template #default="{ row }">
              <el-button link type="primary" size="small" :loading="runningId === row.id" @click="runNow(row)">立即执行</el-button>
              <el-button link type="primary" size="small" @click="openDialog(row)">编辑</el-button>
              <el-button link type="danger" size="small" @click="remove(row)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>
      </div>
    </div>

    <el-dialog v-model="dialog" :title="form.id ? '编辑定时抓取配置' : '新增定时抓取配置'" width="640px">
      <el-form :model="form" label-width="100px">
        <el-form-item label="任务名称"><el-input v-model="form.name" :placeholder="generatedName" maxlength="128"/><span class="hint">留空自动生成，可自行修改</span></el-form-item>
        <el-form-item label="目标渠道" required><el-select v-model="form.platform" style="width:100%" @change="form.productId=null"><el-option v-for="c in channelOptions" :key="c.id" :label="c.name" :value="c.name"/></el-select></el-form-item>
        <el-form-item label="目标品类" required><el-select v-model="form.categoryIds" multiple filterable placeholder="请选择品类，可多选" style="width:100%" @change="form.productId=null"><el-option v-for="c in options.categories" :key="c.id" :label="c.name" :value="c.id"/></el-select></el-form-item>
        <el-form-item label="目标商品"><el-select v-model="form.productId" clearable filterable :disabled="!form.categoryIds.length" placeholder="所选渠道、品类下的全部商品" style="width:100%"><el-option v-for="p in matchingProducts" :key="p.id" :label="p.sku+' · '+p.title" :value="p.id"/></el-select><span class="hint">不选则采集范围内全部已维护商品；固定采集评论。</span></el-form-item>
        <el-form-item label="采集频率"><el-radio-group v-model="form.scheduleType"><el-radio label="HOURLY">每小时</el-radio><el-radio label="DAILY">每天</el-radio><el-radio label="WEEKLY">每周</el-radio></el-radio-group></el-form-item>
        <el-form-item v-if="form.scheduleType==='WEEKLY'" label="星期"><el-select v-model="form.weekday"><el-option v-for="(w,i) in weekdays" :key="i" :label="w" :value="i+1"/></el-select></el-form-item>
        <el-form-item v-if="form.scheduleType==='HOURLY'" label="执行分钟"><el-select v-model="hourMinute" style="width:160px"><el-option v-for="m in 60" :key="m" :label="'每小时第 '+(m-1)+' 分钟'" :value="m-1"/></el-select></el-form-item>
        <el-form-item v-else label="执行时间"><el-time-select v-model="form.runAt" start="00:00" step="00:15" end="23:45" style="width:160px"/><span class="hint">北京时间 UTC+8</span></el-form-item>
        <el-form-item label="启用配置"><el-switch v-model="form.enabled"/><span class="hint">当前MVP仅保存配置，尚未自动触发。</span></el-form-item>
        <el-collapse v-model="advanced"><el-collapse-item title="高级设置（已提供默认值）" name="advanced">
          <el-form-item label="单次条数"><el-input-number v-model="form.maxComments" :min="10" :max="5000" :step="50"/></el-form-item>
          <el-form-item label="失败重试"><el-input-number v-model="form.retryTimes" :min="0" :max="10"/><span class="hint">次</span></el-form-item>
          <el-form-item label="失败告警"><el-switch v-model="form.alertOnFail"/></el-form-item>
          <el-form-item label="备注"><el-input v-model="form.remark" type="textarea" :rows="2" maxlength="512"/></el-form-item>
          <p class="hint">条数、重试、告警为配置参数；当前模拟执行尚未按这些参数控制。</p>
        </el-collapse-item></el-collapse>
      </el-form>
      <template #footer>
        <el-button @click="dialog = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="save">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus } from '@element-plus/icons-vue'
import MetricCard from '@/components/MetricCard.vue'
import { dimensionApi, scheduleApi } from '@/api'

const channelOptions=ref([]), advanced=ref([])
const weekdays = ['周一', '周二', '周三', '周四', '周五', '周六', '周日']

const schedules = ref([])
const options = ref({ brands: [], categories: [] })
const products = ref([])
const loading = ref(false)
const saving = ref(false)
const runningId = ref(null)
const dialog = ref(false)

const form = reactive({
  id: null, name: '', platform: '京东', taskType: 'COMMENT',
  categoryIds:[],productId:null,targetType: 'CATEGORY', targetId: null, targetName: '',
  scheduleType: 'DAILY', runAt: '03:00', weekday: 1,
  maxPages: 20, maxComments: 300, retryTimes: 3,
  useProxy: true, alertOnFail: true, enabled: true, remark: ''
})

const enabledCount = computed(() => schedules.value.filter((s) => s.enabled).length)
const platformCount = computed(() => new Set(schedules.value.map((s) => s.platform)).size)
const runCount = computed(() => schedules.value.reduce((a, s) => a + (s.runCount || 0), 0))
const generatedName=computed(()=>`${form.platform}－${form.categoryIds.map(id=>options.value.categories.find(c=>String(c.id)===String(id))?.name||'').filter(Boolean).join('、')||'品类'}－${{HOURLY:'每小时',DAILY:'每日',WEEKLY:'每周'}[form.scheduleType]}采集`)
const hourMinute=computed({get:()=>Number((form.runAt||'00:00').slice(3)),set:v=>form.runAt='00:'+String(v).padStart(2,'0')})
const matchingProducts=computed(()=>{const ids=new Set(form.categoryIds.map(String));let changed=true;while(changed){changed=false;for(const c of options.value.categories)if(ids.has(String(c.parentId))&&!ids.has(String(c.id))){ids.add(String(c.id));changed=true}}const channel=channelOptions.value.find(c=>c.name===form.platform);return products.value.filter(p=>channel&&String(p.channelId)===String(channel.id)&&ids.has(String(p.categoryId)))})

function targetTypeText(t) {
  return { SKU: '商品', BRAND: '品牌', CATEGORY: '品类' }[t] || t
}

function scheduleText(row) {
  const at = row.runAt || '03:00'
  if (row.scheduleType === 'HOURLY') return `每小时 ${at.slice(3)} 分`
  if (row.scheduleType === 'WEEKLY') return `${weekdays[(row.weekday || 1) - 1]} ${at}`
  return `每天 ${at}`
}

async function loadOptions() {
  const [cats,ch,p]=await Promise.all([dimensionApi.categories(),dimensionApi.channels(),dimensionApi.products()]);options.value={categories:cats};channelOptions.value=ch;products.value=p
}

async function load() {
  loading.value = true
  try {
    schedules.value = await scheduleApi.list()
  } finally {
    loading.value = false
  }
}

function openDialog(row) {
  Object.assign(form, {
    id: row?.id ?? null,
    name: row?.name ?? '',
    platform: row?.platform ?? '京东',
    taskType: 'COMMENT',
    categoryIds: row?.categoryIds?.length ? [...row.categoryIds] : row?.targetType==='CATEGORY'?[row.targetId]:row?.targetType==='SKU'?[products.value.find(p=>String(p.id)===String(row.targetId))?.categoryId].filter(Boolean):[],
    productId: row?.targetType==='SKU'?row.targetId:null,
    targetType: row?.targetType ?? 'SKU',
    targetId: row?.targetId ?? null,
    targetName: row?.targetName ?? '',
    scheduleType: row?.scheduleType ?? 'DAILY',
    runAt: row?.runAt ?? '03:00',
    weekday: row?.weekday ?? 1,
    maxPages: row?.maxPages ?? 20,
    maxComments: row?.maxComments ?? 300,
    retryTimes: row?.retryTimes ?? 3,
    useProxy: row?.useProxy ?? true,
    alertOnFail: row?.alertOnFail ?? true,
    enabled: row?.enabled ?? true,
    remark: row?.remark ?? ''
  })
  advanced.value=[]
  dialog.value = true
}

async function save() {
  if(!form.categoryIds.length)return ElMessage.warning('请选择目标品类')
  if(!matchingProducts.value.length)return ElMessage.warning('所选渠道、品类下没有已维护的商品')
  if(form.productId&&!matchingProducts.value.some(p=>String(p.id)===String(form.productId)))return ElMessage.warning('请重新选择范围内的商品')
  if(!form.runAt)return ElMessage.warning('请选择执行时间')
  saving.value = true
  try {
    const names=form.categoryIds.map(id=>options.value.categories.find(c=>String(c.id)===String(id))?.name).filter(Boolean)
    await scheduleApi.save({ ...form,name:form.name.trim()||generatedName.value.slice(0,128),taskType:'COMMENT',targetType:form.productId?'SKU':'CATEGORY',targetId:form.productId||form.categoryIds[0],targetName:(form.productId?matchingProducts.value.find(p=>String(p.id)===String(form.productId))?.sku:names.join('、')+'（全部商品）').slice(0,128) })
    ElMessage.success('配置已保存')
    dialog.value = false
    await load()
  } finally {
    saving.value = false
  }
}

async function toggle(row, enabled) {
  await scheduleApi.toggle(row.id, enabled)
  ElMessage.success(enabled ? '已启用' : '已停用')
  await load()
}

async function runNow(row) {
  runningId.value = row.id
  try {
    const message = await scheduleApi.runNow(row.id)
    ElMessage.success(message || '执行完成')
    await load()
  } finally {
    runningId.value = null
  }
}

async function remove(row) {
  await ElMessageBox.confirm(`确定删除定时任务「${row.name}」？`, '确认删除', { type: 'warning' })
  await scheduleApi.remove(row.id)
  ElMessage.success('已删除')
  await load()
}

onMounted(async () => {
  try {
    await loadOptions()
    await load()
  } catch (e) {
    console.error('定时抓取配置加载失败', e)
  }
})
</script>

<style scoped>
.muted { font-size: 12px; color: var(--eagle-text-2); }
.sub { font-size: 11.5px; color: #9ca3af; line-height: 1.5; }
.ellipsis { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; max-width: 190px; }
.hint { font-size: 12px; color: #9ca3af; margin-left: 8px; }
</style>
