import test from 'node:test'
import assert from 'node:assert/strict'
import { planSelections, platformProducts } from '../src/utils/collectSelection.mjs'
const products = [{id:'1', channelName:'A'}, {id:'2', channelName:'A'}, {id:'3', channelName:'B'}]
const base = {platform:'A', productIds:['1','2'], taskTypes:['PRODUCT','COMMENT'], dates:['2026-11-25','2026-11-25'], maxItems:2, source:'cloud'}
test('平台过滤与双商品双类型生成四个任务', () => {
 assert.equal(platformProducts(products,'A').length,2)
 const chunks=planSelections(base,products)
 assert.equal(chunks.flat().length,4)
 assert.deepEqual(new Set(chunks.flat().map(x=>x.taskType)),new Set(['PRODUCT','COMMENT']))
})
test('多天按真正的任务数量拆分，每批不超过20', () => {
 const chunks=planSelections({...base,dates:['2026-11-01','2026-11-12']},products)
 assert.deepEqual(chunks.map(c=>c.length),[20,20,8])
 assert.equal(chunks[0][0].endDate,'2026-11-02')
})
test('重复选择去重，跨平台商品与空类型拒绝', () => {
 assert.equal(planSelections({...base,productIds:['1','1']},products).flat().length,2)
 assert.throws(()=>planSelections({...base,productIds:['3']},products),/当前平台/)
 assert.throws(()=>planSelections({...base,taskTypes:[]},products),/采集类型/)
 assert.throws(()=>planSelections({...base,dates:['2026-11-26','2026-11-25']},products),/日期/)
})

test('全选200商品和两种类型拆成20批，不会漏任务', () => {
 const all=Array.from({length:200},(_,i)=>({id:String(i+1),channelName:'A'}))
 const chunks=planSelections({...base,productIds:all.map(p=>p.id)},all)
 assert.equal(chunks.length,20)
 assert.equal(chunks.flat().length,400)
 assert.ok(chunks.every(group=>group.length===20))
 assert.equal(new Set(chunks.flat().map(x=>x.productId+'|'+x.taskType+'|'+x.startDate)).size,400)
})
