<template>
 <div>
  <div class="filters eagle-card">
   <label>渠道 <el-select v-model="filters.channelId" clearable placeholder="全部渠道" @change="filters.productId=null"><el-option v-for="c in channels" :key="c.id" :label="c.name" :value="c.id"/></el-select></label>
   <label>品类 <el-select v-model="filters.categoryId" clearable placeholder="全部品类" @change="filters.productId=null"><el-option v-for="c in categories" :key="c.id" :label="c.name" :value="c.id"/></el-select></label>
   <label>商品 <el-select v-model="filters.productId" clearable filterable placeholder="全部商品"><el-option v-for="p in productOptions" :key="p.id" :label="p.sku+' · '+p.title" :value="p.id"/></el-select></label>
   <label>采集时间 <el-date-picker v-model="range" type="daterange" value-format="YYYY-MM-DD" range-separator="至" start-placeholder="开始日期" end-placeholder="结束日期"/></label>
   <el-button type="primary" :loading="catalogLoading" @click="query">查询</el-button><el-button @click="reset">重置</el-button>
  </div>
  <ChartPanel title="采集批次">
   <template #extra><el-input v-model="batchKeyword" placeholder="搜索批次 / 任务编号" clearable style="width:280px" @change="query"/></template>
   <el-table ref="batchTable" :data="catalog" highlight-current-row row-key="batchNo" v-loading="catalogLoading" @row-click="selectBatch">
    <el-table-column prop="batchNo" label="批次编号" min-width="240" show-overflow-tooltip/><el-table-column prop="taskNo" label="所属任务" min-width="190" show-overflow-tooltip/>
    <el-table-column label="商品 / 品类" min-width="160"><template #default="{row}"><b>{{row.sku||'未知商品'}}</b><div class="muted">{{row.category||'未记录品类'}}</div></template></el-table-column>
    <el-table-column prop="channel" label="渠道" width="90"/><el-table-column label="采集时间" width="170"><template #default="{row}">{{time(row.capturedAt)}}</template></el-table-column>
    <el-table-column label="处理状态" width="110"><template #default="{row}"><el-tag :type="type(row.status)">{{batchStatus(row.status)}}</el-tag></template></el-table-column>
    <el-table-column label="原文数" width="100" align="right"><template #default="{row}">{{row.retainedRawCount>0?number(row.retainedRawCount):'未留存'}}</template></el-table-column>
    <el-table-column label="已入库" width="90" align="right"><template #default="{row}">{{number(row.storedCount)}}</template></el-table-column>
    <el-table-column label="操作" width="100"><template #default="{row}"><el-button link type="primary" @click.stop="selectBatch(row)">查看数据</el-button></template></el-table-column>
   </el-table>
   <div class="table-foot"><span class="muted">点击批次，下方仅展示该批次记录；历史缺失原文不补造。</span><el-pagination v-model:current-page="batchPage" :total="batchTotal" :page-size="5" layout="total,prev,pager,next" @current-change="loadCatalog"/></div>
  </ChartPanel>
  <ChartPanel v-if="selected" :title="'批次数据 · '+selected.batchNo">
   <template #extra><el-button link type="primary" @click="$router.push('/collect')">前往采集任务 ↗</el-button></template>
   <p class="context">{{selected.sku}} / {{selected.category||'未知品类'}} / {{selected.channel}} · 采集时间 {{time(selected.capturedAt)}} · 所属任务 {{selected.taskNo}}</p>
   <div class="view-tools">
    <el-radio-group v-model="view" @change="switchView"><el-radio-button value="cleaned" label="cleaned">清洗入库数据</el-radio-button><el-radio-button value="raw" label="raw">采集原文 {{number(selected.retainedRawCount)}}</el-radio-button></el-radio-group>
    <el-select v-if="view==='raw'" v-model="status" clearable placeholder="全部处理状态" style="width:170px" @change="page=1;loadRecords()"><el-option v-for="s in statuses" :key="s.value" :value="s.value" :label="s.label"/></el-select>
    <el-input v-model="keyword" clearable placeholder="搜索本批内容 / 来源ID" style="width:280px;margin-left:auto" @change="page=1;loadRecords()"/>
   </div>
   <p class="muted">{{view==='cleaned'?'当前仅显示本批清洗成功并已入库的数据。':'当前显示本批实际保留的采集原文，包含重复与异常；原文不被清洗结果覆盖。'}}</p>
   <el-alert v-if="view==='raw' && Number(selected.retainedRawCount)===0" title="该历史批次未留存采集原文，无法还原清洗前内容；后续新批次将独立留存原文。" type="info" :closable="false"/>
   <el-table :data="rows" v-loading="recordsLoading" @row-click="detail=$event">
    <el-table-column prop="sourceId" label="来源ID" min-width="160" show-overflow-tooltip/>
    <el-table-column :label="view==='raw'?'采集原文':'清洗后内容'" min-width="400"><template #default="{row}"><div class="content" :title="row.content">{{row.content??'（空原文）'}}</div></template></el-table-column>
    <el-table-column label="发表时间" width="175"><template #default="{row}">{{time(row.publishTime)}}</template></el-table-column>
    <el-table-column :label="view==='raw'?'采集时间':'清洗完成时间'" width="175"><template #default="{row}">{{time(view==='raw'?row.capturedAt:row.cleanedAt)}}</template></el-table-column>
    <el-table-column v-if="view==='raw'" label="处理状态" width="120"><template #default="{row}"><el-tag :type="type(row.status)">{{recordStatus(row.status)}}</el-tag></template></el-table-column>
    <el-table-column label="操作" width="80"><template #default="{row}"><el-button link type="primary" @click.stop="detail=row">详情</el-button></template></el-table-column>
   </el-table>
   <el-pagination v-model:current-page="page" :total="total" :page-size="20" layout="total,prev,pager,next" @current-change="loadRecords"/>
  </ChartPanel>
  <el-empty v-else-if="!catalogLoading" description="当前筛选下暂无采集批次"/>
  <div class="tip">切换“采集原文”可整表查看本批记录，并按处理状态筛选；分析仅使用成功入库的清洗结果。</div>
  <el-drawer :model-value="!!detail" title="数据记录详情" size="580px" @close="detail=null"><template v-if="detail"><p>来源ID：{{detail.sourceId||'缺失'}}</p><p>批次：{{selected?.batchNo}}</p><el-tag :type="type(detail.status)">{{recordStatus(detail.status)}}</el-tag><h4>采集原文 · 保留不覆盖</h4><pre>{{detail.rawAvailable?(detail.rawContent??'（空原文）'):'历史记录未留存原文，无法还原'}}</pre><h4>清洗结果</h4><pre>{{detail.cleanedContent??'无清洗结果'}}</pre><p v-if="detail.reason">处理原因：{{detail.reason}}</p><p v-if="detail.duplicateSourceId">重复来源ID：{{detail.duplicateSourceId}}</p><p>清洗版本：{{detail.cleaningVersion||'—'}}</p><p>采集时间：{{time(detail.capturedAt)}}</p><p>清洗完成：{{time(detail.cleanedAt)}}</p></template></el-drawer>
 </div>
</template>
<script setup>
import {ref,reactive,computed,onMounted,nextTick} from 'vue'
import ChartPanel from '@/components/ChartPanel.vue'
import {pipelineApi,dimensionApi} from '@/api'
const filters=reactive({}),applied=ref({}),range=ref(null),channels=ref([]),categories=ref([]),products=ref([]),catalog=ref([]),batchKeyword=ref(''),batchPage=ref(1),batchTotal=ref(0),selected=ref(null),batchTable=ref(null),catalogLoading=ref(false),recordsLoading=ref(false),view=ref('cleaned'),status=ref(''),keyword=ref(''),page=ref(1),rows=ref([]),total=ref(0),detail=ref(null)
let catalogSeq=0,recordSeq=0
const statuses=[{value:'STORED',label:'已入库'},{value:'DUPLICATE',label:'重复剔除'},{value:'INVALID',label:'校验不通过'},{value:'CLEAN_FAILED',label:'清洗失败'},{value:'WRITE_FAILED',label:'入库失败'},{value:'PROCESSING',label:'处理中'}]
const recordStatus=s=>statuses.find(x=>x.value===s)?.label||s
const batchStatus=s=>({SUCCESS:'已完成',PARTIAL:'部分成功',RUNNING:'处理中',FAILED:'执行失败'}[s]||s)
const type=s=>({SUCCESS:'success',STORED:'success',PARTIAL:'warning',DUPLICATE:'info',RUNNING:'primary',PROCESSING:'primary',INVALID:'danger',CLEAN_FAILED:'danger',WRITE_FAILED:'danger',FAILED:'danger'}[s]||'info')
const number=n=>n==null?'—':Number(n).toLocaleString('zh-CN')
const time=v=>v?String(v).replace('T',' ').slice(0,19):'—'
const productOptions=computed(()=>{const ids=new Set([filters.categoryId]);let changed=true;while(changed){changed=false;for(const c of categories.value)if(ids.has(c.parentId)&&!ids.has(c.id)){ids.add(c.id);changed=true}}return products.value.filter(p=>(!filters.channelId||String(p.channelId)===String(filters.channelId))&&(!filters.categoryId||ids.has(p.categoryId)))})
function query(){applied.value={...filters,startDate:range.value?.[0],endDate:range.value?.[1],keyword:batchKeyword.value};batchPage.value=1;loadCatalog()}
function reset(){Object.keys(filters).forEach(k=>delete filters[k]);range.value=null;batchKeyword.value='';query()}
async function loadCatalog(){const seq=++catalogSeq;catalogLoading.value=true;recordSeq++;rows.value=[];total.value=0;selected.value=null;detail.value=null;try{const d=await pipelineApi.catalog({...applied.value,page:batchPage.value,size:5});if(seq!==catalogSeq)return;catalog.value=d.records;batchTotal.value=Number(d.total);await selectBatch(catalog.value[0]||null)}finally{if(seq===catalogSeq)catalogLoading.value=false}}
async function selectBatch(row){recordSeq++;selected.value=row;detail.value=null;keyword.value='';status.value='';page.value=1;rows.value=[];total.value=0;await nextTick();batchTable.value?.setCurrentRow(row);if(row)await loadRecords()}
function switchView(){page.value=1;detail.value=null;loadRecords()}
async function loadRecords(){if(!selected.value)return;const seq=++recordSeq;recordsLoading.value=true;try{const d=await pipelineApi.records({batchNo:selected.value.batchNo,view:view.value,status:view.value==='raw'?status.value:undefined,keyword:keyword.value,page:page.value});if(seq!==recordSeq)return;rows.value=d.records;total.value=Number(d.total)}finally{if(seq===recordSeq)recordsLoading.value=false}}
onMounted(async()=>{const [c,p,ch]=await Promise.all([dimensionApi.categories(),dimensionApi.products(),dimensionApi.channels()]);categories.value=c;products.value=p;channels.value=ch;await loadCatalog()})
</script>
<style scoped>
.filters{display:flex;gap:14px;align-items:center;flex-wrap:wrap;padding:20px;margin-bottom:16px}.filters label{display:flex;align-items:center;gap:8px;font-size:13px}.filters :deep(.el-select){width:150px}.filters label:nth-child(3) :deep(.el-select){width:205px}.filters :deep(.el-date-editor){width:250px}.table-foot{display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap;margin-top:12px}.muted{font-size:12px;color:#8490a2;line-height:1.8}.context{font-size:13px;color:#68778d;margin:0 0 18px}.view-tools{display:flex;align-items:center;gap:16px;flex-wrap:wrap}.content{white-space:pre-wrap;overflow:hidden;display:-webkit-box;-webkit-line-clamp:2;-webkit-box-orient:vertical}.tip{padding:14px 18px;background:#edf4ff;color:#52709a;font-size:12px;border-radius:8px}pre{white-space:pre-wrap;word-break:break-word;background:#f5f7fa;padding:16px;line-height:1.9} :deep(.eagle-card){margin-bottom:16px}
</style>
