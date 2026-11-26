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
