import test from 'node:test'
import assert from 'node:assert/strict'
import { datasetScopeOptions, resolveDatasetScope } from '../src/utils/datasetScope.mjs'

// ① 行业切换后，筛选选项和实际请求范围必须一致。
test('电商数据集生成电商选项', () => {
  assert.deepEqual(datasetScopeOptions('电商').map(x => x.value), ['ds:电商:official', 'ds:电商:demo'])
})
// ② 旧浏览器缓存不能让新电商库继续查询美妆范围。
test('行业变化时迁移旧范围并保留演示域', () => {
  assert.equal(resolveDatasetScope('电商', 'ds:美妆:official'), 'ds:电商:official')
  assert.equal(resolveDatasetScope('电商', 'ds:美妆:demo'), 'ds:电商:demo')
})
// ③ 非法或缺失范围退回当前行业的官方域，保留合法选择。
test('保留有效范围并拒绝非法缓存', () => {
  assert.equal(resolveDatasetScope('电商', 'ds:电商:demo'), 'ds:电商:demo')
  assert.equal(resolveDatasetScope('电商', 'invalid'), 'ds:电商:official')
  assert.equal(resolveDatasetScope('美妆', ''), 'ds:美妆:official')
})
