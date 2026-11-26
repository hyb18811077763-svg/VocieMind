import {test} from 'node:test'; import assert from 'node:assert/strict';
import {analysisLocation,parseContext} from '../src/utils/analysisContext.mjs';
test('dashboard handoff preserves full scope and issue',()=>{const l=analysisLocation({sku:'空调A',problem:'内机异响'},{categoryId:2,brandId:3,channelId:4,startDate:'2026-11-02',endDate:'2026-11-08',days:7});assert.equal(l.path,'/analysis');assert.equal(l.query.problem,'内机异响');assert.equal(l.query.channelId,4);assert.equal(l.query.startDate,'2026-11-02');assert.equal(l.query.sku,'空调A');});
test('all issues entry does not invent selected problem',()=>{const l=analysisLocation(null,{sku:'空调A'});assert.equal(l.query.problem,undefined);assert.equal(parseContext({categoryId:'2',days:'30',problem:'发热'}).categoryId,2);});
