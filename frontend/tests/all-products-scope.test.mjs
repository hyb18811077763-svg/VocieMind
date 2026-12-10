/**
 * 舆情监控默认范围：全部商品。
 *
 * 守三条：
 *  1. 不传商品字段时默认就是「全部商品」，不是某个系列或首个 SKU；
 *  2. 「全部商品」必须带 scopeMode=ALL_PRODUCTS 发出去，不能靠「少传字段」表达（后端会 400）；
 *  3. 单品/系列仍按四选一，不误带 scopeMode。
 */
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { buildQueryRequest, defaultFilters, isAllProducts, scopeLabel } from '../src/utils/query.mjs'

test('默认筛选是全部商品 + 近 7 个完整自然日 + 全部平台', () => {
  const f = defaultFilters()
  assert.equal(f.kind, 'ALL')
  assert.equal(f.value, '')
  assert.deepEqual(f.platforms, [])
  assert.ok(f.from && f.to, '默认时间窗必须给出')
  assert.equal(isAllProducts(f), true)
})

test('全部商品请求带 scopeMode，且不带任何单品字段', () => {
  const q = buildQueryRequest({ ...defaultFilters(), from: '2026-11-19', to: '2026-11-26', datasetKey: 'ds:美妆:official' })
  assert.equal(q.scopeMode, 'ALL_PRODUCTS')
  assert.equal(q.sku, undefined)
  assert.equal(q.spu, undefined)
  assert.equal(q.series, undefined)
  assert.equal(q.alias, undefined)
  assert.equal(q.datasetKey, 'ds:美妆:official')
  assert.equal(q.from, '2026-11-19')
  assert.equal(q.to, '2026-11-26')
})

test('单品/系列请求不带 scopeMode（兼容既有入口）', () => {
  const sku = buildQueryRequest({ kind: 'SKU', value: '9601', from: '2026-11-19', to: '2026-11-26' })
  assert.equal(sku.sku, '9601')
  assert.equal(sku.scopeMode, undefined)

  const series = buildQueryRequest({ kind: 'SERIES', value: '星耀系列', from: '2026-11-19', to: '2026-11-26' })
  assert.equal(series.series, '星耀系列')
  assert.equal(series.scopeMode, undefined)
  assert.equal(series.sku, undefined)
})

test('范围标签：全部商品 / SKU / 系列 各自说清', () => {
  assert.equal(scopeLabel({ kind: 'ALL' }), '全部商品')
  assert.equal(scopeLabel({ kind: 'SKU', value: '9601' }), 'SKU 9601')
  assert.equal(scopeLabel({ kind: 'SERIES', value: '星耀系列' }), '系列「星耀系列」')
  // 选了单品却没填值：不能显示成「全部商品」
  assert.equal(scopeLabel({ kind: 'SKU', value: '' }), '未选商品')
  assert.equal(isAllProducts({ kind: 'SKU', value: '9601' }), false)
})

test('数据集推荐的末日包含当天，转换为查询的排他结束日', async () => {
  const { datasetDefaultWindow } = await import('../src/utils/query.mjs')
  assert.deepEqual(datasetDefaultWindow({
    defaultStartDate: '2026-11-25', defaultEndDate: '2026-11-26'
  }), { from: '2026-11-25', to: '2026-11-27' })
  assert.deepEqual(datasetDefaultWindow({
    defaultStartDate: '2026-12-31', defaultEndDate: '2026-12-31'
  }), { from: '2026-12-31', to: '2027-01-01' })
})
