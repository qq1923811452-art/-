import test from 'node:test';
import assert from 'node:assert/strict';
import {prefixFingerprint,summarize} from './usage.mjs';

const fingerprint=s=>prefixFingerprint(Buffer.from(s));
const usd_per_million={input:2,cached_input:1,output:3,thinking:4};
const row={task:'secret-task',model:'local-model',round:1,outcome:'retry',prefix_sha256:fingerprint('exact\n'),
  usageMetadata:{promptTokenCount:100,cachedContentTokenCount:60,candidatesTokenCount:15,thoughtsTokenCount:5},
  usd_per_million,generated:true,tests_passed:false,test_runs:1};
test('exact prefix differs by byte; zero, missing and positive cached counts stay distinct',()=>{
  const rows=[row,{...row,round:2,usageMetadata:{cachedContentTokenCount:0}},
    {...row,round:3,prefix_sha256:fingerprint('exact\r\n')},
    {...row,round:4,model:'other',usageMetadata:{}},
    {...row,round:5,model:'other',prefix_sha256:null,context_fingerprint:fingerprint('exact\n')}];
  const r=summarize(rows);
  assert.deepEqual(r.attempts.map(a=>a.prefix),['initial','same','changed','model_changed','unknown']);
  assert.deepEqual(r.attempts.map(a=>a.cache),['hit','zero','hit','unknown','hit']);
  assert.deepEqual(r.attempts.map(a=>a.drop),[null,true,false,null,null]);
  assert.equal(r.totals.cached_input.total,null);
  assert.equal(r.totals.cached_input.subtotal,180);
  assert.ok(!JSON.stringify(r).includes(row.task));
});
test('costs use disjoint categories, missing counters do not imply zero or a real bill',()=>{
  const r=summarize([row,{...row,task:'b',usageMetadata:null,usage:{input:100,cached_input:0,output:0},reported_usd:0.12}]);
  assert.equal(r.attempts[0].estimated_usd,205/1e6);
  assert.equal(r.attempts[1].estimated_usd,null);
  assert.deepEqual(r.totals.reported_usd,{known:1,subtotal:0.12,total:null});
  assert.equal(r.totals.input.total,200);
  assert.equal(r.totals.thinking.total,null);
});
test('generation, first test, first delivery, eventual result and pending are independent',()=>{
  const r=summarize([row,{...row,task:'b',outcome:'pass',tests_passed:true},{...row,round:2,outcome:'pass'},
    {task:'c',model:'local-model',round:1,outcome:'pending'},{...row,task:'d',outcome:'fail'}]);
  assert.equal(r.tasks,4);assert.equal(r.rounds,5);assert.equal(r.pending,1);
  assert.equal(r.first_generation.rate,1);assert.equal(r.first_tests.rate,1/3);
  assert.equal(r.first_success.rate,1/3);assert.equal(r.final_success.rate,2/3);
  assert.equal(r.totals.test_runs.total,null);
});
test('reject duplicate, negative, impossible or double counted telemetry',()=>{
  assert.throws(()=>summarize([row,row]));
  assert.throws(()=>summarize([{...row,outcome:'fail'},{...row,round:2}]));
  for(const bad of [{prefix_sha256:'wrong'},{reported_usd:-1},{usage:{}},{usageMetadata:{promptTokenCount:3,cachedContentTokenCount:5}},
    {usageMetadata:{thoughtsTokenCount:-1}},{round:2},{usd_per_million:{input:1}}]) assert.throws(()=>summarize([{...row,...bad}]));
});
