/**
 * 「查看原评论」抽屉 / 评论搜索跳转的范围一致性。
 *
 * 这里锁死的是最容易漂的几处：
 *  - 单日必须 from=day、to=day+1（L6 证据左闭右开），搜索页 endDate=day（bizDate 闭区间）；
 *  - 全部商品会话不许偷偷塞 sku，单品会话必须把 sku 带过去；
 *  - 负面入口用 metricId=N（后端推 sentiment=-1），看全部用 T；
 *  - 平台收窄优先于看板的多平台。
 */
import { test } from 'node:test'
import assert from 'node:assert/strict'
import {
  buildEvidenceRequest,
  buildSearchQuery,
  drawerErrorMessage,
  scopeChips,
  shiftDay
} from '../src/utils/commentScope.mjs'

const globalQuery = {
  datasetKey: 'ds:美妆:official',
  scopeMode: 'ALL_PRODUCTS',
  from: '2026-11-19',
  to: '2026-11-26',
  platforms: []
}
const skuQuery = {
  datasetKey: 'ds:美妆:official',
  sku: '9601',
  from: '2026-11-19',
  to: '2026-11-26',
  platforms: []
}

test('shiftDay 跨月跨年不跑偏', () => {
  assert.equal(shiftDay('2026-11-30', 1), '2026-12-01')
  assert.equal(shiftDay('2026-12-31', 1), '2027-01-01')
  assert.equal(shiftDay('2026-11-01', -1), '2026-10-31')
})

test('全局范围：证据请求保留 ALL_PRODUCTS 且不带 sku', () => {
  const body = buildEvidenceRequest({ query: globalQuery, negativeOnly: true })
  assert.equal(body.query.scopeMode, 'ALL_PRODUCTS')
  assert.equal(body.query.sku, undefined)
  assert.equal(body.query.from, '2026-11-19')
  assert.equal(body.query.to, '2026-11-26')
  assert.equal(body.metricId, 'N')
  assert.deepEqual(body.tagIds, [])
  assert.equal(body.page, 1)
})

test('单品范围：sku 带过去，不冒充全局', () => {
  const body = buildEvidenceRequest({ query: skuQuery })
  assert.equal(body.query.sku, '9601')
  assert.equal(body.query.scopeMode, undefined)
})

test('选中某一天：左闭右开要 +1 天，但搜索页是闭区间只到当天', () => {
  const ev = buildEvidenceRequest({ query: globalQuery, day: '2026-11-24' })
  assert.equal(ev.query.from, '2026-11-24')
  assert.equal(ev.query.to, '2026-11-25')

  const sc = buildSearchQuery({ query: globalQuery, day: '2026-11-24' })
  assert.equal(sc.startDate, '2026-11-24')
  assert.equal(sc.endDate, '2026-11-24')
})

test('不选日期时两边覆盖同一窗口（看板 to 是开区间，搜索 endDate 要 -1 天）', () => {
  const ev = buildEvidenceRequest({ query: globalQuery })
  const sc = buildSearchQuery({ query: globalQuery })
  assert.equal(ev.query.from, sc.startDate)
  assert.equal(shiftDay(ev.query.to, -1), sc.endDate)
})

test('负面入口：证据用 N、搜索用差评；点总量柱则不加负面条件', () => {
  assert.equal(buildEvidenceRequest({ query: globalQuery, negativeOnly: true }).metricId, 'N')
  assert.equal(buildSearchQuery({ query: globalQuery, negativeOnly: true }).sentiment, '差评')
  assert.equal(buildEvidenceRequest({ query: globalQuery, negativeOnly: false }).metricId, 'T')
  assert.equal(buildSearchQuery({ query: globalQuery, negativeOnly: false }).sentiment, undefined)
})

test('标签与平台：标签进 tagIds/tagId，收窄的平台优先于看板平台', () => {
  const scope = { query: { ...globalQuery, platforms: ['app', 'http'] }, tagId: 42, tagLabel: '卡粉', platform: 'http' }
  const ev = buildEvidenceRequest(scope)
  assert.deepEqual(ev.tagIds, [42])
  assert.deepEqual(ev.query.platforms, ['http'])

  const sc = buildSearchQuery(scope)
  assert.equal(sc.tagId, '42')
  assert.equal(sc.platform, 'http')

  // 没有收窄时把看板的多个平台一起带过去，不能只带第一个
  const both = buildSearchQuery({ query: { ...globalQuery, platforms: ['app', 'http'] } })
  assert.equal(both.platform, 'app,http')
})

test('搜索跳转不带 sku 就是整个数据集；带 sku 时不能带 scopeMode', () => {
  const g = buildSearchQuery({ query: globalQuery })
  assert.equal(g.sku, undefined)
  assert.equal(g.scopeMode, undefined)
  assert.equal(g.datasetKey, 'ds:美妆:official')

  const s = buildSearchQuery({ query: skuQuery })
  assert.equal(s.sku, '9601')
  assert.equal(s.scopeMode, undefined)
})

test('抽屉标签说清范围（全部商品 ≠ SKU）', () => {
  const all = scopeChips({ query: globalQuery, negativeOnly: true }).map((c) => `${c.label}:${c.value}`)
  assert.deepEqual(all, ['数据集:ds:美妆:official', '商品:全部商品', '平台:全部平台', '日期:2026-11-19 ~ 2026-11-25', '情感:只看负面'])

  const one = scopeChips({ query: skuQuery, day: '2026-11-24', tagId: 7, tagLabel: '异味', negativeOnly: false })
    .map((c) => `${c.label}:${c.value}`)
  assert.deepEqual(one, ['数据集:ds:美妆:official', '商品:SKU 9601', '平台:全部平台', '日期:2026-11-24', '标签:异味', '情感:全部情感'])
})

test('失败文案：403 保留数据集原文，断网转中文，空错误也有话说', () => {
  // 后端 403 正文就是「数据集不在授权范围内：ds:…」，丢掉它就不知道是哪个数据集没权限
  const denied = Object.assign(new Error('数据集不在授权范围内：ds:other:official'), { status: 403 })
  assert.equal(drawerErrorMessage(denied), '数据集不在授权范围内：ds:other:official')

  // 没有原文时不能把后端报文原样露出去，给一句能照着做的话
  const bare = Object.assign(new Error('Request failed with status code 403'), { status: 403 })
  assert.equal(drawerErrorMessage(bare), '没有该数据集的访问权限')

  // axios 网络层是英文，直接显示等于没提示
  assert.equal(drawerErrorMessage(new Error('Network Error')), '原评论加载失败：网络不可用或服务无响应')
  assert.equal(drawerErrorMessage(new Error('timeout of 15000ms exceeded')), '原评论加载失败：网络不可用或服务无响应')

  // 任何失败都要有文案，绝不能渲染成空列表让人以为 0 条
  assert.equal(drawerErrorMessage(undefined), '原评论加载失败')
})
