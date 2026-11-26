<template>
 <div>
  <el-alert title="本地模拟采集 · 阶段数量来自实际执行记录；调度配置尚未接入自动执行。" type="info" :closable="false"/>
  <el-tabs v-model="tab"><el-tab-pane label="任务与批次" name="tasks"/><el-tab-pane label="调度配置" name="schedule"/></el-tabs>
  <Schedule v-if="tab==='schedule'"/>
  <div v-else>
   <ChartPanel :title="showAll?'全部采集任务':'最近采集任务'">
    <template #extra><div class="tools"><el-button link @click="toggleAll">{{showAll?'返回最近10条':'查看全部任务'}}</el-button><el-button @click="load()" :loading="loading">刷新</el-button><el-button type="primary" @click="createOpen=true">＋ 新建任务</el-button></div></template>
    <el-table ref="taskTable" :data="tasks" row-key="id" highlight-current-row v-loading="loading" @row-click="selectTask">
     <el-table-column prop="taskNo" label="任务编号" min-width="200"/>
     <el-table-column prop="productTitle" label="商品" min-width="150" show-overflow-tooltip/>
     <el-table-column prop="platform" label="渠道" width="85"/>
     <el-table-column label="最近执行时间" width="165"><template #default="{row}">{{time(latest(row)?.startedAt || row.startedAt)}}</template></el-table-column>
     <el-table-column label="状态" width="100"><template #default="{row}"><el-tag :type="statusType(row.status)">{{statusName(row.status)}}</el-tag></template></el-table-column>
     <el-table-column label="采集量" width="90" align="right"><template #default="{row}">{{number(taskCounts(row,latest(row)).read)}}</template></el-table-column>
     <el-table-column label="入库量" width="90" align="right"><template #default="{row}">{{number(taskCounts(row,latest(row)).stored)}}</template></el-table-column>
     <el-table-column label="操作" width="130"><template #default="{row}"><el-button link type="primary" @click.stop="selectTask(row)">查看</el-button><el-button v-if="row.status==='PENDING'" link type="primary" :loading="busy" @click.stop="execute(row)">执行</el-button></template></el-table-column>
    </el-table>
    <p class="note">{{showAll?'全部任务分页展示':'最近10条任务（按创建时间倒序）'}} · 点击任务联动下方漏斗与执行记录；无批次的历史任务不推算阶段数量。</p>
    <el-pagination v-if="showAll" v-model:current-page="taskPage" :total="taskTotal" :page-size="10" layout="total,prev,pager,next" @current-change="load()"/>
   </ChartPanel>
   <template v-if="selectedTask">
    <div class="scope"><b>当前任务 {{selectedTask.taskNo}} / {{selectedTask.productTitle}} / {{selectedTask.platform}}</b><el-select v-model="batchId" placeholder="暂无执行批次" :disabled="!batches.length" style="width:330px" @change="chooseBatch"><el-option v-for="(b,i) in batches" :key="b.id" :label="(i===0?'最近一次执行 · ':'历史执行 · ')+b.batchNo" :value="b.id"/></el-select><span class="note">所选任务单次执行数据，非累计</span></div>
    <div v-if="batch" class="detail-grid">
     <ChartPanel :key="batch.id" title="本次执行 · 数据处理漏斗" :option="funnel"><template #extra><span class="rate">总体入库率 <b>{{yieldRate}}</b></span></template><p class="note">分母：本批读入量 · 未完成阶段不补零 · 来源：{{batch.sourceType}}</p></ChartPanel>
     <ChartPanel title="阶段减少原因">
      <div class="reason" v-for="r in reasons" :key="r.label"><span>{{r.label}}<small v-if="r.note">{{r.note}}</small></span><b>{{number(r.value)}} 条</b></div>
      <p class="note" v-if="batch.validatedCount==null">部分阶段未完成，未知计数不推算。</p>
      <p class="note">开始：{{time(batch.startedAt)}} · 耗时：{{duration(batch)}}</p>
      <el-alert v-if="batch.status==='FAILED'||batch.status==='PARTIAL'" title="本批存在异常，请查看失败明细后处理" type="warning" :closable="false"/>
      <div class="tools foot"><el-button link type="primary" @click="failureOpen=true">查看{{batch.failureDetails?'失败明细':'执行说明'}}</el-button><el-button v-if="batch.status==='FAILED'" link @click="$router.push('/warning')">查看数据任务预警</el-button></div>
     </ChartPanel>
    </div>
    <ChartPanel v-else title="本次执行 · 数据处理漏斗"><el-empty :description="selectedTask.status==='PENDING'?'该任务尚未执行，执行后展示五段漏斗':'该任务没有阶段记录，不生成推算漏斗'"/></ChartPanel>
    <ChartPanel title="该任务执行记录">
     <el-table :data="batches" row-key="id" :row-class-name="({row})=>String(row.id)===String(batchId)?'selected-batch':''" @row-click="row=>chooseBatch(row.id)">
      <el-table-column prop="batchNo" label="批次" min-width="260"/><el-table-column label="开始时间" width="180"><template #default="{row}">{{time(row.startedAt)}}</template></el-table-column><el-table-column label="耗时" width="130"><template #default="{row}">{{duration(row)}}</template></el-table-column><el-table-column label="状态" width="120"><template #default="{row}"><el-tag :type="statusType(row.status)">{{statusName(row.status)}}</el-tag></template></el-table-column><el-table-column label="入库量" align="right"><template #default="{row}">{{number(row.storedCount)}}</template></el-table-column><el-table-column width="110"><template #default="{row}"><el-button link type="primary" @click.stop="chooseBatch(row.id)">{{String(row.id)===String(batchId)?'当前选中':'查看漏斗'}}</el-button></template></el-table-column>
     </el-table>
    </ChartPanel>
   </template>
   <el-empty v-else-if="!loading" description="暂无采集任务，请新建任务"/>
  </div>
  <el-dialog v-model="createOpen" title="新建模拟采集任务" width="480px"><p class="note">当前仅支持本地模拟评论采集，不连接真实电商平台。</p><el-select v-model="productId" filterable placeholder="选择商品" style="width:100%"><el-option v-for="p in products" :key="p.id" :value="p.id" :label="p.sku+' · '+p.title"/></el-select><template #footer><el-button @click="createOpen=false">取消</el-button><el-button type="primary" :loading="busy" @click="submit">创建任务</el-button></template></el-dialog>
  <el-drawer v-model="failureOpen" title="本批执行说明与失败明细" size="520px"><template v-if="batch"><p>{{selectedTask?.taskNo}}</p><p>{{batch.batchNo}}</p><el-tag :type="statusType(batch.status)">{{statusName(batch.status)}}</el-tag><pre class="failure">{{batch.failureDetails||'本批无失败记录。重复剔除属于正常处理，不计失败。'}}</pre><p>开始：{{time(batch.startedAt)}}</p><p>结束：{{time(batch.finishedAt)}}</p></template></el-drawer>
 </div>
</template>
<script setup>
import {ref,computed,onMounted,nextTick} from 'vue'
import {ElMessage} from 'element-plus'
import ChartPanel from '@/components/ChartPanel.vue'
import Schedule from './Schedule.vue'
import {collectApi,pipelineApi,dimensionApi} from '@/api'
import {taskBatches,taskCounts,duration} from '@/utils/collection.mjs'
import {useRoute} from 'vue-router'
const tab=ref(useRoute().query.tab==='schedule'?'schedule':'tasks'),products=ref([]),productId=ref(null),tasks=ref([]),taskTotal=ref(0),taskPage=ref(1),allBatches=ref([]),batchId=ref(null),selectedTask=ref(null),busy=ref(false),loading=ref(false),showAll=ref(false),createOpen=ref(false),failureOpen=ref(false),taskTable=ref(null)
const batches=computed(()=>taskBatches(allBatches.value,selectedTask.value?.id)),batch=computed(()=>batches.value.find(b=>String(b.id)===String(batchId.value))||null)
const latest=row=>taskBatches(allBatches.value,row.id)[0]
const number=n=>n==null?'—':Number(n).toLocaleString('zh-CN')
const time=v=>v?String(v).replace('T',' ').slice(0,19):'—'
const statusName=s=>({PENDING:'待执行',RUNNING:'执行中',SUCCESS:'完成',PARTIAL:'部分成功',FAILED:'失败'}[s]||s)
const statusType=s=>({PENDING:'info',RUNNING:'primary',SUCCESS:'success',PARTIAL:'warning',FAILED:'danger'}[s]||'info')
async function load(preferredId){loading.value=true;try{const [d,b]=await Promise.all([collectApi.tasks({page:taskPage.value,size:10}),pipelineApi.batches({})]);tasks.value=d.content||[];taskTotal.value=Number(d.totalElements||0);allBatches.value=b;const id=preferredId??selectedTask.value?.id;selectTask(tasks.value.find(t=>String(t.id)===String(id))||tasks.value[0]||null)}finally{loading.value=false}}
function selectTask(row){selectedTask.value=row;batchId.value=row?latest(row)?.id||null:null;failureOpen.value=false;nextTick(()=>taskTable.value?.setCurrentRow(row))}
function chooseBatch(id){batchId.value=id;failureOpen.value=false}
function toggleAll(){showAll.value=!showAll.value;taskPage.value=1;selectedTask.value=null;load()}
async function submit(){if(!productId.value)return ElMessage.warning('请选择商品');busy.value=true;try{const p=products.value.find(p=>p.id===productId.value);const t=await collectApi.submit({productId:p.id,productTitle:p.title,platform:p.channelName||p.channel,taskType:'COMMENT'});createOpen.value=false;taskPage.value=1;await load(t.id);ElMessage.success('模拟任务已创建，点击执行开始采集')}finally{busy.value=false}}
async function execute(row){busy.value=true;try{selectTask(row);await collectApi.execute(row.id);await load(row.id)}finally{busy.value=false}}
const yieldRate=computed(()=>batch.value?.readCount>0&&batch.value?.storedCount!=null?(batch.value.storedCount/batch.value.readCount*100).toFixed(1)+'%':'—')
const reasons=computed(()=>{const b=batch.value||{};return[{label:'校验不通过',value:b.invalidCount},{label:'重复剔除',note:'正常去重，不计失败',value:b.duplicateCount},{label:'清洗失败',value:b.cleanFailedCount},{label:'写入失败',value:b.writeFailedCount}]})
const funnel=computed(()=>{if(!batch.value)return null;const b=batch.value;return{color:['#2968ed','#21a6db','#39c3d3','#30c4ad','#2dbd80'],tooltip:{trigger:'item',formatter:'{b}：{c} 条'},series:[{type:'funnel',sort:'none',left:'8%',width:'84%',top:12,bottom:12,min:0,max:Math.max(b.readCount||1,1),minSize:'12%',maxSize:'100%',gap:3,label:{position:'inside',color:'#fff',fontSize:14,formatter:p=>`${p.name}  ${number(p.value)}`},data:[['读入',b.readCount],['校验通过',b.validatedCount],['去重保留',b.deduplicatedCount],['清洗成功',b.cleanedCount],['成功入库',b.storedCount]].filter(s=>s[1]!=null).map(([name,value])=>({name,value}))}]}})
onMounted(async()=>{await load();products.value=await dimensionApi.products()})
</script>
<style scoped>
.tools{display:flex;gap:10px;align-items:center;flex-wrap:wrap}.note{color:#7b8494;font-size:12px;line-height:1.7}.scope{display:flex;align-items:center;gap:18px;flex-wrap:wrap;padding:16px 18px;background:white;border:1px solid #e6ebf2;border-radius:10px;margin-bottom:14px}.scope b{flex:1;font-size:14px}.detail-grid{display:grid;grid-template-columns:minmax(0,1.65fr) minmax(300px,1fr);gap:14px}.reason{display:flex;justify-content:space-between;align-items:center;padding:16px 0;border-bottom:1px solid #edf0f5;font-size:14px}.reason small{display:block;font-size:12px;color:#8792a3;margin-top:5px}.reason b{color:#455b76}.rate{font-size:12px;color:#7b8494}.rate b{color:#2768ed;font-size:19px;margin-left:8px}.foot{margin-top:16px}.failure{white-space:pre-wrap;word-break:break-all;padding:16px;background:#faf6ef;line-height:1.8} :deep(.eagle-card){margin-bottom:14px}:deep(.selected-batch td){background:#edf4ff!important} @media(max-width:1100px){.detail-grid{grid-template-columns:1fr}}
</style>
