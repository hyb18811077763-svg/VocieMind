<template>
  <div>
    <el-tabs v-model="tab" class="mt" @tab-change="onTabChange">
      <el-tab-pane label="手动采集" name="manual">
        <ChartPanel
          title="提交采集范围"
          title-tip="按平台 + 商品 + 采集类型 + 日期范围提交：已成功、已排队、执行中、待补偿的日期会跳过并逐条给原因；失败任务可在「失败任务补偿」里按原范围重跑。"
        >
          <el-form :model="form" label-width="96px" :disabled="submitting">
            <div class="grid">
              <el-form-item label="平台">
                <el-select v-model="form.platform" placeholder="选择平台" style="width: 100%">
                  <el-option v-for="p in platforms" :key="p" :label="p" :value="p" />
                </el-select>
              </el-form-item>
              <el-form-item label="商品">
                <el-select v-model="form.productIds" multiple collapse-tags collapse-tags-tooltip filterable placeholder="可多选商品" style="width: 100%">
                  <template #header>
                    <el-button link type="primary" @click="selectAllProducts">全选当前平台（{{ availableProducts.length }} 个）</el-button>
                    <el-button link @click="form.productIds = []">清空</el-button>
                  </template>
                  <el-option v-for="p in availableProducts" :key="p.id" :label="`${p.sku || p.externalSkuId || p.id} · ${p.title}`" :value="p.id" />
                </el-select>
              </el-form-item>
              <el-form-item label="采集类型">
                <el-select v-model="form.taskTypes" multiple collapse-tags collapse-tags-tooltip placeholder="可同时选择两种类型" style="width: 100%">
                  <template #header>
                    <el-button link type="primary" @click="form.taskTypes = ['PRODUCT', 'COMMENT']">全选两种类型</el-button>
                    <el-button link @click="form.taskTypes = []">清空</el-button>
                  </template>
                  <el-option label="商品详情（PRODUCT）" value="PRODUCT" />
                  <el-option label="商品评论（COMMENT）" value="COMMENT" />
                </el-select>
              </el-form-item>
              <el-form-item label="数据源">
                <el-select v-model="form.source" style="width: 100%">
                  <el-option v-for="s in sources" :key="s" :label="s" :value="s" />
                </el-select>
              </el-form-item>
              <el-form-item label="日期范围">
                <el-date-picker v-model="form.dates" type="daterange" value-format="YYYY-MM-DD"
                  start-placeholder="开始日期" end-placeholder="结束日期" style="width: 100%" />
              </el-form-item>
              <el-form-item label="单日上限">
                <el-input-number v-model="form.maxItems" :min="1" :max="200" style="width: 100%" />
              </el-form-item>
            </div>
            <el-form-item label="备注">
              <el-input v-model="form.remark" maxlength="60" show-word-limit placeholder="例如：23 日补采" />
            </el-form-item>
            <el-form-item>
              <el-button type="primary" :loading="submitting" @click="submitPlan">提交采集</el-button>
              <el-button :disabled="submitting" @click="refreshBasics">刷新商品与平台</el-button>
              <span class="note">{{ selectionSummary }}。每批最多20个任务，逐批提交；已覆盖范围自动跳过。</span>
              <span v-if="submissionProgress" class="note">{{ submissionProgress }}</span>
            </el-form-item>
          </el-form>
        </ChartPanel>

        <ChartPanel title="提交回执" v-if="receipt">
          <el-alert v-if="receipt.error" :title="receipt.error" type="error" :closable="false" />
          <el-table v-if="receipt.batches?.length" :data="receipt.batches" size="small" class="mt">
            <el-table-column prop="batchId" label="批次ID" width="100" />
            <el-table-column prop="batchNo" label="批次号" min-width="220" />
            <el-table-column prop="message" label="提交结果" min-width="200" />
          </el-table>
          <el-descriptions :column="2" border>
            <el-descriptions-item label="结果">{{ receipt.message }}</el-descriptions-item>
            <el-descriptions-item label="批次">
              <span v-if="receipt.batches?.some(item => item.batchId)">已创建 {{ receipt.batches.filter(item => item.batchId).length }} 个批次（见上表）</span>
              <span v-else class="note">无新增任务，未创建批次</span>
            </el-descriptions-item>
          </el-descriptions>
          <el-table :data="receipt.created" size="small" class="mt" v-if="receipt.created?.length">
            <el-table-column prop="bizDate" label="业务日" width="120" />
            <el-table-column prop="taskId" label="任务 ID" width="100" />
            <el-table-column prop="scopeKey" label="范围键" min-width="200" />
          </el-table>
          <el-table :data="receipt.skipped" size="small" class="mt" v-if="receipt.skipped?.length">
            <el-table-column prop="bizDate" label="跳过日期" width="120" />
            <el-table-column prop="scopeKey" label="范围键" min-width="200" />
            <el-table-column prop="reason" label="原因" min-width="240" />
          </el-table>
        </ChartPanel>

        <ChartPanel title="批次进度">
          <template #extra>
            <div class="tools">
              <el-button size="small" @click="loadBatches" :loading="loadingBatches">刷新</el-button>
            </div>
          </template>
          <el-table :data="batches" v-loading="loadingBatches" size="small" row-key="id" @row-click="openBatch">
            <el-table-column prop="id" label="批次" width="80" />
            <el-table-column prop="batchNo" label="批次号" min-width="200" />
            <el-table-column label="触发方式" width="104">
              <template #default="{ row }">
                <el-tag size="small" :type="row.triggerType === 'SCHEDULE' ? 'info' : 'primary'">
                  {{ triggerTypeLabel(row.triggerType) }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column label="状态" width="110">
              <template #default="{ row }">
                <el-tag :type="batchTagType(row.status)" size="small">{{ statusName(row.status) }}</el-tag>
              </template>
            </el-table-column>
            <el-table-column label="任务（成功/失败/总数）" width="180">
              <template #default="{ row }">
                <b class="ok">{{ row.successTasks }}</b> /
                <span class="bad">{{ row.failedTasks }}</span> /
                <span>{{ row.totalTasks }}</span>
              </template>
            </el-table-column>
            <el-table-column label="创建时间" width="170">
              <template #default="{ row }">{{ time(row.createdAt) }}</template>
            </el-table-column>
            <el-table-column label="结束时间" width="170">
              <template #default="{ row }">{{ time(row.finishedAt) }}</template>
            </el-table-column>
          </el-table>
        </ChartPanel>

        <ChartPanel title="连续采集水位">
          <template #extra>
            <el-button size="small" @click="loadWatermarks" :loading="loadingWatermarks">刷新</el-button>
          </template>
          <el-table :data="watermarks" v-loading="loadingWatermarks" size="small">
            <el-table-column prop="scopeKey" label="范围键" min-width="200" />
            <el-table-column label="类型" width="100">
              <template #default="{ row }">{{ taskTypeLabel(row.taskType) }}</template>
            </el-table-column>
            <el-table-column prop="watermarkDate" label="水位（最后连续完整日）" width="200" />
            <el-table-column label="更新时间" width="170">
              <template #default="{ row }">{{ time(row.updatedAt) }}</template>
            </el-table-column>
          </el-table>
          <p class="note">水位只认「归档核验通过」的连续日期；中间断一天就停住前一天，缺口补齐后自动一次跳到最新连续日。</p>
        </ChartPanel>
      </el-tab-pane>

      <el-tab-pane label="失败任务补偿" name="compensation">
        <ChartPanel title="待补偿任务">
          <template #extra>
            <el-button size="small" @click="loadPending" :loading="loadingPending">刷新</el-button>
          </template>
          <el-alert v-if="unavailable" type="warning" :closable="false"
            title="补偿接口不可用：请确认后端已开启 V3 采集（eagle.collect.v3.enabled=true）。" />
          <el-table :data="pending" v-loading="loadingPending" size="small" row-key="taskId">
            <el-table-column type="expand">
              <template #default="{ row }">
                <div class="history">
                  <div class="history__title">失败与补偿历史</div>
                  <el-empty v-if="!row.history?.length" description="无历史记录" :image-size="48" />
                  <el-timeline v-else>
                    <el-timeline-item v-for="(h, i) in row.history" :key="i" :timestamp="time(h.createdAt)" placement="top">
                      <b>{{ h.kind }}</b> · {{ h.actor || 'system' }}
                      <div class="note">{{ h.detail }}</div>
                    </el-timeline-item>
                  </el-timeline>
                  <!-- 技术详情放在历史之后：默认收起，只给排查用，不抢占「给人看的失败原因」 -->
                  <div class="tech" v-if="row.errorCode || row.errorMessage">
                    <div class="tech__title">技术详情</div>
                    <div class="note">原始错误码：<code>{{ row.errorCode || '—' }}</code></div>
                    <div class="note">完整说明：{{ sanitizeErrorDetail(row.errorMessage, 300) || '—' }}</div>
                    <div class="note">执行版本 / 尝试次数：{{ row.executionVersion }} / {{ row.attempt }}</div>
                  </div>
                </div>
              </template>
            </el-table-column>
            <el-table-column prop="taskId" label="任务" width="80" />
            <el-table-column prop="taskNo" label="任务号" min-width="160" />
            <!-- 补偿接口目前不带范围/业务日；整列全空时宁可不显示，也不留两列空白让人以为数据丢了 -->
            <el-table-column v-if="pending.some((p) => p.scopeKey)" prop="scopeKey" label="范围" min-width="150" />
            <el-table-column v-if="pending.some((p) => p.bizDate)" prop="bizDate" label="业务日" width="104" />
            <el-table-column label="版本 / 重试" width="146">
              <template #default="{ row }">{{ attemptText(row.executionVersion, row.attempt) }}</template>
            </el-table-column>
            <el-table-column label="失败原因" min-width="230">
              <template #default="{ row }">
                <!-- 列表只给「是什么 + 一句说明」；原始码和脱敏后的完整说明收进展开的技术详情 -->
                <div class="bad">{{ failureTitle(row.errorCode) }}</div>
                <div class="note">{{ failureReason(row.errorCode).hint }}</div>
              </template>
            </el-table-column>
            <el-table-column label="失败时间" width="170">
              <template #default="{ row }">{{ time(row.finishedAt) }}</template>
            </el-table-column>
            <el-table-column label="操作" width="110">
              <template #default="{ row }">
                <el-button type="primary" size="small" :disabled="busyTask === row.taskId" @click="openCompensate(row)">
                  补偿
                </el-button>
              </template>
            </el-table-column>
          </el-table>
          <el-empty v-if="!loadingPending && !pending.length" description="暂无待补偿任务" />
        </ChartPanel>
      </el-tab-pane>

      <el-tab-pane label="Spark 治理" name="spark">
        <ChartPanel title="治理运行记录">
          <template #extra><el-button size="small" :loading="sparkLoading" @click="loadSpark">刷新</el-button></template>
          <el-alert v-if="sparkError" :title="sparkError" type="error" :closable="false" />
          <el-table v-else :data="sparkRuns" v-loading="sparkLoading" empty-text="暂无治理运行记录">
            <el-table-column prop="id" label="运行编号" />
            <el-table-column prop="status" label="状态" />
            <el-table-column prop="govVersion" label="治理版本" />
            <el-table-column prop="partitionRows" label="分区行数" />
            <el-table-column label="Hive 分区">
              <template #default="{ row }">{{ row.hivePartitionVerified ? '已核验' : '未核验' }}</template>
            </el-table-column>
            <el-table-column prop="startedAt" label="开始时间" />
            <el-table-column prop="finishedAt" label="结束时间" />
          </el-table>
        </ChartPanel>
      </el-tab-pane>

      <el-tab-pane label="定时采集" name="schedule">
        <ChartPanel title="调度状态">
          <template #extra>
            <el-button size="small" :loading="loadingPlans" @click="loadScheduleAll">刷新</el-button>
          </template>
          <el-alert :type="scheduleAlert.type" :closable="false" show-icon :title="scheduleAlert.title" />
          <el-descriptions :column="4" border size="small" class="mt">
            <el-descriptions-item label="采集层 V3">
              <el-tag size="small" :type="scheduleStatus.v3Enabled ? 'success' : 'danger'">
                {{ scheduleStatus.v3Enabled ? '已启用' : '未启用' }}
              </el-tag>
            </el-descriptions-item>
            <el-descriptions-item label="定时调度">
              <el-tag size="small" :type="scheduleStatus.schedulerEnabled ? 'success' : 'warning'">
                {{ scheduleStatus.schedulerEnabled ? '已开启' : '未开启' }}
              </el-tag>
            </el-descriptions-item>
            <el-descriptions-item label="扫描心跳">{{ scheduleStatus.running ? '运行中' : '未运行' }}</el-descriptions-item>
            <el-descriptions-item label="自动触发">{{ scheduleStatus.effective ? '生效' : '不生效' }}</el-descriptions-item>
            <el-descriptions-item label="调度器心跳">
              {{ scheduleStatus.lastTickAt ? time(scheduleStatus.lastTickAt) : '尚未扫描' }}
            </el-descriptions-item>
            <el-descriptions-item label="计划（启用 / 总数）">
              {{ scheduleStatus.enabledPlanCount || 0 }} / {{ scheduleStatus.planCount || 0 }}
            </el-descriptions-item>
            <el-descriptions-item label="扫描间隔">{{ intervalText }}</el-descriptions-item>
            <el-descriptions-item label="时区">{{ scheduleStatus.zone || 'Asia/Shanghai' }}</el-descriptions-item>
            <el-descriptions-item label="最近一次触发">{{ triggerSummary }}</el-descriptions-item>
          </el-descriptions>
          <!-- 调度器开关的具体配置项与两段口径说明收进提示；异常原因已在上面告警里给出 -->
          <div class="panel-hint">
            状态口径
            <InfoTip :text="`${scheduleStatus.reason || ''}「计划已启用」只代表愿意被调度，自动执行还要求采集层 V3 与定时调度都开启且有调度器心跳；「批次已提交」是提交回执，「归档成功」要等任务跑完并核验。`" />
          </div>
        </ChartPanel>

        <ChartPanel title="定时计划">
          <template #extra>
            <div class="tools">
              <el-button size="small" type="primary" @click="openPlan()">新增计划</el-button>
              <el-button size="small" :loading="loadingPlans" @click="loadScheduleAll">刷新</el-button>
            </div>
          </template>
          <el-table :data="plans" v-loading="loadingPlans" size="small" row-key="id">
            <el-table-column prop="name" label="名称" min-width="150" show-overflow-tooltip />
            <el-table-column prop="platform" label="平台" width="110" />
            <el-table-column label="商品范围" min-width="170" show-overflow-tooltip>
              <template #default="{ row }">{{ row.productScope || '—' }}</template>
            </el-table-column>
            <el-table-column label="采集类型" width="96">
              <!-- 以前用二选一兜底，未知类型会被错标成「商品评论」；统一走映射，未知值如实说不知道 -->
              <template #default="{ row }">{{ taskTypeLabel(row.taskType) }}</template>
            </el-table-column>
            <el-table-column label="执行频率" width="132">
              <template #default="{ row }">
                <!-- 默认只给中文频率；原始 Cron 收进悬停提示，避免把英文表达式当正文 -->
                <el-tooltip :content="row.cronExpr || '无 Cron 表达式'" placement="top">
                  <span>{{ frequencyLabel(row) }}</span>
                </el-tooltip>
              </template>
            </el-table-column>
            <el-table-column label="启停" width="74">
              <template #default="{ row }">
                <el-switch :model-value="row.enabled" :loading="busyPlanId === row.id"
                  @change="(v) => togglePlan(row, v)" />
              </template>
            </el-table-column>
            <el-table-column label="下次执行" width="176">
              <template #default="{ row }">
                <div>{{ row.enabled ? time(row.nextRunAt) : '已停用' }}</div>
                <div class="note" v-if="row.enabled && !scheduleStatus.effective">调度器未运行，不会自动触发</div>
              </template>
            </el-table-column>
            <el-table-column label="最近触发结果" width="252">
              <template #default="{ row }">
                <div class="trigger">
                  <el-tag size="small" :type="triggerTagType(row.lastTriggerStatus)">
                    {{ triggerName(row.lastTriggerStatus) }}
                  </el-tag>
                  <span class="note">{{ row.lastTriggerAt ? time(row.lastTriggerAt) : '' }}</span>
                  <el-button v-if="triggerBatchLink(row)" link type="primary" size="small"
                    :title="row.lastBatchNo || ''" @click="openBatchById(row.lastBatchId)">
                    {{ triggerBatchLink(row) }}
                  </el-button>
                </div>
                <div class="note" :class="{ bad: row.archiveStatus === 'FAILED' }">{{ archiveText(row) }}</div>
                <div class="note bad" v-if="row.platformSourceIssue">{{ row.platformSourceIssue }}</div>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="168" fixed="right">
              <template #default="{ row }">
                <el-tooltip :content="row.manualRunBlockedReason || '立即试跑一次（不顺延下次执行）'" placement="top">
                  <span class="btn-wrap">
                    <el-button link type="primary" size="small" :disabled="!!row.manualRunBlockedReason"
                      :loading="busyPlanId === row.id" @click="runPlan(row)">试跑</el-button>
                  </span>
                </el-tooltip>
                <el-button link type="primary" size="small" :disabled="busyPlanId === row.id"
                  @click="openPlan(row)">编辑</el-button>
                <el-button link type="danger" size="small" :disabled="busyPlanId === row.id"
                  @click="removePlan(row)">删除</el-button>
              </template>
            </el-table-column>
          </el-table>
          <el-empty v-if="!loadingPlans && !plans.length" description="还没有定时计划" />
        </ChartPanel>
      </el-tab-pane>

      <!-- 来源决定「抓哪里」：放最后，避免和日常补采操作抢注意力 -->
      <el-tab-pane label="采集来源" name="sources">
        <CollectSourcePanel />
      </el-tab-pane>
    </el-tabs>

    <el-dialog v-model="planDialog" :title="planForm.id ? '编辑定时计划' : '新增定时计划'" width="680px">
      <el-form :model="planForm" label-width="96px" :disabled="savingPlan">
        <el-form-item label="计划名称">
          <el-input v-model="planForm.name" maxlength="100" placeholder="例如：每日竞品评论采集" />
        </el-form-item>
        <el-form-item v-if="planForm.id && planForm.cronExpr" label="当前规则">
          <div class="note">
            现有调度规则：<code>{{ planForm.cronExpr }}</code>
            <span class="note">（保存后按上面的频率设置重新生成）</span>
          </div>
        </el-form-item>
        <el-form-item label="平台" required>
          <el-select v-model="planForm.platform" style="width: 100%" @change="planForm.productId = null">
            <el-option v-for="c in channelOptions" :key="c.id" :label="c.name" :value="c.name" />
          </el-select>
        </el-form-item>
        <el-form-item label="商品范围" required>
          <el-select v-model="planForm.categoryIds" multiple filterable placeholder="选择品类（含子品类）"
            style="width: 100%" @change="planForm.productId = null">
            <el-option v-for="c in categoryOptions" :key="c.id"
              :label="c.parentId ? `${c.name}（子品类）` : c.name" :value="c.id" />
          </el-select>
        </el-form-item>
        <el-form-item label="指定商品">
          <el-select v-model="planForm.productId" clearable filterable style="width: 100%"
            :disabled="!planForm.categoryIds.length" placeholder="不选则采集范围内全部商品">
            <el-option v-for="p in planProducts" :key="p.id" :label="`${p.sku || p.externalSkuId || p.id} · ${p.title}`"
              :value="p.id" />
          </el-select>
          <span class="note">固定采集商品评论；不选商品则按品类覆盖全部已维护商品。</span>
        </el-form-item>
        <el-form-item label="采集频率" required>
          <el-radio-group v-model="planForm.scheduleType">
            <el-radio label="HOURLY">每小时</el-radio>
            <el-radio label="DAILY">每天</el-radio>
            <el-radio label="WEEKLY">每周</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item v-if="planForm.scheduleType === 'WEEKLY'" label="星期">
          <el-select v-model="planForm.weekday" style="width: 160px">
            <el-option v-for="(w, i) in weekdays" :key="i" :label="w" :value="i + 1" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="planForm.scheduleType === 'HOURLY'" label="执行分钟">
          <el-select v-model="planMinute" style="width: 160px">
            <el-option v-for="m in 60" :key="m" :label="`每小时第 ${m - 1} 分`" :value="m - 1" />
          </el-select>
        </el-form-item>
        <el-form-item v-else label="执行时刻">
          <el-time-select v-model="planForm.runAt" start="00:00" step="00:15" end="23:45" style="width: 160px" />
          <span class="note">北京时间（Asia/Shanghai）</span>
        </el-form-item>
        <el-form-item label="启用">
          <el-switch v-model="planForm.enabled" />
          <span class="note">启用只代表愿意被调度；自动执行还需要调度器在运行。</span>
        </el-form-item>
        <el-collapse v-model="planAdvanced">
          <el-collapse-item title="高级设置（默认值可用）" name="advanced">
            <el-form-item label="单次条数">
              <el-input-number v-model="planForm.maxComments" :min="1" :max="200" :step="10" />
            </el-form-item>
            <el-form-item label="页数上限">
              <el-input-number v-model="planForm.maxPages" :min="1" :max="200" />
            </el-form-item>
            <el-form-item label="失败重试">
              <el-input-number v-model="planForm.retryTimes" :min="0" :max="10" />
            </el-form-item>
            <el-form-item label="备注">
              <el-input v-model="planForm.remark" type="textarea" :rows="2" maxlength="512" />
            </el-form-item>
          </el-collapse-item>
        </el-collapse>
      </el-form>
      <template #footer>
        <el-button @click="planDialog = false">取消</el-button>
        <el-button type="primary" :loading="savingPlan" @click="savePlan">保存</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="compensateVisible" title="确认补偿" width="520px">
      <el-descriptions v-if="target" :column="1" border size="small">
        <el-descriptions-item label="任务">{{ target.taskNo }}（#{{ target.taskId }}）</el-descriptions-item>
        <el-descriptions-item label="范围">{{ target.scopeKey }} · {{ target.bizDate }}</el-descriptions-item>
        <el-descriptions-item label="失败原因">
          {{ failureTitle(target.errorCode) }}
          <span class="note">（{{ sanitizeErrorDetail(target.errorMessage, 120) }}）</span>
        </el-descriptions-item>
        <el-descriptions-item label="当前版本">v{{ target.executionVersion }} → v{{ target.executionVersion + 1 }}</el-descriptions-item>
      </el-descriptions>
      <el-input v-model="reason" class="mt" maxlength="120" show-word-limit type="textarea" :rows="3"
        placeholder="填写补偿原因（必填，会写入审计）" />
      <el-alert v-if="conflict" type="error" :closable="false" class="mt"
        title="版本冲突：该任务已被别人补偿或状态已变化，请刷新后重试。" />
      <template #footer>
        <el-button @click="compensateVisible = false">取消</el-button>
        <el-button type="primary" :loading="compensating" :disabled="!reason.trim()" @click="submitCompensate">
          提交补偿
        </el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="batchVisible" :title="batch ? `批次 ${batch.batchNo}` : '批次详情'" width="1000px">
      <template v-if="batch">
        <el-descriptions :column="4" border size="small">
          <el-descriptions-item label="状态">{{ statusName(batch.status) }}</el-descriptions-item>
          <el-descriptions-item label="成功">{{ batch.successTasks }}</el-descriptions-item>
          <el-descriptions-item label="失败">{{ batch.failedTasks }}</el-descriptions-item>
          <el-descriptions-item label="待执行">{{ batch.pendingTasks }}</el-descriptions-item>
        </el-descriptions>
        <el-table :data="batch.tasks" size="small" class="mt">
          <el-table-column prop="id" label="任务" width="70" />
          <el-table-column label="类型" width="90">
            <template #default="{ row }">{{ taskTypeLabel(row.taskType) }}</template>
          </el-table-column>
          <el-table-column label="状态" width="130">
            <template #default="{ row }">
              <el-tag :type="taskTagType(row.status)" size="small">{{ statusName(row.status) }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="落地（评论/商品）" width="150">
            <template #default="{ row }">{{ row.archivedComments }} / {{ row.archivedProducts }}</template>
          </el-table-column>
          <el-table-column prop="attempt" label="重试" width="70" />
          <el-table-column label="失败原因" min-width="220">
            <template #default="{ row }">
              <div v-if="row.errorCode" class="bad">{{ failureTitle(row.errorCode) }}</div>
              <div v-if="row.errorMessage" class="note">{{ sanitizeErrorDetail(row.errorMessage) }}</div>
            </template>
          </el-table-column>
          <el-table-column prop="target" label="目标地址" min-width="240" show-overflow-tooltip />
        </el-table>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { onMounted, onBeforeUnmount, ref, computed, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import ChartPanel from '@/components/ChartPanel.vue'
import CollectSourcePanel from '@/components/CollectSourcePanel.vue'
import InfoTip from '@/components/InfoTip.vue'
import { collectApi, dimensionApi, scheduleApi, sparkApi } from '@/api'
import { formatDateTime } from '@/utils/display.mjs'
import { planSelections, platformProducts } from '@/utils/collectSelection.mjs'
import {
  triggerTypeLabel, failureReason, failureTitle, sanitizeErrorDetail, attemptText,
  frequencyLabel, archiveSummary, triggerBatchLink, taskTypeLabel
} from '@/utils/collectDisplay.mjs'

const tab = ref('manual')
const products = ref([])
const platforms = ref([])
const sources = ref([])
const sourceDefinitions = ref([])
const submissionProgress = ref('')
const form = ref({
  platform: '', productIds: [], taskTypes: ['COMMENT'], source: '',
  dates: [], maxItems: 20, remark: ''
})
const availableProducts = computed(() => platformProducts(products.value, form.value.platform))
const selectionSummary = computed(() => {
  try {
    const groups = planSelections(form.value, products.value)
    return `已选${form.value.productIds.length}个商品、${form.value.taskTypes.length}种类型，预计${groups.flat().length}个任务 / ${groups.length}批`
  } catch { return `已选${form.value.productIds.length}个商品、${form.value.taskTypes.length}种类型` }
})
function selectAllProducts() {
  form.value.productIds = availableProducts.value.map(product => product.id)
}
/** 平台变化后清理旧商品，并使用该平台实际生效的来源，防止误抓demo。 */
function alignSource() {
  const matching = sourceDefinitions.value.filter(source => String(source.platform || '').toUpperCase() === String(form.value.platform || '').toUpperCase() && source.enabled)
  sources.value = matching.map(source => source.code)
  if (!sources.value.includes(form.value.source)) form.value.source = sources.value[0] || ''
}
watch(() => form.value.platform, () => {
  form.value.productIds = []
  alignSource()
})
const submitting = ref(false)
const receipt = ref(null)
const batches = ref([])
const loadingBatches = ref(false)
const watermarks = ref([])
const loadingWatermarks = ref(false)
const batch = ref(null)
const batchVisible = ref(false)
const pending = ref([])
const loadingPending = ref(false)
const unavailable = ref(false)
const compensateVisible = ref(false)
const target = ref(null)
const reason = ref('')
const compensating = ref(false)
const conflict = ref(false)
const busyTask = ref(null)
let poller = null

// ---------------------------------------------------------------- 定时采集
const plans = ref([])
const loadingPlans = ref(false)
const busyPlanId = ref(null)
const scheduleStatus = ref({
  zone: 'Asia/Shanghai', v3Enabled: false, schedulerEnabled: false,
  effective: false, running: false, planCount: 0, enabledPlanCount: 0,
  intervalMs: 60000, reason: ''
})
const planDialog = ref(false)
const savingPlan = ref(false)
const planAdvanced = ref([])
const channelOptions = ref([])
const categoryOptions = ref([])
const weekdays = ['周一', '周二', '周三', '周四', '周五', '周六', '周日']
const planForm = ref(emptyPlan())

function emptyPlan() {
  return {
    id: null, name: '', platform: '', categoryIds: [], productId: null,
    scheduleType: 'DAILY', runAt: '03:00', weekday: 1,
    maxPages: 10, maxComments: 200, retryTimes: 3,
    useProxy: true, alertOnFail: true, enabled: true, remark: ''
  }
}

const activeBatchId = computed(() => (batchVisible.value && batch.value ? batch.value.id : null))

/** 左闭右开：界面选到 25 日，后端要 26 日。 */
function nextDay(iso) {
  const d = new Date(`${iso}T00:00:00`)
  d.setDate(d.getDate() + 1)
  const m = String(d.getMonth() + 1).padStart(2, '0')
  const day = String(d.getDate()).padStart(2, '0')
  return `${d.getFullYear()}-${m}-${day}`
}

async function refreshBasics() {
  await loadBasics()
  await loadSourceOptions()
}

async function loadBasics() {
  try {
    // ① 商品只有 channelId；平台名称从渠道维表读取，不能依赖不存在的 channelName。
    const [list, channels] = await Promise.all([
      dimensionApi.products(), dimensionApi.channels()
    ])
    const channelNames = new Map((channels || []).map(channel => [String(channel.id), channel.name]))
    // ② 补齐商品展示名称，平台选项与基础配置保持一致。
    products.value = (list || []).map(product => ({
      ...product, channelName: channelNames.get(String(product.channelId)) || ''
    }))
    platforms.value = [...new Set((channels || []).map(channel => channel.name).filter(Boolean))]
    if (!form.value.platform && platforms.value.length) form.value.platform = platforms.value[0]
  } catch (e) {
    products.value = []
    platforms.value = []
    // ③ 配置加载失败要明确提示，避免被误认为没有可选平台。
    ElMessage.error('商品与平台加载失败，请点击“刷新商品与平台”重试')
  }
}

async function submitPlan() {
  let groups
  try {
    groups = planSelections(form.value, products.value)
    if (!form.value.source) throw new Error('当前平台没有可用来源，请先在采集来源中配置并刷新')
    const definition = sourceDefinitions.value.find(source => source.code === form.value.source)
    if (definition && !definition.targetTemplate?.includes('{date}') && form.value.dates[0] !== form.value.dates[1]) {
      throw new Error('当前来源不支持按日期取数，请只选择一天，避免重复抓取同一份静态数据')
    }
    await ElMessageBox.confirm(`${selectionSummary.value}；每个评论任务最多${form.value.maxItems}条。确认提交？`, '确认采集范围', {type: 'warning'})
  } catch (error) {
    if (error !== 'cancel' && error !== 'close') ElMessage.warning(error.message || '请检查采集范围')
    return
  }
  submitting.value = true
  receipt.value = {batches: [], created: [], skipped: [], message: '正在提交'}
  try {
    // 顺序提交；中途失败保留前面已创建批次，原选择重试会自动跳过已覆盖任务。
    for (let i = 0; i < groups.length; i++) {
      submissionProgress.value = `正在提交第${i + 1}/${groups.length}批`
      const result = await collectApi.plan({remark: form.value.remark || null, ranges: groups[i]})
      receipt.value.batches.push(result)
      receipt.value.created.push(...(result.created || []))
      receipt.value.skipped.push(...(result.skipped || []))
    }
    receipt.value.message = `已创建${receipt.value.created.length}个任务，跳过${receipt.value.skipped.length}个已覆盖任务`
    ElMessage.success(receipt.value.message)
  } catch (error) {
    receipt.value.error = `提交中断：${error.message || '请求失败'}。已创建的任务继续执行；保持原选择重试可补齐剩余范围。`
    receipt.value.message = `已创建${receipt.value.created.length}个任务`
  } finally {
    submissionProgress.value = ''
    submitting.value = false
    await Promise.all([loadBatches(), loadWatermarks()])
  }
}

async function loadBatches() {
  loadingBatches.value = true
  try {
    const page = await collectApi.batches({ page: 1, size: 20 })
    batches.value = page?.content || page?.records || []
  } finally {
    loadingBatches.value = false
  }
}

async function openBatch(row) {
  batch.value = await collectApi.batchDetail(row.id)
  batchVisible.value = true
  startPolling()
}

async function refreshOpenBatch() {
  if (!activeBatchId.value) return
  batch.value = await collectApi.batchDetail(activeBatchId.value)
}

/** 任务异步执行：详情打开时每 3 秒刷新一次，批次结束后停止。 */
function startPolling() {
  stopPolling()
  poller = setInterval(async () => {
    try {
      await refreshOpenBatch()
      if (batch.value && ['SUCCESS', 'PARTIAL', 'FAILED'].includes(batch.value.status)) {
        stopPolling()
        await Promise.all([loadBatches(), loadPending()])
      }
    } catch (e) {
      stopPolling()
    }
  }, 3000)
}

function stopPolling() {
  if (poller) {
    clearInterval(poller)
    poller = null
  }
}

async function loadWatermarks() {
  loadingWatermarks.value = true
  try {
    watermarks.value = await collectApi.watermarks()
  } finally {
    loadingWatermarks.value = false
  }
}

async function loadPending() {
  loadingPending.value = true
  unavailable.value = false
  try {
    pending.value = await collectApi.compensations({ status: 'FAILED', size: 50 })
  } catch (e) {
    pending.value = []
    unavailable.value = true
  } finally {
    loadingPending.value = false
  }
}

function openCompensate(row) {
  target.value = row
  reason.value = ''
  conflict.value = false
  compensateVisible.value = true
}

async function submitCompensate() {
  if (!target.value) return
  compensating.value = true
  conflict.value = false
  busyTask.value = target.value.taskId
  try {
    const res = await collectApi.compensate(target.value.taskId, {
      expectedExecutionVersion: target.value.executionVersion,
      reason: reason.value.trim()
    })
    ElMessage.success(res.message || `已受理 v${res.executionVersion}`)
    compensateVisible.value = false
    await Promise.all([loadPending(), loadBatches()])
    batch.value = await collectApi.batchDetail(res.batchId)
    batchVisible.value = true
    startPolling()
  } catch (e) {
    const status = e?.response?.status
    if (status === 409) conflict.value = true
    await loadPending()
  } finally {
    compensating.value = false
    busyTask.value = null
  }
}

function time(v) {
  return v ? formatDateTime(v) : '—'
}

function statusName(status) {
  return ({
    PENDING: '待执行', DISPATCHED: '已派发', RUNNING: '执行中', PREPARED: '已准备',
    SUCCESS: '成功', PARTIAL: '部分成功', FAILED: '失败', BLOCKED: '被阻断',
    PLANNED: '已规划', COMPLETE: '完整覆盖', COMPLETE_EMPTY: '空归档覆盖', GAP: '缺口'
  })[status] || status || '—'
}

function batchTagType(status) {
  if (['SUCCESS', 'COMPLETE'].includes(status)) return 'success'
  if (['FAILED', 'BLOCKED'].includes(status)) return 'danger'
  if (['PARTIAL', 'GAP'].includes(status)) return 'warning'
  return 'info'
}

function taskTagType(status) {
  if (['SUCCESS', 'COMPLETE'].includes(status)) return 'success'
  if (['FAILED', 'BLOCKED'].includes(status)) return 'danger'
  if (status === 'RUNNING' || status === 'DISPATCHED') return 'warning'
  return 'info'
}

// ---------------------------------------------------------------- 定时采集：展示与操作

const intervalText = computed(() => {
  const ms = Number(scheduleStatus.value.intervalMs || 60000)
  return ms >= 60000 ? `${Math.round(ms / 60000)} 分钟` : `${Math.round(ms / 1000)} 秒`
})

/** 状态条：先把「计划已启用」和「调度器未运行」分开，再说原因。 */
const scheduleAlert = computed(() => {
  const s = scheduleStatus.value
  if (!s.v3Enabled) {
    return { type: 'error', title: '采集层 V3 未启用（eagle.collect.v3.enabled=false）：定时触发与试跑都不会执行。' }
  }
  if (!s.schedulerEnabled) {
    return { type: 'warning', title: '定时调度未开启（eagle.collect.v3.scheduler-enabled=false）：计划可以保存和启停，但不会自动触发，试跑也被禁用。' }
  }
  if (!s.effective) {
    return { type: 'warning', title: s.reason || '调度器未装配，计划不会自动触发。' }
  }
  if (!s.running) {
    return { type: 'info', title: s.reason || '调度器已装配，等待首轮扫描。' }
  }
  return { type: 'success', title: `调度器运行中：每 ${intervalText.value}扫描一次，最近扫描 ${time(s.lastTickAt)}。` }
})

const triggerSummary = computed(() => {
  const s = scheduleStatus.value
  if (!s.lastTickAt) return '尚未扫描'
  return `${time(s.lastTickAt)} · 提交 ${s.lastTriggeredBatches || 0} 个批次`
})

const categoryNames = computed(() => planForm.value.categoryIds
  .map((id) => categoryOptions.value.find((c) => String(c.id) === String(id))?.name)
  .filter(Boolean))

const autoPlanName = computed(() => {
  const freq = { HOURLY: '每小时', DAILY: '每日', WEEKLY: '每周' }[planForm.value.scheduleType] || '每日'
  return `${planForm.value.platform || '平台'}－${categoryNames.value.join('、') || '品类'}－${freq}采集`
})

const planMinute = computed({
  get: () => Number((planForm.value.runAt || '00:30').slice(3)) || 0,
  set: (v) => { planForm.value.runAt = `00:${String(v).padStart(2, '0')}` }
})

/** 品类子树内的商品：和后端「品类含子品类」的口径一致。 */
const planProducts = computed(() => {
  const ids = new Set(planForm.value.categoryIds.map(String))
  let changed = true
  while (changed) {
    changed = false
    for (const c of categoryOptions.value) {
      if (ids.has(String(c.parentId)) && !ids.has(String(c.id))) {
        ids.add(String(c.id))
        changed = true
      }
    }
  }
  const channel = channelOptions.value.find((c) => c.name === planForm.value.platform)
  return products.value.filter((p) => channel && String(p.channelId) === String(channel.id) && ids.has(String(p.categoryId)))
})

function triggerName(status) {
  if (!status) return '尚未触发'
  return ({
    SUBMITTED: '已提交', DEDUPED: '窗口已提交（去重）',
    SKIPPED_EMPTY: '范围为空未提交', FAILED: '触发失败'
  })[status] || '未知触发结果'
}

function triggerTagType(status) {
  if (status === 'SUBMITTED' || status === 'DEDUPED') return 'success'
  if (status === 'FAILED') return 'danger'
  if (status === 'SKIPPED_EMPTY') return 'warning'
  return 'info'
}

/** 归档结果是另一件事：批次提交成功 ≠ 抓取并归档成功。文案口径见 collectDisplay.archiveSummary。 */
function archiveText(row) {
  return archiveSummary(row)
}

async function loadPlanOptions() {
  try {
    const [ch, cats] = await Promise.all([dimensionApi.channels(), dimensionApi.categories()])
    channelOptions.value = ch || []
    categoryOptions.value = cats || []
  } catch (e) {
    channelOptions.value = []
    categoryOptions.value = []
  }
}

async function loadScheduleAll() {
  loadingPlans.value = true
  try {
    const [status, list] = await Promise.allSettled([scheduleApi.status(), scheduleApi.list()])
    if (status.status === 'fulfilled' && status.value) scheduleStatus.value = status.value
    if (list.status === 'fulfilled') plans.value = list.value || []
  } finally {
    loadingPlans.value = false
  }
}

const sparkLoading = ref(false)
const sparkRuns = ref([])
const sparkError = ref('')

async function loadSpark() {
  sparkLoading.value = true
  sparkError.value = ''
  try {
    sparkRuns.value = await sparkApi.runs()
  } catch (error) {
    sparkError.value = error.message || 'Spark 治理运行记录查询失败'
  } finally {
    sparkLoading.value = false
  }
}

async function onTabChange(name) {
  if (name === 'spark') await loadSpark()
  if (name === 'schedule') await loadScheduleAll()
}

async function openPlan(row) {
  if (!channelOptions.value.length) await loadPlanOptions()
  planForm.value = row ? {
    id: row.id,
    name: row.name || '',
    platform: row.platform || '',
    categoryIds: row.categoryIds?.length
      ? [...row.categoryIds]
      : (row.targetType === 'CATEGORY' && row.targetId != null ? [row.targetId] : []),
    productId: row.targetType === 'SKU' ? row.targetId : null,
    scheduleType: row.scheduleType || 'DAILY',
    cronExpr: row.cronExpr || '',
    runAt: row.runAt || '03:00',
    weekday: row.weekday || 1,
    maxPages: row.maxPages ?? 10,
    maxComments: row.maxComments ?? 200,
    retryTimes: row.retryTimes ?? 3,
    useProxy: row.useProxy !== false,
    alertOnFail: row.alertOnFail !== false,
    enabled: row.enabled !== false,
    remark: row.remark || ''
  } : { ...emptyPlan(), cronExpr: '' }
  if (!planForm.value.platform && channelOptions.value.length) planForm.value.platform = channelOptions.value[0].name
  planAdvanced.value = []
  planDialog.value = true
}

async function savePlan() {
  const f = planForm.value
  if (!f.platform) return ElMessage.warning('请选择平台')
  if (!f.categoryIds.length) return ElMessage.warning('请选择商品范围（品类）')
  if (!f.runAt) return ElMessage.warning('请选择执行时刻')
  if (f.productId && !planProducts.value.some((p) => String(p.id) === String(f.productId))) {
    return ElMessage.warning('所选商品不在平台与品类范围内，请重新选择')
  }
  savingPlan.value = true
  try {
    const product = planProducts.value.find((p) => String(p.id) === String(f.productId))
    const scopeName = product ? (product.sku || product.title) : categoryNames.value.join('、')
    await scheduleApi.save({
      id: f.id,
      name: (f.name || '').trim() || autoPlanName.value,
      platform: f.platform,
      categoryIds: [...f.categoryIds],
      targetType: product ? 'SKU' : 'CATEGORY',
      targetId: product ? product.id : f.categoryIds[0],
      targetName: String(scopeName || '').slice(0, 128),
      taskType: 'COMMENT',
      scheduleType: f.scheduleType,
      runAt: f.runAt,
      weekday: f.scheduleType === 'WEEKLY' ? f.weekday : null,
      maxPages: f.maxPages,
      maxComments: f.maxComments,
      retryTimes: f.retryTimes,
      useProxy: f.useProxy,
      alertOnFail: f.alertOnFail,
      enabled: f.enabled,
      remark: f.remark
    })
    ElMessage.success('计划已保存')
    planDialog.value = false
    await loadScheduleAll()
  } finally {
    savingPlan.value = false
  }
}

async function togglePlan(row, enabled) {
  busyPlanId.value = row.id
  try {
    await scheduleApi.toggle(row.id, enabled)
    ElMessage.success(enabled ? '已启用' : '已停用，不会再自动触发')
  } finally {
    await loadScheduleAll()
    busyPlanId.value = null
  }
}

async function runPlan(row) {
  if (row.manualRunBlockedReason) {
    ElMessage.warning(row.manualRunBlockedReason)
    return
  }
  busyPlanId.value = row.id
  try {
    const message = await scheduleApi.runNow(row.id)
    ElMessage.success(message || '已提交试跑批次')
    await Promise.all([loadScheduleAll(), loadBatches()])
  } finally {
    busyPlanId.value = null
  }
}

async function removePlan(row) {
  try {
    await ElMessageBox.confirm(`确定删除定时计划「${row.name}」？`, '确认删除', { type: 'warning' })
  } catch (e) {
    return
  }
  await scheduleApi.remove(row.id)
  ElMessage.success('已删除')
  await loadScheduleAll()
}

function openBatchById(batchId) {
  if (!batchId) return
  openBatch({ id: batchId })
}

onMounted(async () => {
  await Promise.all([loadBasics(), loadBatches(), loadWatermarks(), loadPending(), loadPlanOptions(), loadScheduleAll()])
  await loadSourceOptions()
})

/**
 * 手动采集的来源下拉取「实际可用的来源标识」，而不是写死 demo/demo-daily。
 * 接口不可用（例如 V3 关闭）时保留原默认值，页面不至于空掉——但绝不伪造来源。
 */
async function loadSourceOptions () {
  try {
    const list = await collectApi.sources()
    sourceDefinitions.value = list || []
    alignSource()
  } catch (e) {
    // 只读接口失败不影响手动采集主流程；下拉保留默认值
  }
}

onBeforeUnmount(stopPolling)
</script>

<style scoped>
.mt { margin-top: 12px; }
.grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 0 18px; }
.note { color: var(--el-text-color-secondary); font-size: 12px; }
.ok { color: var(--el-color-success); }
.bad { color: var(--el-color-danger); }
.tools { display: flex; gap: 8px; }
.trigger { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.btn-wrap { display: inline-block; }
.mono { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; }
.history { padding: 8px 18px; }
.history__title { font-weight: 600; margin-bottom: 8px; }
/* 技术详情默认收起在展开区里，用背景块和正文区分开，避免和「给用户看的说明」混在一起 */
.tech { padding: 8px 18px 12px; background: var(--el-fill-color-lighter); border-radius: 6px; }
.tech__title { font-weight: 600; margin-bottom: 6px; }
@media (max-width: 1000px) {
  .grid { grid-template-columns: 1fr; }
}
</style>
