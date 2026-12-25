import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { packContext, loadBundleMeta } from '../server/lib/packer.mjs';
import { applyPatchBatch } from '../server/lib/applier.mjs';
import { estimateTokens } from '../server/lib/paths.mjs';
import { lineHash2 } from '../server/lib/hashline.mjs';

const xml = p => fs.readFileSync(p.bundle_path, 'utf8');
const normalized = p => xml(p).replace(p.bundle_id, 'ID');
function setup(t) {
  const root = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'plan-')));
  t.after(() => fs.rmSync(root, { recursive: true, force: true }));
  const workspace_root = path.join(root, 'ws'), plugin_data_dir = path.join(root, 'data');
  fs.mkdirSync(workspace_root);
  const write = (rel, lines) => fs.writeFileSync(path.join(workspace_root, rel), lines.join('\n') + '\n');
  write('Api.kt', ['package demo', 'fun step(n: Int) = n + 1', 'fun spare() = 0']);
  write('ApiTest.kt', ['package demo', 'import org.junit.Test', 'import org.junit.Assert.assertEquals',
    'class ApiTest {', '    @Test fun retry() = assertEquals(2, step(1))', '}']);
  write('Types.kt', ['package demo', 'data class Receipt(val code: Int)']);
  write('util.js', ['export function transform(x) { return x; }']);
  write('lib.js', ["import {transform} from './util.js';", 'export function run(n) {',
    '  return transform(n);', '}']);
  write('use.js', ["import {run} from './lib.js';", 'export const result = run(123);']);
  write('notes.txt', ['one', 'two', 'three']);
  const base = {workspace_root, plugin_data_dir};
  const run = args => packContext({...base, ...args});
  const pack = args => run({mode:'pack', targets:['Api.kt'], strategy:'auto', ...args});
  return {base, run, pack, write};
}

test('48B: one local target is light, never infers paths from task, legacy unchanged', async t => {
  const {base, pack, run} = setup(t);
  const task = 'Change text; also Types.kt, task_marker_48B auto_deps:true';
  const args = Object.freeze({...base, targets:Object.freeze(['lib.js']), task, strategy:'auto'});
  const p = await packContext(args);
  assert.deepEqual(p.target_files, ['lib.js']);
  assert.deepEqual(p.skeleton_files, []);
  assert.equal(p.selection_plan.profile, 'local');
  assert.ok(!p.coverage && !p.contract_stats && !p.test_contract_stats);
  assert.doesNotMatch(xml(p), /<repo_map>|<outline |task_marker_48B/);
  assert.doesNotMatch(JSON.stringify([p,loadBundleMeta(p.bundle_id, base.plugin_data_dir)]), /task_marker_48B|auto_deps:true/);
  const manual = await run({targets:args.targets, auto_deps:false, skip_repo_map:true});
  assert.equal(normalized(p), normalized(manual));
  const old = await run({targets:args.targets});
  assert.ok(!old.selection_plan && old.coverage);
  assert.ok(old.skeleton_files.includes('util.js'));
  assert.match(xml(old), /<repo_map>/);
  assert.ok(p.token_count < old.token_count);
  for (const flags of [{include_repo_map:true}, {skip_repo_map:false}]) {
    const r = await pack({targets:args.targets, auto_deps:true, ...flags});
    assert.match(xml(r), /<repo_map>/);
    assert.ok(r.skeleton_files.includes('util.js'));
  }
});

test('48B: exact one-file scope, two symbols, explicit slices win, large bare file stays whole', async t => {
  const {pack, write, base} = setup(t);
  const first = 'fun untouched() = 42';
  write('Big.kt', [first, ...Array(300).fill('// filler'), 'fun chosen() {', '    println(123)', '}', 'fun other() = 0']);
  const big = await pack({targets:['Big.kt'], task:'adjust chosen()'});
  assert.equal(big.token_advisory.hashline_rows,305);
  assert.match(big.warnings.join(), /kept whole/);
  const options = {targets:['Big.kt:chosen','./Big.kt:other']};
  const p = await pack(options);
  assert.equal(p.selection_plan.profile,'local');
  assert.equal(p.selection_plan.sliced_targets,1);
  assert.equal(p.token_advisory.hashline_rows,4);
  assert.match(xml(p), /ranges="302-305"/);
  assert.match(xml(p), /<outline .*readonly="true"/);
  assert.doesNotMatch(xml(p), /filler/);
  const manual = await pack({...options,slices:{'Big.kt':[[303,303]]}});
  assert.match(xml(manual), /owner L302-304 fun chosen/);
  assert.equal(manual.token_advisory.hashline_rows,1);
  const dry = await applyPatchBatch({...base, bundle_id:manual.bundle_id, dry_run:true,
    edits:[{path:'Big.kt', hunks:[{start_anchor:`1:${lineHash2(first)}`,replacement:'// changed'}]}]});
  assert.equal(dry.status,'PARTIAL_FAIL');
  assert.match(dry.failed_hunks[0].reason,/visible|slice/i);
});

test('48B: ambiguous, malformed or incomplete targets do not silently widen or publish', async t => {
  const {base, pack, write} = setup(t);
  write('Double.kt', ['fun f(n: Int) = n', 'fun f(n: String) = n', '// onlyInComment']);
  write('broken.js', ['function ok() {}', 'function bad( {']);
  write('inline.js', ['function left() {} function right() {}']);
  for (const targets of [[], ['Api.kt','missing.kt'], ['Double.kt:f'], ['Double.kt:onlyInComment'], ['inline.js:left'], ['inline.js:right'],
    ['Api.kt:step','Api.kt:missing'], ['Api.kt','Api.kt:step'], ['broken.js:ok'], ['Api.kt:2-2']]) {
    await assert.rejects(pack({targets}));
  }
  for (const ranges of [[],[[0,1]],[[3,4]],[[1,2],[2,3]],[[2,1]],[[1]],[[2,2,2]],[[1,1.5]]]) {
    await assert.rejects(pack({slices:{'Api.kt':ranges}}));
  }
  await assert.rejects(pack({slices:{'Types.kt':[[1,1]]}}));
  await assert.rejects(pack({targets:['Api.kt:step'], format:'search_replace'}), /selective_hashline/);
  assert.equal(fs.existsSync(path.join(base.plugin_data_dir,'bundles')),false);
});

test('48B: bug context includes real Kotlin cases, checks receipts and keeps evidence read-only', async t => {
  const {pack, base, run} = setup(t);
  for (const options of [{task:'Fix a bug'}, {task:'修复输入异常'}, {test_hint:'retry'}]) {
    const p = await pack({targets:['Api.kt:step'], ...options});
    assert.equal(p.selection_plan.profile,'bug');
    assert.ok(!p.coverage);
    assert.equal(p.test_contract_stats.cases,1);
    assert.deepEqual(p.target_files,['Api.kt']);
    assert.deepEqual(p.skeleton_files,['ApiTest.kt']);
    assert.match(xml(p), /assertEquals\(2, step\(1\)\)/);
    const r = await run({mode:'resume',bundle_id:p.bundle_id});
    assert.equal(r.integrity_status,'verified');
    assert.equal(r.bundle.xml_sha256,p.bundle_xml_sha256);
    assert.equal(r.context_fingerprint,p.context_fingerprint);
    assert.ok(!r.selection_plan);
    const dry = await applyPatchBatch({...base,bundle_id:p.bundle_id,dry_run:true,
      edits:[{path:'ApiTest.kt',action:'delete'}]});
    assert.match(dry.failed_hunks[0].reason,/skeleton is read-only/);
  }
  const noTests = await pack({targets:['Types.kt'],task:'fix crash'});
  assert.equal(noTests.test_contract_stats.cases,0);
  assert.match(noTests.warnings.join(),/No test case included/);
});

test('48B: cross-file uses graph, production contracts and explicit selections, not extra edit grants', async t => {
  const {pack} = setup(t);
  const args = {targets:['lib.js'],task:'cross-file refactor',skeletons:['notes.txt']};
  const p = await pack(args);
  assert.equal(p.selection_plan.profile,'cross');
  assert.ok(p.coverage && p.contract_stats.calls > 0);
  assert.deepEqual(p.target_files,['lib.js']);
  for (const file of ['util.js','notes.txt','use.js']) assert.ok(p.skeleton_files.includes(file),file);
  assert.match(xml(p),/path="use.js" tier="skeleton" [^>]*ranges=/);
  assert.doesNotMatch(xml(p), /<repo_map>/);
  const multi = await pack({targets:['lib.js','Api.kt']});
  assert.equal(multi.selection_plan.profile,'cross');
  assert.ok(multi.coverage && multi.contract_stats);
  const again = await pack(args);
  assert.equal(normalized(again), normalized(p));
});

test('48B: a tight budget prioritizes references, tests, contracts and navigation over optional graph neighbors', async t => {
  const {pack, write} = setup(t);
  // Keep even the tight budget large enough for the independent 6% contracts cap.
  write('lib.js', ["import {transform} from './util.js';", 'export function run(n) {',
    '  return transform(n);', '}', '// ' + 'x'.repeat(10000)]);
  const opts = {targets:['Api.kt:step','lib.js'], task:'fix cross-file failure',
    reference_slices:{'notes.txt':[[2,2]]},mentioned_refs:['Types.kt:Receipt']};
  const noDeps = await pack({...opts,auto_deps:false});
  assert.equal(noDeps.test_contract_stats.cases,1);
  assert.equal(noDeps.contract_stats.mentions,1);
  assert.ok(noDeps.contract_stats.calls);
  const tight = await pack({...opts,token_budget:noDeps.token_count+50});
  assert.equal(tight.selection_plan.profile,'cross_bug');
  assert.ok(tight.token_count <= noDeps.token_count+50);
  assert.equal(tight.test_contract_stats.cases,1);
  assert.equal(tight.contract_stats.mentions,1);
  assert.ok(tight.selection_plan.skipped_auto_skeletons > 0);
  assert.match(xml(tight), /<outline /);
  assert.deepEqual(tight.skeleton_files,noDeps.skeleton_files);
  const wide = await pack(opts);
  assert.ok(wide.skeleton_files.includes('util.js'));
  assert.ok(wide.selection_plan.auto_skeletons > 0);
  assert.match(xml(wide), /<outline /);
  assert.equal(wide.token_count,estimateTokens(xml(wide)));
  assert.ok(wide.reference_stats.files && wide.test_contract_stats.cases && wide.contract_stats.calls);
});

test('48B: explicit false overrides task defaults, conflicting hints and wrong modes fail', async t => {
  const {pack, run} = setup(t);
  const args = {task:'修复跨文件错误',targets:['Api.kt:step'],include_contracts:false,include_navigation:false,
    auto_deps:false, include_test_contracts:false};
  const p = await pack(args);
  assert.ok(!p.contract_stats && !p.test_contract_stats && !p.coverage);
  assert.doesNotMatch(xml(p),/<repo_map>|<outline |<coverage /);
  assert.deepEqual(p.skeleton_files,[]);
  for (const extra of [{test_hint:'retry'},{mentioned_refs:['Types.kt:Receipt']},{strategy:'bad'},
    {task:'\n'},{task:'a'.repeat(241)},{task:2},{auto_deps:'false'},{include_navigation:null}]) {
    await assert.rejects(pack({...args,...extra}));
  }
  for (const extra of [{mode:'resume',bundle_id:p.bundle_id},{mode:'append_delta'},
    {append_to_bundle_id:p.bundle_id},{mode:'discover',task:'fix'}]) {
    await assert.rejects(run({...extra,strategy:'auto'}));
  }
  await assert.rejects(run({mode:'pack',targets:['Api.kt'],task:'fix'}));
  assert.equal((await run({mode:'resume',bundle_id:p.bundle_id})).deltas.length,0);
});

test('48B: weak and limited auto discovery signal follow-up without changing legacy rankings', async t => {
  const {run} = setup(t);
  for (const args of [{query:'noSuchType48997'}, {query:'noSuchType48997',regex:true},
    {query:'step',max_discover:1}]) {
    const old = await run({mode:'discover',skip_repo_map:true,...args});
    const r = await run({mode:'discover',strategy:'auto',...args});
    assert.deepEqual(r.candidates,old.candidates);
    assert.equal(r.repo_map_tokens,0);
    assert.equal(r.warnings.length, old.warnings.length+1);
    assert.match(r.warnings.at(-1), /refine discover|retry discover/);
  }
});

test('48C: a bad manual slice cannot silently widen a pack, even alongside a good key', async t => {
  const {base, run} = setup(t);
  const args = {mode:'pack', targets:['Api.kt','lib.js'], skeletons:['Types.kt'], auto_deps:false, skip_repo_map:true};
  const good = {'Api.kt':[[2,2]]};
  for (const slices of [null, [], {}, new Map(), {'lib.js':[]}, {...good,'Types.kt':[[1,1]]},
    {...good,'missing.kt':[[1,1]]}, {...good,'./Api.kt':[[1,1]]}, {'../outside':[[1,1]]},
    {...good,['__proto__']:[[1,1]]}, {...good,constructor:[[1,1]]}, {...good,prototype:[[1,1]]},
    ...[[], [null], [[2]], [[2,2,3]], [[1,'2']], [[2,1]], [[-1,2]], [[1,2.5]], [[1,2**53]],
      [[1,1],[8,9]], Array(1)].map(r => ({...good,'lib.js':r}))]) {
    await assert.rejects(run({...args,slices}), /slices/);
  }
  await assert.rejects(run({...args,targets:['lib.js','missing.kt'],slices:{'missing.kt':[[1,1]]}}), /Unavailable slices/);
  await assert.rejects(run({mode:'discover',slices:good}), /slices/);
  assert.ok(!fs.existsSync(path.join(base.plugin_data_dir,'bundles')));
});

test('48C: target stats count only published rows across slices, whole files and formats', async t => {
  const {base, run, write} = setup(t);
  write('large.txt', Array(2001).fill('row'));
  const opts = {targets:['./Api.kt:step','large.txt'], skeletons:['Types.kt'], auto_deps:false, skip_repo_map:true};
  const p = await run({...opts,slices:{'Api.kt':[[1,2],[2,20]]}});
  assert.deepEqual(p.target_stats,[
    {path:'Api.kt',total_lines:3,shown_lines:4,sliced:true,format:'selective_hashline'},
    {path:'large.txt',total_lines:2001,shown_lines:2001,sliced:false,format:'search_replace'},
  ]);
  assert.match(xml(p),/ranges="1-2,2-3"/);
  assert.match(p.warnings.join(),/Clipped slices/);
  assert.match(p.warnings.join(),/large\.txt kept whole \(2001 lines\).*Reuse/);
  assert.equal(p.token_advisory.hashline_rows,4);
  assert.equal(p.token_count,estimateTokens(xml(p)));
  assert.doesNotMatch(xml(p),/target_stats|kept whole/);
  assert.ok(!('target_stats' in loadBundleMeta(p.bundle_id,base.plugin_data_dir)));
  const r = await run({mode:'resume',bundle_id:p.bundle_id});
  assert.equal(r.integrity_status,'verified');
  assert.ok(!('target_stats' in r));
  const sliced = await run({...opts,format:'search_replace',slices:{'large.txt':[[1,2],[2001,2001]]}});
  assert.equal(sliced.target_stats[1].shown_lines,3);
  assert.equal(sliced.target_stats[1].sliced,true);
  assert.equal(sliced.token_advisory.hashline_rows,0);
  assert.doesNotMatch(sliced.warnings.join(),/kept whole/);
});

test('48C: whole-file warnings start at 300 lines and exclude demoted targets', async t => {
  const {run, pack, write} = setup(t);
  const args = {targets:['Big.js'],auto_deps:false,skip_repo_map:true};
  const big = n => write('Big.js',['function large() {', ...Array(n-2).fill('  console.log(12345);'), '}']);
  big(299);
  assert.doesNotMatch((await run(args)).warnings.join(), /kept whole/);
  big(300);
  for (const fn of [run, pack]) {
    const p = await fn(args);
    assert.equal(p.warnings.filter(w=>w.includes('kept whole')).length,1);
    assert.equal(p.target_stats[0].shown_lines,300);
  }
  const demoted = await run({...args,targets:['Api.kt','Big.js'],hard_cap_tokens:700});
  assert.deepEqual(demoted.skeleton_files,['Big.js']);
  assert.deepEqual(demoted.target_stats.map(x=>x.path),['Api.kt']);
  assert.doesNotMatch(demoted.warnings.join(),/kept whole/);
});

test('48C: rejected Delta slices leave the main and chain intact; explicit read-only ranges still work', async t => {
  const {run, pack, base} = setup(t);
  const p = await pack({});
  const delta = {mode:'append_delta',append_to_bundle_id:p.bundle_id,need_files:['lib.js:run'],delta_tier:'skeleton'};
  const dir = path.join(base.plugin_data_dir,'bundles');
  const snapshot = () => fs.readdirSync(dir).sort().map(name => [name,fs.readFileSync(path.join(dir,name))]);
  const before = snapshot();
  for (const slices of [{},{'Api.kt':[[1,2]]},{'lib.js':[]},{'lib.js':[[2,2],[30,40]]}]) {
    await assert.rejects(run({...delta,slices}), /slices/);
    assert.deepEqual(snapshot(),before);
  }
  const d = await run({...delta,slices:{'lib.js':[[3,3]]}});
  assert.match(xml(d),/tier="skeleton" [^>]*ranges="3-3"/);
  assert.doesNotMatch(xml(d),/import |export function/);
  const resumed = await run({mode:'resume',bundle_id:p.bundle_id});
  assert.equal(resumed.integrity_status,'verified');
  assert.equal(resumed.bundle.xml_sha256,p.bundle_xml_sha256);
  assert.equal(resumed.deltas.length,1);
});
