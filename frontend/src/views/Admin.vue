<template>
  <div>
    <el-alert title="基础配置。被评论或规则引用的记录禁止直接删除；已引用标签仅允许改名称。" type="info" :closable="false" style="margin-bottom:12px" />
    <div class="window-strip" v-if="dataset">
      <span>{{ dataset.industry }}{{ dataset.simulated ? '模拟' : '' }}数据 · 版本 {{ dataset.datasetVersion }}</span>
      <span>评论 {{ dataset.commentCount }} · 商品 {{ dataset.productCount }} · 品类 {{ dataset.categoryCount }} · 标签 {{ dataset.tagCount }}</span>
      <span>{{ dataset.startDate }} — {{ dataset.endDate }}</span>
    </div>
    <el-tabs v-model="tab">
      <el-tab-pane label="公司" name="company">
        <div class="tab-toolbar"><el-button size="small" type="primary" @click="edit('company')">新增公司</el-button></div>
        <el-table :data="companies" size="small" stripe>
          <el-table-column prop="id" label="ID" width="70" />
          <el-table-column prop="name" label="名称" />
          <el-table-column label="操作" width="140"><template #default="{row}"><el-button link type="primary" @click="edit('company',row)">编辑</el-button><el-button link type="danger" @click="remove('company',row)">删除</el-button></template></el-table-column>
        </el-table>
      </el-tab-pane>
      <el-tab-pane label="品牌" name="brand">
        <div class="tab-toolbar"><el-button size="small" type="primary" @click="edit('brand')">新增品牌</el-button></div>
        <el-table :data="brands" size="small" stripe>
          <el-table-column prop="id" label="ID" width="70" />
          <el-table-column prop="name" label="品牌名" />
          <el-table-column prop="companyId" label="公司 ID" width="100" />
          <el-table-column label="操作" width="140"><template #default="{row}"><el-button link type="primary" @click="edit('brand',row)">编辑</el-button><el-button link type="danger" @click="remove('brand',row)">删除</el-button></template></el-table-column>
        </el-table>
      </el-tab-pane>
      <el-tab-pane label="品类" name="category">
        <div class="tab-toolbar"><el-button size="small" type="primary" @click="edit('category')">新增品类</el-button></div>
        <el-table :data="categories" size="small" stripe>
          <el-table-column prop="id" label="ID" width="70" />
          <el-table-column prop="name" label="名称" />
          <el-table-column prop="level" label="层级" width="80" />
          <el-table-column prop="parentId" label="父级" width="80" />
          <el-table-column label="操作" width="140"><template #default="{row}"><el-button link type="primary" @click="edit('category',row)">编辑</el-button><el-button link type="danger" @click="remove('category',row)">删除</el-button></template></el-table-column>
        </el-table>
      </el-tab-pane>
      <el-tab-pane label="商品/SKU" name="product">
        <div class="tab-toolbar"><el-button size="small" type="primary" @click="edit('product')">新增商品</el-button></div>
        <el-table :data="products" size="small" stripe>
          <el-table-column prop="id" label="ID" width="70" />
          <el-table-column prop="sku" label="商品/SKU" width="160" />
          <el-table-column prop="title" label="标题" min-width="180" show-overflow-tooltip />
          <el-table-column label="价格" width="90"><template #default="{row}">{{ row.price == null ? '—' : row.price }}</template></el-table-column>
          <el-table-column label="操作" width="140"><template #default="{row}"><el-button link type="primary" @click="edit('product',row)">编辑</el-button><el-button link type="danger" @click="remove('product',row)">删除</el-button></template></el-table-column>
        </el-table>
      </el-tab-pane>
      <el-tab-pane label="渠道" name="channel">
        <div class="tab-toolbar"><el-button size="small" type="primary" @click="edit('channel')">新增渠道</el-button></div>
        <el-table :data="channels" size="small" stripe>
          <el-table-column prop="id" label="ID" width="70" />
          <el-table-column prop="name" label="渠道名" />
          <el-table-column prop="code" label="编码" width="120" />
          <el-table-column label="操作" width="140"><template #default="{row}"><el-button link type="primary" @click="edit('channel',row)">编辑</el-button><el-button link type="danger" @click="remove('channel',row)">删除</el-button></template></el-table-column>
        </el-table>
      </el-tab-pane>
      <el-tab-pane label="标签" name="tag">
        <div class="tab-toolbar"><el-button size="small" type="primary" @click="edit('tag')">新增标签</el-button><span class="muted">四级体系；已引用标签不可改父级/层级/极性</span></div>
        <el-table :data="tags" size="small" stripe max-height="560">
          <el-table-column prop="id" label="ID" width="70" />
          <el-table-column prop="name" label="名称" />
          <el-table-column prop="level" label="层级" width="80" />
          <el-table-column prop="parentId" label="父级" width="80" />
          <el-table-column prop="polarity" label="极性" width="100" />
          <el-table-column label="操作" width="140"><template #default="{row}"><el-button link type="primary" @click="edit('tag',row)">编辑</el-button><el-button link type="danger" @click="remove('tag',row)">删除</el-button></template></el-table-column>
        </el-table>
      </el-tab-pane>
      <el-tab-pane label="预警规则" name="rule">
        <div class="tab-toolbar"><el-button size="small" type="primary" @click="edit('rule')">新增规则</el-button></div>
        <el-table :data="rules" size="small" stripe>
          <el-table-column prop="name" label="名称" min-width="160" />
          <el-table-column prop="ruleType" label="类型" width="140" />
          <el-table-column prop="threshold" label="阈值" width="80" />
          <el-table-column prop="minSample" label="最小样本" width="90" />
          <el-table-column prop="windowDays" label="窗口(天)" width="90" />
          <el-table-column prop="targetName" label="目标" width="140" />
          <el-table-column prop="notifyChannel" label="通知" width="90" />
          <el-table-column label="启用" width="70"><template #default="{row}">{{ row.enabled ? '是' : '否' }}</template></el-table-column>
          <el-table-column label="操作" width="140"><template #default="{row}"><el-button link type="primary" @click="edit('rule',row)">编辑</el-button><el-button link type="danger" @click="remove('rule',row)">删除</el-button></template></el-table-column>
        </el-table>

        <div class="trial">
          <div class="trial__head">
            <b>规则试算</b>
            <span class="muted">只读预演：不会生成预警，也不写工单</span>
          </div>
          <div class="trial__form">
            <el-select v-model="trialForm.sku" clearable filterable placeholder="商品/SKU" style="width:200px">
              <el-option v-for="p in products" :key="p.id" :label="p.sku" :value="p.sku" />
            </el-select>
            <el-date-picker v-model="trialRange" type="daterange" value-format="YYYY-MM-DD"
              start-placeholder="开始" end-placeholder="结束" style="width:250px" />
            <el-input-number v-model="trialForm.threshold" :min="0" :max="100" :step="0.5" controls-position="right" style="width:130px" />
            <span class="muted">阈值 %</span>
            <el-input-number v-model="trialForm.minSample" :min="1" :max="100000" controls-position="right" style="width:130px" />
            <span class="muted">最小样本</span>
            <el-button type="primary" :loading="trialBusy" @click="runTrial">试算</el-button>
          </div>
          <div v-if="trialResult" class="trial__result">
            <el-tag :type="trialResult.hit ? 'danger' : 'success'">{{ trialResult.hit ? '会命中' : '不会命中' }}</el-tag>
            <span>样本 {{ trialResult.sample }} 条 · 差评 {{ trialResult.badCount }} 条 · 差评率 {{ trialResult.badRate ?? '—' }}% · 阈值 {{ trialResult.threshold }}%</span>
            <ul class="reasons"><li v-for="r in trialResult.reasons" :key="r">{{ r }}</li></ul>
            <div v-if="trialResult.samples?.length" class="samples">
              <p class="muted">差评样本：</p>
              <p v-for="s in trialResult.samples" :key="s.id" class="sample">· {{ s.content }}</p>
            </div>
          </div>
        </div>
      </el-tab-pane>
      <el-tab-pane label="演示权限" name="access">
        <el-alert type="warning" :closable="false" style="margin-bottom:12px"
          title="评论删除、导入回滚、索引重建/重放属于管理员操作：口令只存在本机浏览器，随请求头 X-Admin-Token 发送；操作者随 X-Operator 记入审计。" />
        <el-form label-width="120px" style="max-width:520px">
          <el-form-item label="管理员口令">
            <el-input v-model="access.token" show-password placeholder="默认演示口令见后端 eagle.demo.admin-token" />
          </el-form-item>
          <el-form-item label="操作者">
            <el-input v-model="access.operator" placeholder="如 张三（演示）" />
          </el-form-item>
          <el-form-item>
            <el-button type="primary" @click="saveAccess">保存到本机</el-button>
            <el-button @click="clearAccess">清除</el-button>
            <span class="muted" style="margin-left:8px">
              {{ access.token ? '已配置写权限' : '未配置：删除/回滚/重建会被拒绝' }}
            </span>
          </el-form-item>
        </el-form>

        <el-divider />
        <el-alert type="info" :closable="false" style="margin-bottom:12px"
          title="报告读取身份：生产环境由网关注入 X-Authenticated-User，前端不发送任何自报身份；只有演示模式（后端 eagle.demo.enabled=true 且该身份在授权配置里）才随请求发送 X-User。" />
        <el-form label-width="120px" style="max-width:520px">
          <el-form-item label="演示模式">
            <el-switch v-model="readAccess.demoMode" />
            <span class="muted" style="margin-left:8px">关闭后请求不带 X-User，读不到就是读不到</span>
          </el-form-item>
          <el-form-item label="演示身份">
            <el-input v-model="readAccess.user" :disabled="!readAccess.demoMode" placeholder="demo" />
          </el-form-item>
          <el-form-item>
            <el-button type="primary" @click="saveReadAccess">保存到本机</el-button>
            <span class="muted" style="margin-left:8px">{{ readAccessHint }}</span>
          </el-form-item>
        </el-form>
      </el-tab-pane>
    </el-tabs>

    <el-dialog v-model="dialog" :title="dialogTitle" width="520px">
      <el-form :model="form" label-width="108px">
        <template v-if="kind==='company' || kind==='brand' || kind==='channel'">
          <el-form-item label="名称"><el-input v-model="form.name" /></el-form-item>
          <el-form-item v-if="kind==='brand'" label="公司 ID"><el-input v-model="form.companyId" /></el-form-item>
        </template>
        <template v-else-if="kind==='category'">
          <el-form-item label="名称"><el-input v-model="form.name" /></el-form-item>
          <el-form-item label="层级"><el-input-number v-model="form.level" :min="1" :max="4" /></el-form-item>
          <el-form-item label="父级 ID"><el-input v-model="form.parentId" placeholder="留空表示顶级" /></el-form-item>
        </template>
        <template v-else-if="kind==='product'">
          <el-form-item label="商品/SKU"><el-input v-model="form.sku" placeholder="例如：演示护肤精华A" /></el-form-item>
          <el-form-item label="标题"><el-input v-model="form.title" /></el-form-item>
          <el-form-item label="价格"><el-input-number v-model="form.price" :min="0" :precision="2" /></el-form-item>
          <el-form-item label="品牌 ID"><el-input v-model="form.brandId" /></el-form-item>
          <el-form-item label="品类 ID"><el-input v-model="form.categoryId" /></el-form-item>
          <el-form-item label="渠道 ID"><el-input v-model="form.channelId" /></el-form-item>
        </template>
        <template v-else-if="kind==='tag'">
          <el-form-item label="名称"><el-input v-model="form.name" /></el-form-item>
          <el-form-item label="层级"><el-input-number v-model="form.level" :min="1" :max="4" /></el-form-item>
          <el-form-item label="父级 ID"><el-input v-model="form.parentId" /></el-form-item>
          <el-form-item label="极性">
            <el-select v-model="form.polarity" style="width:100%">
              <el-option label="NONE" value="NONE" />
              <el-option label="POSITIVE" value="POSITIVE" />
              <el-option label="NEGATIVE" value="NEGATIVE" />
            </el-select>
          </el-form-item>
        </template>
        <template v-else-if="kind==='rule'">
          <el-form-item label="名称"><el-input v-model="form.name" /></el-form-item>
          <el-form-item label="类型">
            <el-select v-model="form.ruleType" style="width:100%">
              <el-option label="NEGATIVE_RATIO 差评率" value="NEGATIVE_RATIO" />
              <el-option label="PSI_DROP 情感指数" value="PSI_DROP" />
            </el-select>
          </el-form-item>
          <el-form-item label="阈值"><el-input v-model="form.threshold" placeholder="差评率为 0～100，最多 3 位小数" /></el-form-item>
          <el-form-item label="最小样本"><el-input-number v-model="form.minSample" :min="0" /></el-form-item>
          <el-form-item label="窗口天数"><el-input-number v-model="form.windowDays" :min="1" /></el-form-item>
          <el-form-item label="维度"><el-input v-model="form.dimension" placeholder="SKU" /></el-form-item>
          <el-form-item label="目标 ID"><el-input v-model="form.targetId" /></el-form-item>
          <el-form-item label="目标名称"><el-input v-model="form.targetName" /></el-form-item>
          <el-form-item label="通知方式">
            <el-select v-model="form.notifyChannel" style="width:100%">
              <el-option label="站内 LOCAL" value="LOCAL" />
            </el-select>
          </el-form-item>
          <el-form-item label="启用"><el-switch v-model="form.enabled" /></el-form-item>
          <el-form-item label="说明"><el-input v-model="form.description" type="textarea" /></el-form-item>
        </template>
      </el-form>
      <template #footer>
        <el-button @click="dialog=false">取消</el-button>
        <el-button type="primary" @click="save">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>
<script setup>
import { computed, inject, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  accessIdentity,
  adminCredentials,
  dimensionApi,
  saveAccessIdentity,
  saveAdminCredentials,
  warningApi
} from '@/api'

const dataset = inject('dataset', ref(null))
const tab = ref('company')
const companies = ref([])
const brands = ref([])
const categories = ref([])
const products = ref([])
const channels = ref([])
const tags = ref([])
const rules = ref([])
const dialog = ref(false)
const kind = ref('company')
const dialogTitle = ref('新增')
const form = reactive({})
const trialBusy = ref(false)
const trialResult = ref(null)
const trialRange = ref([])
const trialForm = reactive({ sku: '', threshold: 5, minSample: 20 })
const access = reactive(adminCredentials())
// 报告读取身份：和写权限分开配置，避免「有口令就能读一切」的误解
const readAccess = reactive({
  user: accessIdentity().user,
  demoMode: accessIdentity().demoMode
})
const readAccessHint = computed(() =>
  readAccess.demoMode ? `当前演示身份：${readAccess.user || 'demo'}` : '当前：不发送自报身份（等网关注入）'
)

function saveAccess() {
  saveAdminCredentials(access.token.trim(), access.operator.trim())
  ElMessage.success(access.token ? '已保存写操作凭据' : '已清除写操作凭据')
}

function saveReadAccess() {
  saveAccessIdentity(readAccess.user.trim(), readAccess.demoMode)
  ElMessage.success(readAccess.demoMode ? `已保存演示身份：${readAccess.user.trim() || 'demo'}` : '已关闭自报身份')
}

function clearAccess() {
  access.token = ''
  access.operator = ''
  saveAdminCredentials('', '')
  ElMessage.info('已清除本机凭据，写操作会被拒绝')
}

async function runTrial() {
  trialBusy.value = true
  try {
    trialResult.value = await warningApi.trial({
      sku: trialForm.sku || undefined,
      startDate: trialRange.value?.[0],
      endDate: trialRange.value?.[1],
      threshold: trialForm.threshold,
      minSample: trialForm.minSample
    })
  } finally {
    trialBusy.value = false
  }
}

async function loadAll() {
  const [co, b, c, p, ch, t, r] = await Promise.all([
    dimensionApi.companies(),
    dimensionApi.brands(),
    dimensionApi.categories(),
    dimensionApi.products(),
    dimensionApi.channels(),
    dimensionApi.tags(),
    dimensionApi.alertRules()
  ])
  companies.value = co || []
  brands.value = b || []
  categories.value = c || []
  products.value = p || []
  channels.value = ch || []
  tags.value = t || []
  rules.value = r || []
}

function edit(k, row) {
  kind.value = k
  dialogTitle.value = (row ? '编辑' : '新增') + ({ company:'公司', brand:'品牌', category:'品类', product:'商品', channel:'渠道', tag:'标签', rule:'规则' }[k] || '')
  Object.keys(form).forEach((key) => delete form[key])
  Object.assign(form, row || { enabled: true, windowDays: 1, minSample: 0, notifyChannel: 'LOCAL', dimension: 'SKU', ruleType: 'NEGATIVE_RATIO', polarity: 'NONE', level: 1 })
  if (!row && k === 'product') form.price = null
  dialog.value = true
}

async function save() {
  const payload = { ...form }
  if (payload.parentId === '') payload.parentId = null
  if (kind.value === 'rule' && payload.threshold != null) payload.threshold = Number(payload.threshold)
  if (kind.value === 'company') await dimensionApi.saveCompany(payload)
  else if (kind.value === 'brand') await dimensionApi.saveBrand(payload)
  else if (kind.value === 'category') await dimensionApi.saveCategory(payload)
  else if (kind.value === 'product') await dimensionApi.saveProduct(payload)
  else if (kind.value === 'channel') await dimensionApi.saveChannel(payload)
  else if (kind.value === 'tag') await dimensionApi.saveTag(payload)
  else if (kind.value === 'rule') await dimensionApi.saveAlertRule(payload)
  ElMessage.success('保存成功')
  dialog.value = false
  await loadAll()
}

async function remove(k, row) {
  await ElMessageBox.confirm(`确定删除「${row.name || row.sku || row.title}」？被引用记录将被拒绝删除。`, '确认删除', { type: 'warning' })
  if (k === 'company') await dimensionApi.deleteCompany(row.id)
  else if (k === 'brand') await dimensionApi.deleteBrand(row.id)
  else if (k === 'category') await dimensionApi.deleteCategory(row.id)
  else if (k === 'product') await dimensionApi.deleteProduct(row.id)
  else if (k === 'channel') await dimensionApi.deleteChannel(row.id)
  else if (k === 'tag') await dimensionApi.deleteTag(row.id)
  else if (k === 'rule') await dimensionApi.deleteAlertRule(row.id)
  ElMessage.success('已删除')
  await loadAll()
}

onMounted(loadAll)
</script>
<style scoped>
.tab-toolbar { display:flex; gap:12px; align-items:center; padding: 4px 0 12px; }
.window-strip { display:flex; gap:18px; flex-wrap:wrap; margin-bottom:14px; font-size:13px; color:#4b5563; }
.muted { color:#7b8494; font-size:12px; }
.trial { margin-top: 18px; padding: 16px; border: 1px solid #e6ebf2; border-radius: 10px; background: #fbfcfe; }
.trial__head { display: flex; gap: 10px; align-items: baseline; margin-bottom: 12px; }
.trial__form { display: flex; gap: 10px; align-items: center; flex-wrap: wrap; }
.trial__result { margin-top: 14px; display: flex; gap: 10px; align-items: center; flex-wrap: wrap; font-size: 13px; color: #455b76; }
.reasons { margin: 8px 0 0; padding-left: 18px; color: #7b8494; font-size: 12px; line-height: 1.9; }
.samples { margin-top: 8px; }
.sample { font-size: 12px; color: #455b76; line-height: 1.8; margin: 2px 0; }
</style>
