import {test} from 'node:test'; import assert from 'node:assert/strict';
import {normalizeAnswer} from '../src/utils/answer.mjs';
import {visibleMetrics, hiddenMetricCount} from '../src/utils/metrics.mjs';
import {datasetLabel, scopeShortDate, scopeShortText} from '../src/utils/askScope.mjs';

// 历史记录里的回执多一层 answer.answer：不往下走这一层，回放的卡片只剩一行文本
test('history receipt nested answer keeps conclusion, impact, actions, evidence', () => {
  const stored = {
    answer: {
      requestId: 'req-1',
      answer: {
        conclusion: '差评率 33.33%',
        impact: '若不处理，差评会继续集中在安装环节',
        causes: ['安装延误', '客服响应慢'],
        actions: [{priority: 'P0', owner: '售后', text: '回访安装超时订单'}],
        evidencePoints: ['共 9 条评论，差评 3 条'],
        metrics: {psi: 33.33, T: 9, unknownField: 'unknown'}
      }
    }
  };
  const v = normalizeAnswer(stored);
  assert.equal(v.conclusion, '差评率 33.33%');
  assert.deepEqual(v.sections.map((s) => s.title), ['影响', '可能原因', '建议']);
  assert.match(v.sections[2].text, /P0 · 售后：回访安装超时订单/);
  assert.equal(v.evidence.length, 1);
  assert.equal(v.evidence[0].text, '共 9 条评论，差评 3 条');
  // unknown 不能冒充指标值
  assert.deepEqual(v.metrics.map((m) => m.metricId), ['psi', 'T']);
});

// 实时链路的扁平回执必须保持原样，别被历史兼容逻辑改坏
test('live payload draws L6 daily points and does not invent a rate', () => {
  const live = {
    answer: { conclusion: '评论 8 条', chartData: null, tagStats: [] },
    trusted: {
      chartSeries: [{
        type: 'line',
        title: '逐日评论量（L6 同范围口径）',
        points: [
          { date: '2026-11-24', total: 5, negative: 2 },
          { date: '2026-11-25', total: 3, negative: 1 }
        ]
      }]
    }
  };
  const v = normalizeAnswer(live);
  assert.equal(v.charts.length, 1);
  assert.deepEqual(v.charts[0].categories, ['11-24', '11-25']);
  assert.deepEqual(v.charts[0].series[0], { name: '评论量', data: [5, 3] });
  assert.deepEqual(v.charts[0].series[1], { name: '负面评论', data: [2, 1] });
  assert.equal(v.charts[0].unit, '条');
});

test('history receipt keeps trend chart and turns tag share into a pie', () => {
  const stored = {
    answer: {
      answer: {
        conclusion: '差评集中在包装',
        chartData: {
          type: 'line', title: '差评率走势', unit: '%', dualAxis: true, countUnit: '条',
          categories: ['11-24', '11-25'],
          series: [{ name: '差评率', data: [10, null] }, { name: '负面评论数', data: [2, 0] }]
        },
        evidence: {
          charts: [{
            type: 'bar', title: '问题商品 Top3（按差评率）', unit: '%',
            categories: ['精华A', '口红B'],
            series: [{ name: '差评率', data: [8, 21] }]
          }]
        },
        tagStats: [{ tagName: '包装', sharePct: 60 }, { tagName: '气味', sharePct: 40 }]
      },
      trusted: { chartSeries: [], missingData: [] }
    }
  };
  const v = normalizeAnswer(stored);
  assert.deepEqual(v.charts.map((c) => c.title), ['差评率走势', '问题商品 Top3（按差评率）', '差评标签占比']);
  assert.equal(v.charts[0].dualAxis, true);
  assert.equal(v.charts[2].type, 'pie');
  assert.deepEqual(v.charts[2].series[0].data, [60, 40]);
});

test('scope mismatch does not paint the discarded engine chart', () => {
  const stored = {
    answer: {
      conclusion: '口径已切到 L6',
      chartData: {
        type: 'line', title: '旧窗口走势', unit: '%',
        categories: ['11-19'], series: [{ name: '差评率', data: [50] }]
      },
      tagStats: [{ tagName: '包装', sharePct: 100 }]
    },
    trusted: {
      chartSeries: [],
      missingData: ['图表与证据来自不同的查询窗口，已丢弃：数字与范围以 L6 冻结口径为准']
    }
  };
  const v = normalizeAnswer(stored);
  assert.deepEqual(v.charts, []);
});

test('flat live payload keeps sections array and metrics array', () => {
  const live = {answer: {conclusion: '成立', sections: [{title: '影响', text: 'x'}], metrics: [{metricId: 'PSI', name: '情感指数', value: 52.38}], evidence: [{text: 'e1'}]}};
  const v = normalizeAnswer(live);
  assert.equal(v.conclusion, '成立');
  assert.deepEqual(v.sections, [{title: '影响', text: 'x'}]);
  assert.equal(v.metrics.length, 1);
  assert.equal(v.evidence[0].text, 'e1');
});

test('visibleMetrics puts named metrics first and caps at limit', () => {
  const list = [
    {metricId: 'T', value: 42},
    {metricId: 'PSI', name: '情感指数', value: 52.38},
    {metricId: 'N', value: 10},
    {metricId: 'X', value: 'unknown'}
  ];
  const shown = visibleMetrics(list, false, 2);
  assert.equal(shown.length, 2);
  assert.equal(shown[0].metricId, 'PSI');
  assert.equal(hiddenMetricCount(list, 2), 1); // T/N 去掉 unknown 后共 3 个
  assert.equal(visibleMetrics(list, true).length, 3);
});

test('scope short label uses dataset display name and compact dates', () => {
  assert.equal(datasetLabel('ds:美妆:official'), '美妆 · 正式数据');
  assert.equal(datasetLabel(''), '未指定数据集');
  assert.equal(scopeShortDate({from: '2026-11-19', to: '2026-11-25'}), '11 月 19–25 日');
  assert.equal(scopeShortDate({from: '2026-11-19', to: '2026-11-19'}), '11 月 19 日');
  assert.equal(scopeShortDate({from: '2026-11-19', to: '2026-12-02'}), '11 月 19 日 – 12 月 2 日');
  const text = scopeShortText({datasetKey: 'ds:美妆:official', skus: ['9601'], from: '2026-11-19', to: '2026-11-25'});
  assert.equal(text, '美妆 · 正式数据 · SKU 9601 · 11 月 19–25 日');
  // 没有数据集时不编一行假的「未指定数据集」，只留商品和日期
  assert.equal(scopeShortText({skus: []}), '全部商品 · 未限日期');
});

// Harness 结构化 quotes 必须进入证据卡；与 evidence 重复时按 commentId 去重
test('harness quotes are normalized, deduped and keep demo label', () => {
  const receipt = {
    demoSource: true,
    answer: {
      answer: {
        conclusion: '物流问题',
        evidence: [{ commentId: 5236, content: '物流太慢', sku: 'A', platform: '京东' }],
        quotes: [
          { commentId: 5236, content: '物流太慢', sku: 'A', platform: '京东' },
          { commentId: 5235, content: '包装破损', sku: 'A', platform: '天猫', publishTime: '2026-11-12T10:00:00' }
        ]
      }
    }
  };
  const v = normalizeAnswer(receipt);
  assert.equal(v.demoSource, true);
  assert.equal(v.evidence.length, 2);
  assert.equal(v.evidence[0].commentId, 5236);
  assert.equal(v.evidence[1].content, '包装破损');
  assert.equal(v.evidence[1].text, '包装破损');
});

// 老记录只有 evidencePoints 字符串，仍要兼容
test('legacy evidencePoints strings still render', () => {
  const v = normalizeAnswer({ answer: { answer: { evidencePoints: ['共 9 条评论'] } } });
  assert.equal(v.evidence.length, 1);
  assert.equal(v.evidence[0].text, '共 9 条评论');
});

// 部分交付：不能显示为“已完成”，未交付项要透出
test('partial delivery keeps status and missing items', () => {
  const v = normalizeAnswer({
    partial: true,
    deliveryStatus: 'PARTIAL',
    answer: { answer: { conclusion: '趋势已交付，归因未完成', missingItems: ['归因未完成'] } }
  })
  assert.equal(v.partial, true);
  assert.equal(v.deliveryStatus, 'PARTIAL');
  assert.deepEqual(v.missingItems, ['归因未完成']);
})

// 日报入口必须绑定已确认范围，不能被“今日”覆盖
test('reportScopeOf binds confirmed message range and explicit dates', async () => {
  const { reportScopeOf, reportQuestion } = await import('../src/utils/reportScope.mjs');
  const scope = reportScopeOf({
    requestId: 'r-1',
    confirmedScope: { datasetKey: 'ds:美妆:demo', skus: ['演示护肤精华A'], from: '2026-11-07', to: '2026-11-13', platforms: ['京东'] }
  }, {});
  assert.deepEqual(scope, {
    datasetKey: 'ds:美妆:demo',
    sku: '演示护肤精华A',
    skus: ['演示护肤精华A'],
    from: '2026-11-07',
    to: '2026-11-13',
    platforms: ['京东']
  });
  assert.equal(reportQuestion(scope), '基于 2026-11-07 至 2026-11-13 的分析生成日报');
  assert.equal(reportScopeOf({ requestId: 'r-2', confirmedScope: { datasetKey: 'ds:美妆:demo', skus: ['A'], from: '2026-11-07' } }, {}), null);
})
