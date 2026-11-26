import {test} from 'node:test'
import assert from 'node:assert/strict'
import {taskBatches,taskCounts,duration} from '../src/utils/collection.mjs'
test('task selection never leaks another task batch, latest execution first',()=>{
 const rows=[{id:1,taskId:7,startedAt:'2026-11-09T13:00:00'},{id:3,taskId:8,startedAt:'2026-11-09T15:00:00'},{id:2,taskId:7,startedAt:'2026-11-09T14:00:00'}]
 assert.deepEqual(taskBatches(rows,'7').map(b=>b.id),[2,1]);assert.deepEqual(taskBatches(rows,9),[])
})
test('missing stages are unknown, actual zero remains zero',()=>{
 assert.deepEqual(taskCounts({status:'SUCCESS'},null),{read:null,stored:null})
 assert.deepEqual(taskCounts({status:'FAILED'},{readCount:20,storedCount:0}),{read:20,stored:0})
 assert.equal(duration({startedAt:'2026-11-09T13:00:00',finishedAt:'2026-11-09T13:02:18'}),'2分18秒')
})
