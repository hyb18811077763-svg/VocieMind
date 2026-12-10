<template>
  <div>
    <!-- 统一筛选：商品解析、数据集日期窗口与平台。 -->
    <QueryFilterBar
      :model-value="filters"
      :sku-options="skuOptions"
      :platform-options="platformOptions"
      :resolution="resolution"
      :resolve-error="resolveError"
      :resolving="resolving"
      :loading="loading"
      @change="onFilter"
      @resolve="resolveCurrent"
      @pick-candidate="pickCandidate"
      @reset="resetFilters"
    />

    <!-- 摘要分两段：上面是图表已生效的范围（服务端回执），下面一行才是还没提交的选择 -->
    <!-- 查询失败时也要留着这行：否则「当前筛选」直接消失，用户不知道图上的还是上一次的数 -->
    <div v-if="topics || lastFailed" class="scope-bar">
      <span class="scope-bar__label">图表范围</span>
      <b v-if="topics">{{ effectiveScopeText }}</b>
      <b v-else class="is-na">上次查询失败，图表范围未确认</b>
      <template v-if="topics">
        <el-tag v-if="isGlobal" size="small" effect="plain" type="info">全部商品</el-tag>
        <el-tag v-else size="small" effect="plain" type="info">单品范围</el-tag>
      </template>
      <a v-if="scopePending" class="scope-bar__pending" @click="load">待查询：{{ pendingScopeText }} · 点此查询</a>
      <el-button v-if="drilledFromAll" size="small" plain style="margin-left: 8px" @click="backToAll">
        ← 返回全部商品
      </el-button>
    </div>

    <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" style="margin-bottom: 12px" />

    <!-- 对照区间只在这里出现一次；卡片只留差值，避免每张卡重复同一段日期 -->
    <div v-if="topics && baseline" class="compare-range">
      <span class="compare-range__label">对照区间</span>
      <b>{{ baseline.from }} ~ {{ baseline.to }}</b>
      <span class="muted">{{ baseline.days }} 天 · {{ countText(baseline.total) }} 条有效评论</span>
      <el-tag v-if="compareTag" size="small" effect="plain" type="info">{{ compareTag }}</el-tag>
      <InfoTip :text="compareTip" />
    </div>

    <DataStatusBar :data="topics" />

    <!-- 重点变化：只列策略判定成立的变化；无命中的三种状态分开显示，不写成「一切正常」 -->
    <div v-if="topics" class="change-strip" :class="{ 'is-quiet': !changes.length }">
      <div class="change-strip__title">
        <el-icon :size="16"><WarningFilled /></el-icon>
        <span>重点变化</span>
        <el-button
          link type="primary" size="small" class="change-strip__cta"
          :disabled="!primaryIssue"
          @click="openPrimaryIssueComments"
        >查看原评论</el-button>
      </div>
      <div v-if="changes.length" class="change-strip__items">
        <div v-for="c in changes" :key="c.metricId" class="change-chip">
          <span class="change-chip__label">{{ c.label }}</span>
          <span class="change-chip__delta" :class="deltaClass(c.metricId)">
            {{ c.delta > 0 ? '+' : '' }}{{ c.unit === 'pp' ? Number(c.delta).toFixed(2) : Math.round(c.delta) }}{{ c.unit === 'pp' ? ' pp' : ' 条' }}
          </span>
          <span class="muted">{{ c.previous }} → {{ c.current }} · 样本 {{ c.sample }}</span>
          <span v-if="c.driver" class="change-chip__driver">{{ c.driver }}</span>
          <el-button link type="primary" size="small" @click="openDrill({ type: 'metric', label: c.label })">查看证据</el-button>
          <!-- 重点变化入口：负面类指标用负面证据口径，其余按该指标口径看原始评论 -->
          <el-button link type="primary" size="small" @click="openMetricComments(c)">查看原评论</el-button>
        </div>
      </div>
      <div v-else-if="baseline?.status === 'UNAVAILABLE'" class="change-strip__empty">
        上期查询不可用，本期变化不可比
        <InfoTip :text="baseline.reasons?.join('；') || '上期数据不可用'" />
      </div>
      <div v-else-if="baseline?.status === 'ZERO'" class="change-strip__empty">
        上期没有有效评论，只显示本期值
        <InfoTip text="上期为 0 条时任何本期值都会被算成无限增长，所以这里不给变化结论。" />
      </div>
      <div v-else-if="undeterminedReason" class="change-strip__empty">
        上期样本不足，变化不可判定（不是「没变化」）
        <InfoTip :text="`策略给的原因：${undeterminedReasons.join('；')}`" />
      </div>
      <div v-else class="change-strip__empty">
        本期没有达到阈值的变化，不代表没有波动
        <InfoTip text="阈值、最低样本与最小可判差异沿用 metric-policy；此处只列策略判定成立的项。" />
      </div>
    </div>

    <!-- 首屏四卡：指标名 + 本期值 + 上期变化；公式与口径收进标题旁的提示，常驻不随查询消失 -->
    <div class="metric-grid metric-grid--core" v-loading="loading">
      <div class="metric-card metric-card--psi">
        <div class="metric-card__icon" style="background: rgba(124, 77, 255, 0.12)">
          <el-icon :size="18"><TrendCharts /></el-icon>
        </div>
        <div class="metric-card__body">
          <div class="metric-card__label">
            情感指数 PSI
            <InfoTip :text="`${PSI_FORMULA}；P/N 只取已确认正向/负向，P+N=0 显示 —，不当 0%。`" />
          </div>
          <div class="metric-card__value" :class="psiClass" :title="psiDetail">
            {{ psiText }}<small v-if="psiHasValue">%</small>
          </div>
          <div v-if="shortState('PSI')" class="metric-card__state">{{ shortState('PSI') }}</div>
          <div class="metric-card__delta" :class="deltaClass('PSI')" :title="baselineTitle('PSI')">
            <template v-if="deltaText('PSI')">较上期 {{ deltaText('PSI') }}</template>
            <template v-else>{{ deltaShort('PSI') }}</template>
          </div>
        </div>
      </div>
      <div class="metric-card">
        <div class="metric-card__icon" style="background: rgba(30, 111, 255, 0.12)">
          <el-icon :size="18"><ChatDotRound /></el-icon>
        </div>
        <div class="metric-card__body">
          <div class="metric-card__label">
            有效评论
            <InfoTip text="范围内未删除的评论；含情感未确认，作为负面占比的分母。" />
          </div>
          <div class="metric-card__value" :class="valueClass(core.total)">
            {{ coreText(core.total) }}<small v-if="isNum(core.total)">条</small>
          </div>
          <div v-if="shortState('T')" class="metric-card__state">{{ shortState('T') }}</div>
          <div class="metric-card__delta" :class="deltaClass('T')" :title="baselineTitle('T')">
            <template v-if="deltaText('T')">较上期 {{ deltaText('T') }}</template>
            <template v-else>{{ deltaShort('T') }}</template>
          </div>
        </div>
      </div>
      <div class="metric-card">
        <div class="metric-card__icon" style="background: rgba(239, 68, 68, 0.12)">
          <el-icon :size="18"><WarningFilled /></el-icon>
        </div>
        <div class="metric-card__body">
          <div class="metric-card__label">
            确认负面
            <InfoTip text="情感字段 sentiment = -1 的评论数；未确认评论不计入。" />
          </div>
          <div class="metric-card__value" :class="valueClass(core.negative)">
            {{ coreText(core.negative) }}<small v-if="isNum(core.negative)">条</small>
          </div>
          <div v-if="shortState('N')" class="metric-card__state">{{ shortState('N') }}</div>
          <div class="metric-card__delta" :class="deltaClass('N')" :title="baselineTitle('N')">
            <template v-if="deltaText('N')">较上期 {{ deltaText('N') }}</template>
            <template v-else>{{ deltaShort('N') }}</template>
          </div>
        </div>
      </div>
      <div class="metric-card">
        <div class="metric-card__icon" style="background: rgba(255, 106, 0, 0.12)">
          <el-icon :size="18"><DataLine /></el-icon>
        </div>
        <div class="metric-card__body">
          <div class="metric-card__label">
            负面占比
            <InfoTip text="确认负面 ÷ 全部有效评论；分母为零显示 —，不当作 0%。" />
          </div>
          <div class="metric-card__value" :class="valueClass(core.negativeRate)">
            {{ ratioText(core.negativeRate, { zero: core.total === 0 }) }}
          </div>
          <div v-if="shortState('N/T')" class="metric-card__state">{{ shortState('N/T') }}</div>
          <div class="metric-card__delta" :class="deltaClass('N/T')" :title="baselineTitle('N/T')">
            <template v-if="deltaText('N/T')">较上期 {{ deltaText('N/T') }}</template>
            <template v-else>{{ deltaShort('N/T') }}</template>
          </div>
        </div>
      </div>
    </div>

    <template v-if="topics">
      <!-- 首屏第二排：左「舆情趋势」（2 份宽），右「负面问题增量」（1 份宽） -->
      <div class="grid grid-2">
        <ChartPanel
          title="舆情趋势"
          title-tip="柱为评论量（浅色）与确认负面，线为负面占比；缺失日期断开不补 0，风险事件只标日期竖线。PSI 逐日曲线待后端按桶提供正负计数后启用。"
          :option="trendOption"
          @chart-click="onTrendClick"
        >
          <template #extra>
            <el-button v-if="selectedDay" link type="primary" size="small" @click="openDayComments">
              查看原评论 · {{ selectedDay.slice(5) }}{{ selectedDayNegative ? '（负面）' : '' }}
            </el-button>
            <button v-else type="button" class="link-hint" @click="drillLatest">点日期查看当天评论</button>
          </template>
        </ChartPanel>

        <ChartPanel
          title="负面问题增量"
          title-tip="数字为负面条数，问题名下方是负面率。两期同一标签版本、同一商品与平台范围，先取候选并集再排序；多标签评论会同时计入多个问题。点任一行查看评论。"
        >
          <template #extra>
            <el-button link type="primary" size="small" :disabled="!primaryIssue" @click="openPrimaryIssueComments">
              查看原评论
            </el-button>
            <el-radio-group v-model="issueSort" size="small">
              <el-radio-button label="total">按总量</el-radio-button>
              <el-radio-button label="delta">按增量</el-radio-button>
            </el-radio-group>
          </template>
          <el-table
            :data="sortedIssues"
            class="drill-table"
            size="small"
            stripe
            max-height="248"
            empty-text="当前范围没有负面标签"
            @row-click="onIssueClick"
          >
            <el-table-column label="问题" min-width="100" show-overflow-tooltip>
              <template #default="{ row }">
                <div class="issue-cell">
                  <span>{{ row.name }}</span>
                  <span class="issue-cell__rate">{{ ratioText(row.negativeRatio) }}</span>
                </div>
              </template>
            </el-table-column>
            <el-table-column label="本期" width="56" align="right">
              <template #default="{ row }">{{ countText(row.negative) }}</template>
            </el-table-column>
            <el-table-column label="上期" width="56" align="right">
              <template #default="{ row }">{{ countText(row.previousNegative) }}</template>
            </el-table-column>
            <el-table-column label="增量" width="64" align="right">
              <template #default="{ row }">
                <span v-if="row.negativeDelta === null || row.negativeDelta === undefined" class="is-na">—</span>
                <span v-else :class="row.negativeDelta > 0 ? 'is-bad' : row.negativeDelta < 0 ? 'is-good' : 'is-flat'">
                  {{ row.negativeDelta > 0 ? '+' : '' }}{{ row.negativeDelta }}
                </span>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="92" align="right">
              <template #default="{ row }">
                <el-button link type="primary" size="small" @click.stop="openComments({ tagId: row.tagId, tagLabel: row.name })">
                  查看原评论
                </el-button>
              </template>
            </el-table-column>
          </el-table>
        </ChartPanel>
      </div>

      <!-- 下钻：同一选中范围的证据，保留「返回总览」 -->
      <ChartPanel v-if="drill.type" :title="`证据下钻 · ${drill.label}`" body-padding="10px 18px 14px">
        <template #extra>
          <el-button link type="primary" size="small" @click="resetDrill">返回总览</el-button>
        </template>
        <div class="drill-meta">
          <el-tag size="small" effect="plain">
            范围 {{ drill.date || filters.from }} ~ {{ drill.date || shiftDay(filters.to, -1) }}
          </el-tag>
          <el-tag v-if="drill.platform" size="small" effect="plain">平台 {{ drill.platform }}</el-tag>
          <el-tag v-if="drill.tagId !== null" size="small" effect="plain">标签 {{ drill.label }}</el-tag>
          <el-tag type="info" size="small" effect="plain">口径 L6 证据接口（同一 resultVersion）</el-tag>
        </div>
        <el-alert v-if="drillError" :title="drillError" type="error" show-icon :closable="false" style="margin: 8px 0" />
        <el-table v-loading="drillLoading" :data="drillEvidence?.items || []" size="small" stripe max-height="260"
                  :empty-text="drillEvidence ? '该范围没有匹配证据' : '选择日期 / 问题 / 平台后显示证据'">
          <el-table-column label="时间" width="132">
            <template #default="{ row }">{{ fmtTime(row.publishTime) }}</template>
          </el-table-column>
          <el-table-column prop="sku" label="SKU" width="80" />
          <el-table-column prop="platform" label="平台" width="96" show-overflow-tooltip />
          <el-table-column label="情感" width="70">
            <template #default="{ row }">{{ row.sentimentLabel || row.sentiment }}</template>
          </el-table-column>
          <el-table-column prop="content" label="评论" min-width="220" show-overflow-tooltip />
        </el-table>
        <div class="drill-foot">
          共 {{ drillEvidence?.total ?? '—' }} 条 · 展示前 {{ drillEvidence?.items?.length || 0 }} 条
          <InfoTip text="证据按同一次 L6 查询的范围与数据版本取回，与上方图表同一 resultVersion。" />
        </div>
      </ChartPanel>

      <!-- 平台与同类商品对比：平台补上期变化；同类只展示 L6 已支持的指标 -->
      <div class="grid grid-1-1">
        <ChartPanel
          title="平台对比"
          title-tip="点平台行按该平台下钻评论。上期没有该平台桶、或任一期样本 < 10 条时不给变化结论（标「样本不足」）；不把「没覆盖」当 0%。"
          :option="platformOption"
          body-padding="8px 18px 0"
        >
          <template #extra>
            <el-tag size="small" effect="plain" type="info">跨平台 · 同筛选范围</el-tag>
          </template>
          <el-table
            :data="platforms"
            class="drill-table"
            size="small"
            stripe
            max-height="240"
            empty-text="当前范围没有平台数据"
            @row-click="onPlatformClick"
          >
            <el-table-column prop="platform" label="平台" min-width="84" show-overflow-tooltip />
            <el-table-column label="评论" width="62" align="right">
              <template #default="{ row }">{{ countText(row.total) }}</template>
            </el-table-column>
            <el-table-column label="负面" width="62" align="right">
              <template #default="{ row }">{{ countText(row.negative) }}</template>
            </el-table-column>
            <el-table-column label="负面率" width="76" align="right">
              <template #default="{ row }">{{ ratioText(row.negativeRate) }}</template>
            </el-table-column>
            <el-table-column label="上期" width="72" align="right">
              <template #default="{ row }">{{ ratioText(row.previousNegativeRate) }}</template>
            </el-table-column>
            <el-table-column label="变化" width="78" align="right">
              <template #default="{ row }">
                <span v-if="row.negativeRateDelta === null || row.negativeRateDelta === undefined" class="is-na">—</span>
                <span v-else :class="row.negativeRateDelta > 0 ? 'is-bad' : row.negativeRateDelta < 0 ? 'is-good' : 'is-flat'">
                  {{ row.negativeRateDelta > 0 ? '+' : '' }}{{ Number(row.negativeRateDelta).toFixed(2) }}
                </span>
              </template>
            </el-table-column>
            <el-table-column label="比较" width="80" align="center">
              <template #default="{ row }">
                <el-tag size="small" effect="plain" :type="row.compareStatus === 'OK' ? 'success' : row.compareStatus === 'LOW_SAMPLE' ? 'warning' : 'info'">
                  {{ compareText(row.compareStatus) }}
                </el-tag>
              </template>
            </el-table-column>
          </el-table>
        </ChartPanel>

        <!-- 全部商品：第二块换成商品表现排行（按可比负面增量）；单品/系列仍显示同类对比 -->
        <ChartPanel
          v-if="isGlobal"
          title="商品表现排行"
          title-tip="用同一份 sku 桶（本期/上期各一次聚合）算负面增量：两期各 ≥10 条才算可比，缺基数的商品排在后面并标原因；不能据此判断「变差」时按本期负面量排序并标明。"
          body-padding="8px 18px 0"
        >
          <template #extra>
            <el-tag size="small" effect="plain" :type="ranking?.mode === 'DELTA' ? 'success' : 'warning'">
              {{ ranking?.mode === 'DELTA' ? '按负面增量' : '按本期负面量' }}
            </el-tag>
            <span v-if="rankingRows.length" class="muted">覆盖 {{ rankingRows.length }} 个商品</span>
          </template>
          <div v-if="ranking?.note" class="ranking-note">{{ ranking.note }}</div>
          <el-table
            :data="rankingRows"
            class="drill-table"
            size="small"
            stripe
            max-height="240"
            empty-text="当前范围没有商品数据"
            @row-click="(row) => drillSku(row.sku)"
          >
            <el-table-column prop="sku" label="SKU" min-width="86" />
            <el-table-column label="评论" width="70" align="right">
              <template #default="{ row }">{{ countText(row.total) }}</template>
            </el-table-column>
            <el-table-column label="负面" width="66" align="right">
              <template #default="{ row }">{{ countText(row.negative) }}</template>
            </el-table-column>
            <el-table-column label="负面率" width="82" align="right">
              <template #default="{ row }">{{ ratioText(row.negativeRate) }}</template>
            </el-table-column>
            <el-table-column label="负面增量" width="92" align="right">
              <template #default="{ row }">
                <span v-if="row.negativeDelta === null || row.negativeDelta === undefined" class="is-na">—</span>
                <span v-else :class="row.negativeDelta > 0 ? 'is-bad' : row.negativeDelta < 0 ? 'is-good' : 'is-flat'">
                  {{ row.negativeDelta > 0 ? '+' : '' }}{{ row.negativeDelta }}
                </span>
              </template>
            </el-table-column>
            <el-table-column label="比较" min-width="96">
              <template #default="{ row }">
                <el-tag size="small" effect="plain" :type="rankingTagType(row.compareStatus)">
                  {{ rankingText(row.compareStatus) }}
                </el-tag>
              </template>
            </el-table-column>
          </el-table>
          <div v-if="ranking?.truncated" class="ranking-note is-warn">
            商品聚合到达桶上限，排行可能漏商品；请用单品范围核对。
          </div>
        </ChartPanel>

        <ChartPanel v-else title="同类商品对比" title-tip="只展示 L6 已定义的同类口径（评论 / 负面 / 负面率）；PSI 差值与排名待后端提供同范围对照定义。" body-padding="8px 18px 0">
          <template #extra>
            <el-tag size="small" effect="plain" type="info">同系列</el-tag>
          </template>
          <el-table :data="peers" size="small" stripe max-height="240" empty-text="当前范围不是系列/SPU，没有同类商品">
            <el-table-column prop="sku" label="SKU" min-width="90" />
            <el-table-column label="评论" width="70" align="right">
              <template #default="{ row }">{{ countText(row.total) }}</template>
            </el-table-column>
            <el-table-column label="负面" width="70" align="right">
              <template #default="{ row }">{{ countText(row.negative) }}</template>
            </el-table-column>
            <el-table-column label="负面率" width="86" align="right">
              <template #default="{ row }">{{ ratioText(row.negativeRate) }}</template>
            </el-table-column>
            <el-table-column label="说明" min-width="90">
              <template #default="{ row }">
                <span class="muted">{{ row.historical ? '历史款' : row.total === null ? '本期无数据' : '本期在范围' }}</span>
              </template>
            </el-table-column>
          </el-table>
        </ChartPanel>
      </div>

      <!-- 数据质量 + 风险预警：情感确认覆盖率、就绪与阈值口径都在这里 -->
      <div class="grid grid-1-1">
        <ChartPanel title="数据质量">
          <template #extra>
            <el-button link type="primary" size="small" @click="qualityOpen = true">查看详情</el-button>
          </template>
          <div class="quality">
            <div class="quality__row">
              <span class="quality__label">情感确认覆盖率</span>
              <el-progress
                :percentage="coveragePct"
                :stroke-width="8"
                :show-text="false"
                style="width: 120px"
                :color="coveragePct >= 60 ? '#16a34a' : '#f59e0b'"
              />
              <b>{{ ratioText(core.confirmedShare, { zero: core.total === 0 }) }}</b>
              <span class="muted">C÷T · 未确认 {{ countText(sentiment.unconfirmed) }} 条</span>
            </div>
            <div class="quality__row">
              <span class="quality__label">标签覆盖率</span>
              <b>{{ ratioText(quality.tagCoverage) }}</b>
              <span class="muted">按命中去重，一条多标签会重复计入</span>
            </div>
            <div class="quality__row">
              <span class="quality__label">就绪状态</span>
              <el-tag :type="readinessTagType(readiness.state)" size="small" effect="plain">
                {{ readiness.state || 'UNKNOWN' }}
              </el-tag>
              <span class="muted">连续 {{ readiness.continuousDays ?? '—' }} 天 · 更新 {{ fmtTime(readiness.watermark) }}</span>
            </div>
            <div class="quality__row">
              <span class="quality__label">比较资格</span>
              <el-tag :type="readiness.comparisonEligible ? 'success' : 'info'" size="small" effect="plain">
                {{ readiness.comparisonEligible ? '可比较' : '不可比较' }}
              </el-tag>
              <span>{{ verdictText(readiness.comparisonVerdict) }}</span>
            </div>
            <div v-if="readiness.reasons?.length" class="quality__row">
              <span class="quality__label">判定依据</span>
              <span class="muted">共 {{ readiness.reasons.length }} 条，见「查看详情」</span>
            </div>
          </div>
        </ChartPanel>

        <ChartPanel title="风险预警">
          <template #extra>
            <el-button link type="primary" size="small" @click="gotoRisk">进入风险预警</el-button>
            <InfoTip :text="`只读联动，不触发扫描；来源 ${risk.source || '—'}。预警是核查线索，不等于已确认产品缺陷。`" />
          </template>
          <div class="risk-head">
            <span class="risk-head__num">{{ countText(risk.pendingCount) }}</span>
            <span class="risk-head__label">条待处理（NEW）</span>
            <el-tag size="small" effect="plain" type="info">适用：{{ scopeLabel(filters) }}</el-tag>
          </div>
          <el-table :data="riskRecords" size="small" stripe max-height="200" empty-text="没有待处理预警">
            <el-table-column prop="targetName" label="对象" min-width="120" show-overflow-tooltip />
            <el-table-column prop="level" label="级别" width="70" align="center" />
            <el-table-column label="时间" width="140">
              <template #default="{ row }">{{ fmtTime(row.createdAt) }}</template>
            </el-table-column>
          </el-table>
        </ChartPanel>
      </div>

      <!-- NLP 大模型复核：按复核时间，只读落库文档，不触发模型调用 -->
      <NlpReviewCard
        :dataset-key="filters.datasetKey || dataset?.datasetKey || ''"
        :sku="filters.kind === 'SKU' ? filters.value : ''"
        :limit="5"
      />

      <!-- 情感分布：双口径（字段口径 vs 标签口径）不可混用 -->
      <ChartPanel
        title="情感分布"
        :title-tip="sentiment.note || '上行按标签命中去重（一条多标签会重复计入），下行按情感字段；两种口径不可混用。'"
        :option="sentimentOption"
        body-padding="8px 18px 0"
      >
        <div class="sent-summary">
          <div class="sent-summary__item">
            <span class="sent-summary__label">字段口径</span>
            <b class="is-good">{{ countText(sentiment.confirmedPositive) }}</b>
            <span>正向</span>
            <b>{{ countText(sentiment.neutral) }}</b>
            <span>中性</span>
            <b class="is-bad">{{ countText(sentiment.confirmedNegative) }}</b>
            <span>负向</span>
          </div>
          <div class="sent-summary__item">
            <span class="sent-summary__label">标签口径</span>
            <b class="is-good">{{ countText(sentiment.tagPositive) }}</b>
            <span>标签正向</span>
            <b class="is-bad">{{ countText(sentiment.tagNegative) }}</b>
            <span>标签负向</span>
          </div>
          <div class="sent-summary__item">
            <span class="sent-summary__label">未确认</span>
            <b>{{ countText(sentiment.unconfirmed) }}</b>
            <span>未确认评论 · 占比 {{ ratioText(sentiment.unconfirmedRatio) }}</span>
          </div>
        </div>
      </ChartPanel>

      <!-- 单问题趋势：点击问题后展开，跟到选中的那个问题 -->
      <ChartPanel
        v-if="drill.tagId !== null"
        :title="`单问题趋势 · ${selectedIssue?.name || '—'}`"
        title-tip="由上方问题点击打开；后端只对排名第一的问题给逐日点，其余问题以问题榜两期数值为准。"
        :option="issueTrendOption"
        body-padding="8px 18px 16px"
      />

    </template>

    <div v-else-if="!loading && !error" class="empty-tip">
      先选择商品口径与时间范围，再点「查询」。
    </div>

    <el-drawer v-model="qualityOpen" title="数据质量详情" size="440px" :z-index="2600">
      <div class="detail-list">
        <div v-for="row in detailRows" :key="row.label" class="detail-row">
          <span class="detail-row__label">{{ row.label }}</span>
          <span class="detail-row__value">{{ row.value || '—' }}</span>
        </div>
        <div v-if="readiness.reasons?.length" class="detail-block">
          <div class="detail-row__label">就绪判定依据</div>
          <ul>
            <li v-for="(r, i) in readiness.reasons" :key="i">{{ r }}</li>
          </ul>
        </div>
      </div>
      <template #footer>
        <el-button size="small" @click="copyDetail">复制全部</el-button>
        <el-button size="small" type="primary" @click="qualityOpen = false">关闭</el-button>
      </template>
    </el-drawer>

    <!-- 原评论抽屉：三个入口共用；关掉仍留在原图表位置 -->
    <CommentDrawer v-model="commentOpen" :scope="commentScope" />
  </div>
</template>

<script setup>
import { computed, inject, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ChatDotRound, DataLine, TrendCharts, WarningFilled } from '@element-plus/icons-vue'
import QueryFilterBar from '@/components/QueryFilterBar.vue'
import DataStatusBar from '@/components/DataStatusBar.vue'
import ChartPanel from '@/components/ChartPanel.vue'
import CommentDrawer from '@/components/CommentDrawer.vue'
import NlpReviewCard from '@/components/NlpReviewCard.vue'
import InfoTip from '@/components/InfoTip.vue'
import { ElMessage } from 'element-plus'
import { dimensionApi } from '@/api'
import { queryApi } from '@/api/queryApi'
import { useAskStore } from '@/composables/useAskStore'
import { chartBase, semanticColor } from '@/composables/useECharts'
import {
  buildQueryRequest,
  countText,
  defaultFilters,
  isAllProducts,
  datasetDefaultWindow,
  ratioText as rt,
  readinessTagType,
  scopeLabel,
  verdictText
} from '@/utils/query.mjs'

const route = useRoute()
const router = useRouter()
const dataset = inject('dataset', ref(null))

const filters = reactive(defaultFilters())
let dateSelected = false
// 看板筛选即「当前数据」：浮窗打开时输入框上方要显示这些字段，提问也按它取数
const askStore = useAskStore()
const skuOptions = ref([])
const platformOptions = ref([])
const topics = ref(null)
const resolution = ref(null)
const resolveError = ref('')
const resolving = ref(false)
const loading = ref(false)
const error = ref('')

// 请求序号 + AbortController：快速改筛选时，迟到的响应必须被丢弃
let epoch = 0
let controller = null

const core = computed(() => topics.value?.core || {})
const trend = computed(() => topics.value?.trend || { points: [] })
const sentiment = computed(() => topics.value?.sentiment || {})
const quality = computed(() => topics.value?.quality || { topIssues: [] })
const platforms = computed(() => topics.value?.platforms || [])
const peers = computed(() => topics.value?.peers || [])
// 全部商品范围的商品表现排行（后端只在全局模式返回；单品/系列为 null）
const ranking = computed(() => topics.value?.productRanking || null)
const isGlobal = computed(() => String(topics.value?.scopeMode || '').toUpperCase() === 'ALL_PRODUCTS'
  || (!topics.value?.scopeMode && isAllProducts(filters)))
const rankingRows = computed(() => ranking.value?.rows || [])
// 从排行下钻到单品后保留一个「返回全部商品」入口：否则用户回不去全局，只能重选筛选
const drilledFromAll = ref(false)

/** 生效范围文案：以服务端回执为准（不是页面当前输入） */
const effectiveScopeText = computed(() => {
  const s = topics.value?.scope
  if (!s) return '—'
  const skus = Array.isArray(s.skus) ? s.skus : []
  const product = isGlobal.value
    ? `全部商品（${skus.length} 个）`
    : skus.length === 1 ? `SKU ${skus[0]}` : skus.length ? skus.join(' / ') : '未解析'
  const plats = (s.platforms || []).length ? s.platforms.join(' / ') : '全部平台'
  return `${product} · ${dayOf(s.fromInclusive)} ~ ${dayOf(s.toExclusive, -1)} · ${plats}`
})

/** 页面当前选择（可能还没提交） */
const pendingScopeText = computed(() => {
  const plats = (filters.platforms || []).length ? filters.platforms.join(' / ') : '全部平台'
  const to = filters.to ? shiftDay(filters.to, -1) : '—'
  return `${scopeLabel(filters)} · ${filters.from || '—'} ~ ${to} · ${plats}`
})
// 只有「待查询」与「已生效」不同才提示，否则每页都挂两行一样的字
// 与上次成功提交的范围不同才提示；一次都没成功过时按「全部待查询」处理
const scopePending = computed(() => !topics.value || pendingScopeText.value !== submittedScope.value)
const submittedScope = ref('')
const lastFailed = ref(false)

function dayOf(value, offset = 0) {
  if (!value) return '—'
  const day = String(value).slice(0, 10)
  return offset ? shiftDay(day, offset) : day
}
const risk = computed(() => topics.value?.risk || { pendingCount: null, recentRecords: [] })
const riskRecords = computed(() => (Array.isArray(risk.value.recentRecords) ? risk.value.recentRecords : []))
const readiness = computed(() => topics.value?.readiness || {})
const topIssues = computed(() => quality.value.topIssues || [])
const primaryIssue = computed(() => topIssues.value[0] || null)
// 上期基线与四项变化全部来自后端（同一 scope 派生、同一策略版本），前端只做格式化
const baseline = computed(() => topics.value?.baseline || null)
const deltas = computed(() => topics.value?.deltas || [])
const changes = computed(() => topics.value?.changes || [])

/**
 * 「不可判定」的原因必须显式说出来：样本/覆盖率不足时四项变化都是 UNDETERMINED，
 * 如果只写「没有变化」，用户会把「没法比较」读成「一切正常」。
 */
const undeterminedReasons = computed(() => {
  const d = (deltas.value || []).find((x) => x.verdict === 'UNDETERMINED')
  return d?.reasons?.length ? d.reasons : ['上期样本或覆盖率不足']
})

const undeterminedReason = computed(() => {
  const pending = deltas.value.filter((d) => d.verdict === 'UNDETERMINED' && d.reasons?.length)
  if (!pending.length) return ''
  const first = pending[0]
  return `${first.label}：${first.reasons[first.reasons.length - 1]}`
})

/** 取某一项的两期变化；后端没给就是 null（不编一个 0 出来） */
function deltaOf(metricId) {
  return deltas.value.find((d) => d.metricId === metricId) || null
}

/** 变化文案：比率用百分点（pp），计数用条；没有可比值时返回空串 */
function deltaText(metricId, { signed = true } = {}) {
  const d = deltaOf(metricId)
  if (!d || d.delta === null || d.delta === undefined) return ''
  const v = Number(d.delta)
  const num = d.unit === 'pp' ? v.toFixed(2) : String(Math.round(v))
  const sign = signed && v > 0 ? '+' : ''
  return `${sign}${num}${d.unit === 'pp' ? ' pp' : ' 条'}`
}

/**
 * 变化颜色不是「涨红跌绿」，而是「变好/变差」：
 * PSI 下降是变差，负面与负面占比上升是变差，有效评论只按数值给中性色。
 */
function deltaClass(metricId) {
  const d = deltaOf(metricId)
  if (!d || d.delta === null || d.delta === undefined) return 'is-na'
  if (d.verdict !== 'TRUE' && d.verdict !== 'FALSE') return 'is-na'
  const v = Number(d.delta)
  if (v === 0) return 'is-flat'
  if (metricId === 'T') return 'is-flat'
  const worse = metricId === 'PSI' ? v < 0 : v > 0
  return worse ? 'is-bad' : 'is-good'
}

/** 平台比较状态：没基线 / 上期零 / 样本太小 都不是「变化 0」 */
function compareText(status) {
  switch (String(status || '').toUpperCase()) {
    case 'OK': return '可比'
    case 'LOW_SAMPLE': return '样本不足'
    case 'ZERO': return '上期为 0'
    case 'NO_BASELINE': return '无上期'
    default: return '—'
  }
}

/** 上期基线说明：区间 + 样本量，避免只看到一个数字不知道它是几天的多少条 */
function baselineTitle(metricId) {
  const b = baseline.value
  const reason = deltaReason(metricId)
  if (!b) return reason
  const base = `上期 ${b.from} ~ ${b.to}（${b.days} 天）· ${countText(b.total)} 条有效评论`
  return reason ? `${base}｜${reason}` : base
}

function deltaReason(metricId) {
  const d = deltaOf(metricId)
  return d?.reasons?.length ? d.reasons.join('；') : ''
}

// 问题榜：默认按本期负面总量，也可按两期负面增量看「哪里在变坏」
const issueSort = ref('total')
const sortedIssues = computed(() => {
  const list = [...topIssues.value]
  if (issueSort.value === 'delta') {
    return list.sort((a, b) => Number(b.negativeDelta || 0) - Number(a.negativeDelta || 0))
  }
  return list.sort((a, b) => Number(b.negative || 0) - Number(a.negative || 0))
})

// 下钻：同一选中范围（日期/标签/平台）驱动证据，点「返回总览」清空
const drill = reactive({ type: '', date: '', tagId: null, platform: '', label: '' })
// 最后一次成功查询的请求体 + 趋势上选中的日期（「查看原评论」要按这个日期收窄）
const submittedQuery = ref(null)
const selectedDay = ref('')
const selectedDayNegative = ref(false)
const commentOpen = ref(false)
const commentScope = ref(null)
const drillEvidence = ref(null)
const drillLoading = ref(false)
const drillError = ref('')

const selectedIssue = computed(() => {
  if (drill.tagId === null || drill.tagId === undefined) return primaryIssue.value
  return topIssues.value.find((i) => i.tagId === drill.tagId) || primaryIssue.value
})

const failed = computed(() => String(topics.value?.dataStatus || '').toUpperCase() === 'FAILED')

function isNum(v) {
  return v !== null && v !== undefined && Number.isFinite(Number(v))
}

function coreText(v) {
  if (failed.value) return '查询失败'
  return countText(v)
}

function valueClass(v) {
  if (failed.value) return 'is-fail'
  if (!isNum(v)) return 'is-na'
  return ''
}

// ratioText 需要区分「0 条 → 0%」和「分母为零 → —」
function ratioText(v, { zero = false } = {}) {
  if (failed.value) return '查询失败'
  if (zero && Number(v) === 0) return '0%'
  return rt(v)
}

// PSI 三态必须分开显示：后端同时给 psi 与 psiStatus，前端不能只看「值是不是 0」
//   ZERO    → P+N=0（全中性/全未确认/无评论）：N/A，不是 0%
//   UNKNOWN → 聚合缺失 / 分片失败 / 超时 / 分桶对不上 C：无数，不是 0%
//   OK      → 真实数值，P=N>0 得到的 0.00 也要显示成 0.00%
const psiStatus = computed(() => String(core.value?.psiStatus || '').toUpperCase())
const hasResult = computed(() => !!topics.value)
const psiHasValue = computed(() => hasResult.value && !failed.value && psiStatus.value === 'OK' && isNum(core.value?.psi))
const psiText = computed(() => {
  // 卡片固定存在：还没查到结果时显示 —，不让人以为「没有 PSI 这个概念」
  if (!hasResult.value) return '—'
  if (failed.value) return '查询失败'
  if (psiStatus.value === 'ZERO') return 'N/A'
  if (psiStatus.value === 'OK' && isNum(core.value?.psi)) return Number(core.value.psi).toFixed(2)
  return 'UNKNOWN'
})
const psiClass = computed(() => {
  if (failed.value) return 'is-fail'
  return psiHasValue.value ? '' : 'is-na'
})
const psiReason = computed(() => {
  if (failed.value) return '查询失败：不给 0，也不给 N/A'
  return core.value?.psiReason ? String(core.value.psiReason) : ''
})
/** PSI 公式只写一次，卡片提示与文档共用同一串 */
const PSI_FORMULA = 'PSI =（P−N）÷（P+N）×100'

/** 对照区间提示：日期只在筛选旁显示一次，长解释放这里 */
const compareTip = computed(() => {
  const b = baseline.value
  if (!b) return ''
  const status = b.status === 'OK'
    ? '上期为紧邻的等长自然日区间，与本期同数据集、同商品、同平台、同口径。'
    : b.status === 'ZERO'
      ? '上期没有有效评论，只能显示本期值，不把 0 条上期当成「暴涨」。'
      : '上期查询不可用，本期变化不可比。'
  const reasons = b.reasons?.length ? ` ${b.reasons.join('；')}` : ''
  return `${status}最低样本与最小可判差异沿用 ${topics.value?.versions?.policy || 'metric-policy-v1'}。${reasons}`
})

/** 卡片上的短状态：只在不正常时出现，长原因进 tooltip */
function shortState(metricId) {
  // 请求没成功（error 有值）和「查到了但状态 FAILED」是两件事，前者连结果都没有
  if (!hasResult.value) return error.value ? '查询失败' : resolveError.value ? '商品未定位' : ''
  if (failed.value) return '查询失败'
  const status = metricId === 'PSI' ? psiStatus.value : core.value?.status
  if (status === 'FAILED') return '查询失败'
  if (metricId === 'PSI' && status === 'ZERO') return '无正负样本'
  if (metricId === 'N/T' && !isNum(core.value?.total)) return '无有效评论'
  if (status === 'UNKNOWN' && metricId === 'PSI') return '口径不可用'
  return ''
}

/** 差值缺位时的一句话原因（不再重复日期） */
function deltaShort(metricId) {
  // 上面已经用状态行说了「查询失败」，这里不再重复同一句话
  if (shortState(metricId) === '查询失败') return ''
  // 商品都没解析出来时不能写「等待查询」，那会让 404 看起来像还没点按钮
  if (!hasResult.value) {
    if (error.value) return '查询失败'
    return resolveError.value ? '商品未定位' : '等待查询'
  }
  const d = deltaOf(metricId)
  if (!d) return ''
  // 不可判定只给一个破折号：原因统一在对照区间与重点变化条上说一次，
  // 四张卡各写一遍「上期数据不足」只是把同一句话说四遍。
  if (d.verdict === 'UNDETERMINED') return '—'
  if (d.verdict === 'FALSE') return '与上期持平'
  return ''
}

/** PSI 卡片的数值 tooltip：P/N 明细，正文只留一个数 */
/** 对照区间旁的短标签：只在「不给变化结论」时出现，且只说一次 */
const compareTag = computed(() => {
  const st = baseline.value?.status
  if (st === 'ZERO') return '上期无样本'
  if (st === 'UNAVAILABLE') return '上期不可用'
  const ds = deltas.value || []
  if (ds.length && ds.every((d) => d.verdict === 'UNDETERMINED')) return '上期样本不足'
  return ''
})

const psiDetail = computed(() => {
  const c = core.value
  if (!c || !isNum(c.psiPositive) && !isNum(c.psiNegative)) return ''
  return `P ${countText(c.psiPositive)} / N ${countText(c.psiNegative)}`
})

const psiFoot = computed(() => {
  if (!hasResult.value) return '等待查询结果'
  if (failed.value) return '查询失败，不当作 0%'
  if (psiStatus.value === 'ZERO') return 'P+N=0，无可判定样本'
  if (!psiHasValue.value) return 'P/N 聚合不可用，不当作 0%'
  return `P ${countText(core.value?.psiPositive)} / N ${countText(core.value?.psiNegative)}`
})

function fmtTime(v) {
  if (!v) return '—'
  const s = String(v).replace('T', ' ')
  return s.slice(0, 16)
}

// 进度条必须和旁边的数字同源：C÷T（core.confirmedShare），不用另一个字段的覆盖率
const coveragePct = computed(() => {
  const n = Number(core.value?.confirmedShare ?? readiness.value.coverage)
  if (!Number.isFinite(n)) return 0
  return Math.max(0, Math.min(100, Math.round(n)))
})

/** 趋势图：total/negative 柱 + negativeRate 折线（第二轴） */
const trendOption = computed(() => {
  const pts = trend.value.points || []
  if (!pts.length) return null
  const buckets = pts.map((p) => String(p.bucket || '').slice(5))
  const valueOf = (p, key) => (String(p.status || 'OK').toUpperCase() === 'FAILED' ? null : p[key])
  // 风险事件只做日期标记（markLine），不参与任何数值：它不是「评论」也不是「比例」
  const marks = riskDates.value
    .map((d) => buckets.indexOf(String(d).slice(5)))
    .filter((i) => i >= 0)
    .map((i) => ({ xAxis: buckets[i] }))
  return {
    ...chartBase,
    tooltip: { trigger: 'axis' },
    legend: { data: ['评论量', '确认负面', '负面率'], top: 0 },
    grid: { left: 10, right: 14, top: 34, bottom: 6, containLabel: true },
    xAxis: { type: 'category', data: buckets, axisLabel: { hideOverlap: true } },
    yAxis: [
      { type: 'value', name: '条', splitNumber: 4 },
      { type: 'value', name: '%', splitNumber: 4, axisLabel: { formatter: '{value}' } }
    ],
    series: [
      // 评论量做浅色底柱，突出的是负面占比那条线
      { name: '评论量', type: 'bar', barMaxWidth: 22, data: pts.map((p) => valueOf(p, 'total')),
        itemStyle: { color: 'rgba(49, 93, 218, 0.22)' } },
      { name: '确认负面', type: 'bar', barMaxWidth: 18, data: pts.map((p) => valueOf(p, 'negative')),
        itemStyle: { color: 'rgba(220, 38, 38, 0.55)' } },
      {
        name: '负面率',
        type: 'line',
        yAxisIndex: 1,
        smooth: false,
        connectNulls: false,
        symbolSize: 6,
        lineStyle: { width: 2.5, color: '#DC2626' },
        itemStyle: { color: '#DC2626' },
        data: pts.map((p) => valueOf(p, 'negativeRate')),
        markLine: marks.length
          ? {
              silent: true,
              symbol: 'none',
              label: { formatter: '风险', color: '#C2410C', fontSize: 10 },
              lineStyle: { color: '#C2410C', type: 'dashed', width: 1 },
              data: marks
            }
          : undefined
      }
    ]
  }
})

/** 双口径情感：两条横向堆叠条，数值全部取后端（正向/中性/负向/未确认四项同源） */
const sentimentOption = computed(() => {
  const s = sentiment.value
  if (s.status === 'MISSING') return null
  if (!s.confirmedPositive && !s.neutral && !s.confirmedNegative && !s.unconfirmed) return null
  return {
    ...chartBase,
    tooltip: { trigger: 'axis', axisPointer: { type: 'shadow' } },
    legend: { data: ['正向', '中性', '负向', '未确认'], top: 0 },
    grid: { left: 90, right: 20, top: 30, bottom: 10, containLabel: true },
    xAxis: { type: 'value', name: '条' },
    yAxis: { type: 'category', data: ['标签口径', '情感字段口径'] },
    series: [
      {
        name: '正向',
        type: 'bar',
        stack: 'total',
        barMaxWidth: 26,
        itemStyle: { color: semanticColor.positive },
        data: [Number(s.tagPositive) || 0, Number(s.confirmedPositive) || 0]
      },
      {
        name: '中性',
        type: 'bar',
        stack: 'total',
        barMaxWidth: 26,
        itemStyle: { color: semanticColor.neutral },
        // 标签口径没有「中性」这个概念，留 0 而不是硬凑一个数
        data: [0, Number(s.neutral) || 0]
      },
      {
        name: '负向',
        type: 'bar',
        stack: 'total',
        barMaxWidth: 26,
        itemStyle: { color: semanticColor.negative },
        data: [Number(s.tagNegative) || 0, Number(s.confirmedNegative) || 0]
      },
      {
        name: '未确认',
        type: 'bar',
        stack: 'total',
        barMaxWidth: 26,
        itemStyle: { color: semanticColor.unknown },
        data: [0, Number(s.unconfirmed) || 0]
      }
    ]
  }
})

/** 单问题趋势：默认第一名的点，点某个问题后跟到那个问题（后端只给排名第一的逐日点） */
const issueTrendOption = computed(() => {
  const pts = selectedIssue.value?.trend || []
  if (!pts.length) return null
  return {
    ...chartBase,
    legend: { data: ['该问题命中', '该问题负面'], top: 0 },
    grid: { left: 10, right: 14, top: 34, bottom: 6, containLabel: true },
    xAxis: { type: 'category', data: pts.map((p) => String(p.bucket || '').slice(5)), axisLabel: { hideOverlap: true } },
    yAxis: { type: 'value', name: '条', splitNumber: 4 },
    series: [
      { name: '该问题命中', type: 'bar', barMaxWidth: 20, data: pts.map((p) => p.total) },
      { name: '该问题负面', type: 'bar', barMaxWidth: 20, data: pts.map((p) => p.negative) }
    ]
  }
})

/** 平台图：贡献占比柱 + 负面率折线 */
const platformOption = computed(() => {
  const list = platforms.value
  if (!list.length) return null
  return {
    ...chartBase,
    legend: { data: ['贡献占比', '负面率'], top: 0 },
    grid: { left: 10, right: 14, top: 34, bottom: 6, containLabel: true },
    xAxis: { type: 'category', data: list.map((p) => p.platform), axisLabel: { hideOverlap: true } },
    yAxis: [
      { type: 'value', name: '%', splitNumber: 4 },
      { type: 'value', name: '%', splitNumber: 4 }
    ],
    series: [
      { name: '贡献占比', type: 'bar', barMaxWidth: 26, data: list.map((p) => p.contribution) },
      { name: '负面率', type: 'line', yAxisIndex: 1, symbolSize: 6, data: list.map((p) => p.negativeRate) }
    ]
  }
})

/** 商品解析：歧义/未找到时把候选留在页面上，不替用户选 */
async function resolveCurrent() {
  const value = String(filters.value || '').trim()
  if (!value) {
    resolution.value = null
    resolveError.value = '先填写要解析的商品值（系列名 / SPU / SKU / 别名）'
    return null
  }
  resolving.value = true
  resolveError.value = ''
  try {
    const data = await queryApi.resolve({
      kind: filters.kind,
      value,
      datasetKey: filters.datasetKey || dataset.value?.datasetKey
    })
    resolution.value = data?.resolution || null
    return resolution.value
  } catch (e) {
    if (e?.canceled) return null
    resolution.value = e.payload?.resolution || null
    resolveError.value = e.message || '商品解析失败'
    return resolution.value
  } finally {
    resolving.value = false
  }
}

function pickCandidate(sku) {
  filters.kind = 'SKU'
  filters.value = sku
  load()
}

function onFilter(next) {
  dateSelected ||= next.from !== filters.from || next.to !== filters.to
  Object.assign(filters, next)
  load()
}

/** 重置 = 回到「当前数据集 · 全部商品 · 全部平台 · 推荐日期」，不挑第一个 SKU */
function resetFilters() {
  dateSelected = false
  const fresh = defaultFilters({ datasetKey: filters.datasetKey, ...datasetDefaultWindow(dataset.value) })
  Object.assign(filters, fresh)
  resolution.value = null
  resolveError.value = ''
  drilledFromAll.value = false
  load()
}

/** 点排行里的商品：明确切到该 SKU，保留数据集/平台/日期 */
function drillSku(sku) {
  drilledFromAll.value = true
  filters.kind = 'SKU'
  filters.value = String(sku || '')
  load()
}

/** 返回全部商品：日期与平台保留，商品范围恢复全局 */
function backToAll() {
  drilledFromAll.value = false
  filters.kind = 'ALL'
  filters.value = ''
  load()
}

const RANKING_STATUS = {
  OK: { text: '可比较', type: 'success' },
  LOW_SAMPLE: { text: '样本不足', type: 'warning' },
  NO_BASELINE: { text: '上期无基线', type: 'info' },
  NO_CURRENT: { text: '本期无数据', type: 'info' },
  ZERO: { text: '上期 0 条', type: 'info' }
}

function rankingText(status) {
  return RANKING_STATUS[status]?.text || status || '—'
}

function rankingTagType(status) {
  return RANKING_STATUS[status]?.type || 'info'
}

async function load() {
  const value = String(filters.value || '').trim()
  // 全部商品没有「值」可填：这里必须有分支，否则默认范围连第一次查询都发不出去
  if (!isAllProducts(filters) && !value) {
    topics.value = null
    lastFailed.value = false
    // 单品/系列/别名仍必须给值：这里直接说清楚，不要让页面停在静默的空白上
    error.value = '请填写商品口径的值，或把商品口径切到「全部商品」'
    return
  }
  const my = ++epoch
  if (controller) controller.abort()
  controller = new AbortController()
  loading.value = true
  error.value = ''
  try {
    const body = buildQueryRequest(
      { ...filters, datasetKey: filters.datasetKey || dataset.value?.datasetKey },
      { compare: true }
    )
    const data = await queryApi.topics(body, { signal: controller.signal })
    if (my !== epoch) return
    topics.value = data
    lastFailed.value = false
    // 原评论抽屉的范围基准：只有成功返回过，才知道图上是哪一份范围
    submittedQuery.value = body
    // 范围变了，旧选中日期不属于新图，留着会让人从旧日期打开评论
    selectedDay.value = ''
    selectedDayNegative.value = false
    // 记住提交时的选择：摘要据此判断「待查询」与「已生效」是否已经不同
    submittedScope.value = pendingScopeText.value
    resolution.value = data?.resolution || null
    resolveError.value = ''
    // 平台选项随实际数据补齐（下拉里才能选到真实平台）
    const next = new Set([...platformOptions.value, ...(data?.platforms || []).map((p) => p.platform)])
    platformOptions.value = [...next].filter(Boolean)
  } catch (e) {
    if (my !== epoch) return
    if (e?.canceled) return
    error.value = e.message || '专题查询失败（当前未把失败显示成 0）'
    topics.value = null
    lastFailed.value = true
    // 失败时清掉上一次的解析结果：否则页面还挂着「已定位 SKU 命中 …」，看起来像查成功了
    resolution.value = null
  } finally {
    if (my === epoch) loading.value = false
  }
}

function gotoRisk() {
  router.push({
    path: '/risk',
    query: { from: filters.from, to: filters.to, sku: filters.value || undefined }
  })
}

function gotoAnalysis(sku) {
  router.push({
    path: '/analysis',
    query: {
      sku: sku || undefined,
      series: sku ? undefined : (filters.kind === 'SERIES' ? filters.value : undefined),
      from: filters.from,
      to: filters.to
    }
  })
}

/** 风险事件日期：用于趋势图竖线标记（只标日期，不参与任何数值计算） */
const riskDates = computed(() => {
  const days = new Set()
  for (const r of riskRecords.value) {
    const raw = r.createdAt || r.created_at || r.time
    if (raw) days.add(String(raw).slice(0, 10))
  }
  return [...days].sort()
})

/** 点击问题：同屏下钻到证据，不再跳走（保留返回总览） */
function onIssueClick(row) {
  openDrill({ type: 'issue', tagId: row.tagId, label: row.name })
}

/** 点击趋势某一天：按这一天的同一 scope 查证据 */
function onTrendClick(payload) {
  if (!payload || payload.dataIndex === undefined) return
  const point = (trend.value.points || [])[payload.dataIndex]
  if (!point?.bucket) return
  // 从「负面」系列点进来才标只看负面；点总量柱不能替用户加上负面条件
  selectedDay.value = String(point.bucket).slice(0, 10)
  selectedDayNegative.value = /负面/.test(String(payload.seriesName || ''))
  // 点一天只更新「查看原评论 · 某天」这个入口，不再顺带打开同屏证据表：
  // 两个面板同时出现会让人分不清哪块是主路径（同屏证据表保留给「点日期查看当天评论」和问题行）
  return
  openDrill({ type: 'day', date: String(point.bucket).slice(0, 10), label: String(point.bucket).slice(0, 10) })
}

function onPlatformClick(row) {
  openDrill({ type: 'platform', platform: row.platform, label: row.platform })
}

function openDrill(next) {
  drill.type = next.type
  drill.date = next.date || ''
  drill.tagId = next.tagId ?? null
  drill.platform = next.platform || ''
  drill.label = next.label || ''
  loadDrillEvidence()
}

/** 数据质量详情抽屉：版本 / 请求 / 水位 / 修订集中在这，页面正文不再铺技术字段 */
const qualityOpen = ref(false)
const detailRows = computed(() => [
  { label: '数据口径版本', value: topics.value?.versions?.metricContract },
  { label: '比较策略版本', value: topics.value?.versions?.policy },
  { label: '本次请求 ID', value: topics.value?.requestId },
  { label: '结果版本', value: core.value?.resultVersion },
  { label: '就绪修订', value: readiness.value?.revision },
  { label: '数据水位', value: fmtTime(topics.value?.trend?.watermark) },
  { label: '对照区间', value: baseline.value ? `${baseline.value.from} ~ ${baseline.value.to}（${baseline.value.days} 天）` : '' },
  { label: '索引', value: (topics.value?.indexView?.targets || []).join(', ') || topics.value?.indexView?.pattern }
])

async function copyDetail() {
  const lines = detailRows.value.map((r) => `${r.label}: ${r.value || '—'}`)
  if (readiness.value?.reasons?.length) lines.push(`就绪判定依据: ${readiness.value.reasons.join('；')}`)
  const text = lines.join('\n')
  try {
    await navigator.clipboard.writeText(text)
    ElMessage.success('已复制')
  } catch (e) {
    ElMessage.warning('复制失败，请手动选择文本')
  }
}

/** 趋势右上角动作：没有具体日期时落到最近一个有点且有数据的日期 */
/**
 * 三个「查看原评论」入口共用：范围一律取**最后一次成功查询**的看板请求体，
 * 不取当前表单（表单改了没查询时，点旧图表要按旧图表看）。
 */
function openComments(extra = {}) {
  if (!topics.value || !submittedQuery.value) {
    ElMessage.warning('先让看板查询成功一次，再看原评论')
    return
  }
  commentScope.value = {
    query: submittedQuery.value,
    day: '',
    tagId: null,
    tagLabel: '',
    platform: '',
    negativeOnly: true,
    ...extra
  }
  commentOpen.value = true
}

/** 重点变化入口：沿用看板范围 + 当前最需要看的负面问题标签 */
/** 单个变化条目的入口：负面类指标（N / N/T / PSI）用负面证据口径，其余按该指标口径看 */
function openMetricComments(change) {
  const negative = ['N', 'N/T', 'PSI'].includes(String(change?.metricId || ''))
  openComments({ negativeOnly: negative, label: change?.label || '' })
}

function openPrimaryIssueComments() {
  const issue = primaryIssue.value
  if (!issue) {
    ElMessage.info('当前范围没有负面问题可下钻')
    return
  }
  openComments({ tagId: issue.tagId, tagLabel: issue.name })
}

function openDayComments() {
  if (!selectedDay.value) {
    ElMessage.info('先在趋势上点一天')
    return
  }
  openComments({
    day: selectedDay.value,
    negativeOnly: selectedDayNegative.value,
    label: `${selectedDay.value}${selectedDayNegative.value ? ' · 负面' : ''}`
  })
}

function drillLatest() {
  const points = (trend.value.points || []).filter((p) => p.total !== null && p.total !== undefined)
  const last = points[points.length - 1]
  if (!last?.bucket) return
  const day = String(last.bucket).slice(0, 10)
  openDrill({ type: 'day', date: day, label: day })
}

function resetDrill() {
  drill.type = ''
  drill.date = ''
  drill.tagId = null
  drill.platform = ''
  drill.label = ''
  drillEvidence.value = null
  drillError.value = ''
}

/** 证据查询：范围 = 页面筛选 ∩ 下钻条件，走 L6 同一接口与访问校验 */
async function loadDrillEvidence() {
  if (!drill.type) return
  drillLoading.value = true
  drillError.value = ''
  try {
    const day = drill.date
    const platforms = drill.platform ? [drill.platform] : filters.platforms
    const body = {
      query: buildQueryRequest(
        { ...filters, datasetKey: filters.datasetKey || dataset.value?.datasetKey,
          from: day || filters.from, to: day ? shiftDay(day, 1) : filters.to,
          platforms },
        { compare: false }
      ),
      metricId: 'N',
      tagIds: drill.tagId === null ? [] : [drill.tagId],
      page: 1,
      size: 10
    }
    drillEvidence.value = await queryApi.evidence(body)
  } catch (e) {
    if (e?.canceled) return
    drillEvidence.value = null
    drillError.value = e.message || '证据查询失败'
  } finally {
    drillLoading.value = false
  }
}

/** 深链接：sku / series / spu / alias / 日期 / 平台 */
function applyRouteQuery() {
  const q = route.query || {}
  const read = (k) => (typeof q[k] === 'string' ? q[k] : '')
  let touched = false
  // 显式全局链接（例如排行页/报告里的「查看全盘」）：没有商品参数时按全部商品打开
  if (!read('sku') && !read('spu') && !read('series') && !read('alias')
      && String(read('scope') || '').toUpperCase() === 'ALL') {
    filters.kind = 'ALL'
    filters.value = ''
    touched = true
  }
  for (const kind of ['sku', 'spu', 'series', 'alias']) {
    const v = read(kind)
    if (v) {
      filters.kind = kind.toUpperCase()
      filters.value = v
      touched = true
      break
    }
  }
  const from = read('from') || read('startDate')
  const to = read('to') || read('endDate')
  if (from && to) {
    dateSelected = true
    filters.from = from.slice(0, 10)
    // 深链接的 endDate 是「含」，请求是「不含」，所以要 +1 天
    filters.to = shiftDay(to.slice(0, 10), 1)
    touched = true
  }
  if (read('datasetKey')) filters.datasetKey = read('datasetKey')
  const plats = read('platforms')
  if (plats) {
    filters.platforms = plats.split(',').map((s) => s.trim()).filter(Boolean)
    touched = true
  }
  return touched
}

function shiftDay(s, n) {
  const [y, m, d] = String(s).split('-').map(Number)
  const date = new Date(y, (m || 1) - 1, d || 1)
  date.setDate(date.getDate() + n)
  return `${date.getFullYear()}-${String(date.getMonth() + 1).padStart(2, '0')}-${String(date.getDate()).padStart(2, '0')}`
}

/**
 * 默认口径：全部商品。
 *
 * 不再「先试星耀系列、解析不到就用第一个 SKU」——那是替用户缩小范围：
 * 打开舆情监控看到的应该是当前数据集的全盘数字，不是某个系列的数字。
 * 深链接带来的 sku/series/spu/alias 仍然优先（预警、报告、证据跳过来必须落地到指定商品）。
 */
async function bootstrap() {
  const opts = await dimensionApi.filters().catch(() => null)
  if (opts) {
    skuOptions.value = opts.skus || []
    platformOptions.value = (opts.channels || []).map((c) => c.name).filter(Boolean)
  }
  const fromQuery = applyRouteQuery()
  // 深链接指定了商品才解析；默认范围不需要「解析」这一步，商品全集由后端解析
  if (fromQuery && filters.value && !isAllProducts(filters)) {
    await resolveCurrent()
  }
  if (!dateSelected) Object.assign(filters, datasetDefaultWindow(dataset.value))
  await load()
}

watch(
  () => route.query,
  () => {
    if (applyRouteQuery()) load()
  }
)

// 整份替换（不是合并）：切到没有商品的页面时必须清掉上一个页面遗留的 sku/日期
watch(
  () => [filters.datasetKey, filters.kind, filters.value, filters.from, filters.to, filters.platforms],
  () => {
    askStore.replaceScope({
      datasetKey: filters.datasetKey || dataset.value?.datasetKey,
      sku: filters.kind === 'SKU' ? String(filters.value || '') : '',
      from: filters.from || '',
      // 看板请求的 to 是「不含」；问答范围按「含首尾」，这里退一天
      to: filters.to ? shiftDay(filters.to, -1) : '',
      platforms: filters.platforms
    })
  },
  { immediate: true, deep: true }
)

watch(dataset, (d) => {
  if (d?.datasetKey) {
    // ① 切换数据集必须重新查询，不能仅换页头却保留上一份图表。
    const changed = filters.datasetKey !== d.datasetKey
    filters.datasetKey = d.datasetKey
    // ② 数据集元数据可能晚于页面挂载。只更新仍处在默认模式的日期。
    const window = datasetDefaultWindow(d)
    const changedWindow = !dateSelected && (filters.from !== window.from || filters.to !== window.to)
    if (changedWindow) Object.assign(filters, window)
    if (changed || changedWindow || !topics.value) load()
  }
})

onMounted(bootstrap)
onBeforeUnmount(() => {
  epoch += 1
  if (controller) controller.abort()
  controller = null
})
</script>

<style scoped>
/* 变化配色：变差红、变好绿、不可判灰——不用「涨红跌绿」那套 */
.is-good { color: #16a34a; }
.is-bad { color: #dc2626; }
.is-flat { color: #6b7280; }
.is-na { color: #9aa3b2; }

/* 重点变化条：默认低调，命中时才用橙色描边吸引注意 */
/* 范围摘要：已生效（服务端回执）与待查询（页面当前选择）必须能一眼分开 */
.scope-bar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  padding: 8px 14px;
  margin-bottom: 12px;
  background: #f7f9fc;
  border: 1px solid var(--eagle-border);
  border-radius: 8px;
  font-size: 13px;
  color: #1f2937;
}
.scope-bar__label { color: #6b7280; }
.scope-bar__pending {
  color: #d97706;
  cursor: pointer;
  text-decoration: underline dotted;
}
/* 排行说明：CURRENT_ONLY / 截断必须是正文，不能只藏在 tooltip 里 */
.ranking-note {
  padding: 6px 4px 2px;
  font-size: 12px;
  color: #6b7280;
}
.ranking-note.is-warn { color: #c2410c; }

.change-strip {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 12px 16px;
  margin-bottom: 14px;
  background: #fff;
  border: 1px solid var(--eagle-border);
  border-left: 3px solid #4cbad9;
  border-radius: 8px;
}
.change-strip.is-quiet { border-left-color: #d6dbe6; }
.change-strip__title {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
  font-weight: 600;
  color: #1f2937;
}
.change-strip__cta { margin-left: 4px; }
.change-strip__items { display: flex; flex-wrap: wrap; gap: 8px; }
.change-chip {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 10px;
  font-size: 12.5px;
  background: #fdf6ec;
  border: 1px solid #f6dfc0;
  border-radius: 6px;
}
.change-chip__label { font-weight: 600; color: #7c4a03; }
.change-chip__delta { font-weight: 600; }
.change-chip__driver { color: #b45309; }
.change-strip__empty { font-size: 12.5px; color: #6b7280; }

.metric-card__delta {
  margin-top: 4px;
  font-size: 12px;
  font-weight: 500;
}

/* 短状态：只在无样本/查询失败时出现，长原因进提示 */
.metric-card__state {
  margin-top: 2px;
  font-size: 11.5px;
  color: #8a93a4;
}

/* 对照区间：全页只出现一次，卡片不再重复日期 */
.compare-range {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin: -4px 0 10px;
  font-size: 12.5px;
  color: #4b5563;
}
.compare-range__label {
  padding: 2px 8px;
  color: #315dda;
  background: rgba(49, 93, 218, 0.08);
  border-radius: 10px;
}

/* 可点击的图内动作：外观像链接，仍是真 button（键盘可聚焦） */
.link-hint {
  padding: 0 2px;
  font-size: 12px;
  color: #315dda;
  background: transparent;
  border: 0;
  cursor: pointer;
}
.link-hint:hover { text-decoration: underline; }
.link-hint:focus-visible { outline: 2px solid rgba(49, 93, 218, 0.35); outline-offset: 1px; }

/* 整行可点：光标与悬停高亮要能看出来，否则「点行看评论」只是说明文字 */
.drill-table .el-table__row { cursor: pointer; }
.drill-table .el-table__row:hover .issue-cell > span:first-child { color: #315dda; text-decoration: underline; }

.drill-foot {
  display: flex;
  align-items: center;
  gap: 4px;
  padding-top: 6px;
  font-size: 12px;
  color: #6b7280;
}

/* 详情抽屉 */
.detail-list { display: flex; flex-direction: column; gap: 10px; }
.detail-row { display: flex; gap: 10px; font-size: 12.5px; }
.detail-row__label { flex: 0 0 104px; color: #6b7280; }
.detail-row__value {
  flex: 1;
  color: #111827;
  word-break: break-all;
  font-variant-numeric: tabular-nums;
}
.detail-block { margin-top: 6px; font-size: 12.5px; }
.detail-block ul { margin: 6px 0 0; padding-left: 18px; color: #374151; }
.detail-block li { line-height: 1.6; }

.issue-cell { display: flex; flex-direction: column; line-height: 1.25; }
.issue-cell__rate { font-size: 11px; color: #8a93a4; }

.drill-meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin-bottom: 8px;
}

/* 首屏四卡：PSI / 有效评论 / 确认负面 / 负面占比 */
/* auto-fit 按容器宽度排：浮窗停靠、窗口变窄时自动变 2×2，不会把卡片压成竖排文字 */
.metric-grid--core {
  grid-template-columns: repeat(auto-fit, minmax(232px, 1fr));
}
@media (max-width: 900px) {
  .metric-grid--core { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
.metric-card__value.is-na,
.metric-card__value.is-fail {
  color: #9aa3af;
  font-size: 20px;
}
.metric-card__value.is-fail {
  color: var(--eagle-bad);
  font-size: 18px;
}
.quality {
  display: flex;
  flex-direction: column;
  gap: 10px;
  font-size: 13px;
}
.quality__row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}
.quality__label {
  width: 96px;
  flex-shrink: 0;
  font-size: 12.5px;
  color: #7b8494;
}
.quality__reasons {
  padding-top: 8px;
  border-top: 1px dashed var(--eagle-border);
}
.quality__reasons ul {
  margin: 6px 0 0;
  padding-left: 18px;
  font-size: 12.5px;
  line-height: 1.7;
  color: #4b5563;
}
.sent-summary {
  display: flex;
  flex-wrap: wrap;
  gap: 18px;
  padding: 8px 2px 0;
}
.sent-summary__item {
  display: flex;
  align-items: baseline;
  gap: 6px;
  font-size: 12.5px;
  color: var(--eagle-text-2);
}
.sent-summary__item b {
  font-size: 18px;
  color: #1f2937;
}
.sent-summary__item b.is-good {
  color: var(--eagle-good);
}
.sent-summary__item b.is-bad {
  color: var(--eagle-bad);
}
.sent-summary__label {
  color: #7b8494;
}
.risk-head {
  display: flex;
  align-items: baseline;
  gap: 8px;
  margin-bottom: 8px;
}
.risk-head__num {
  font-size: 28px;
  font-weight: 700;
  color: var(--eagle-orange);
  letter-spacing: -0.5px;
}
.risk-head__label {
  font-size: 12.5px;
  color: var(--eagle-text-2);
}
.readiness {
  display: flex;
  flex-direction: column;
  gap: 12px;
  font-size: 13px;
}
.readiness__row {
  display: flex;
  align-items: center;
  gap: 10px;
}
.readiness__label {
  width: 76px;
  color: #7b8494;
  font-size: 12.5px;
  flex-shrink: 0;
}
.readiness__reasons {
  border-top: 1px dashed var(--eagle-border);
  padding-top: 10px;
}
.readiness__reasons ul {
  margin: 6px 0 0;
  padding-left: 18px;
  color: #4b5563;
  line-height: 1.7;
  font-size: 12.5px;
}
.chart-note {
  font-size: 12px;
  color: #7b8494;
  margin-top: 8px;
  line-height: 1.6;
}
.muted {
  color: #8a93a3;
  font-size: 12px;
}
</style>
