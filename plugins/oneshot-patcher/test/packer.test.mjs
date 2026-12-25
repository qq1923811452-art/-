import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import childProcess from 'node:child_process';
import { EventEmitter } from 'node:events';
import { PassThrough } from 'node:stream';
import { loadBundleMeta, packContext } from '../server/lib/packer.mjs';
import { estimateTokens, sha256Buffer, sha256Text } from '../server/lib/paths.mjs';
import { readMainGrants, readEditorRestrictions } from '../server/lib/visible-grants.mjs';
import { applyPatchBatch } from '../server/lib/applier.mjs';
import { foldToSkeleton } from '../server/lib/treesitter.mjs';
import { listWorkspaceFiles, resolveRipgrepBinary, searchFilesWithMatches, searchWorkspaceNode, walkWorkspaceNodeDetailed } from '../server/lib/ripgrep.mjs';
import Parser from 'web-tree-sitter';

test('transient initialization and language failures retry; concurrent requests share a load',async t=>{
  const {loadLanguage}=await import('../server/lib/treesitter.mjs?transient');
  const init=t.mock.method(Parser,'init',async()=>{throw new Error('transient')});
  assert.equal(await loadLanguage('javascript'),null);
  init.mock.restore();
  await Parser.init();
  const load=Parser.Language.load;
  let count=0;
  t.mock.method(Parser.Language,'load',async function(...args){
    if (++count===1) throw new Error('transient language');
    return load.apply(this,args);
  });
  assert.equal(await loadLanguage('javascript'),null);
  const [a,b]=await Promise.all([loadLanguage('javascript'),loadLanguage('javascript')]);
  assert.ok(a);
  assert.equal(a,b);
  assert.equal(count,2);
});

test('parallel parsing replaces a failed parser before its next use',async ()=>{
  const {parseSource,checkSyntaxDiff}=await import('../server/lib/treesitter.mjs?pool');
  const warm=await parseSource('let x=1;', 'a.js');
  warm.tree.delete();
  // An invalid input type makes the first parse throw before entering WASM.
  const [first,second]=await Promise.all([
    parseSource(null,'a.js'),checkSyntaxDiff('let x=1;','let x=3;','a.js')
  ]);
  assert.equal(first,null);
  assert.equal(second.status,'ok');
});

function makeTempEnv() {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'oneshot-packer-ws-'));
  const dataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'oneshot-packer-data-'));
  return {
    root,
    dataDir,
    cleanup() {
      fs.rmSync(root, { recursive: true, force: true });
      fs.rmSync(dataDir, { recursive: true, force: true });
    },
  };
}

function writeRel(root, rel, content) {
  const abs = path.join(root, rel);
  fs.mkdirSync(path.dirname(abs), { recursive: true });
  fs.writeFileSync(abs, content, 'utf8');
}

test('graph coverage: late matches and imports survive both former list caps', async t => {
  const env = makeTempEnv();
  t.after(env.cleanup);
  const root = fs.realpathSync(env.root);
  const pack = opts => packContext({workspace_root:root, plugin_data_dir:env.dataDir, ...opts});
  for (let i=0; i<3001; i++) fs.writeFileSync(path.join(root,`a${i}.txt`), '');
  writeRel(root, 'z-dep.js', 'export const value = 42;\n');
  writeRel(root, 'z-entry.js', "import {value} from './z-dep.js';\nexport const lateNeedle = value;\n");
  const search = {mode:'discover',query:'lateNeedle',max_discover:1};
  assert.deepEqual(searchWorkspaceNode(root,search.query).files,['z-entry.js']);
  const d = await pack(search);
  assert.deepEqual(d.candidates.map(c=>c.path), ['z-entry.js']);
  assert.match(d.repo_map, /z-entry\.js/);
  assert.deepEqual(d.coverage, {listed:3003, eligible:2, analyzed:2, seeds:1, indexed_seeds:1,
    limit:250, list_truncated:false, analysis_truncated:false});
  const p = await pack({targets:['z-entry.js'], skip_repo_map:true});
  assert.deepEqual(p.skeleton_files, ['z-dep.js']);
  assert.deepEqual(p.coverage, {...d.coverage, limit:260});
  assert.doesNotMatch(fs.readFileSync(p.bundle_path,'utf8'), /<coverage/);
  assert.ok(!('coverage' in await pack({...search, skip_repo_map:true})));
  assert.ok(!('coverage' in await pack({targets:['z-entry.js'], auto_deps:false, skip_repo_map:true})));
});

test('graph coverage: partition protected sources before scheduling; keep ordinary imports', async t => {
  const {root, pack, xml} = referenceFixture(t);
  const reference_slices = {'ref.js':[[5,5]]};
  writeRel(root,'main.js',"import './ref.js';\nimport './hidden.test.js';\nimport './z/lib.js';\nexport function beta() {}\n");
  writeRel(root,'hidden.test.js','export const neverInMap = 7;\n');
  writeRel(root,'z/lib.js','export const normal = true;\n');
  for (let i=0; i<265; i++) writeRel(root,`noise${i}.js`, '');
  const opts = {targets:['main.js'], auto_deps:true, skip_repo_map:false, reference_slices,
    include_test_contracts:true, include_contracts:true};
  const p = await pack(opts);
  assert.deepEqual(p.coverage, {listed:269, eligible:267, analyzed:260, seeds:1, indexed_seeds:1,
    limit:260, list_truncated:false, analysis_truncated:true});
  assert.ok(p.skeleton_files.includes('z/lib.js'));
  assert.ok(p.skeleton_files.includes('ref.js'));
  assert.match(xml(p), /<file path="ref\.js" tier="skeleton" [^>]*ranges="5-5"/);
  assert.doesNotMatch(xml(p), /neverInMap|function contract/);
  assert.doesNotMatch(xml(p).match(/<repo_map>[\s\S]*?<\/repo_map>/)[0], /ref\.js|hidden\.test\.js/);
  assert.deepEqual([...readMainGrants(xml(p),root).keys()], ['main.js']);
  assert.ok(p.contract_stats.scanned <= 48 && p.test_contract_stats.scanned <= 32);
});

test('graph coverage: ordinary caller survives the default skeleton cutoff alongside tests', async t => {
  const {root, pack} = referenceFixture(t);
  const use = "import {beta} from '../main.js';\nbeta();\n";
  for (let i=0; i<34; i++) writeRel(root, `test/unit${i}.test.js`, use);
  for (let i=0; i<270; i++) writeRel(root, `noise/pad${i}.js`, '');
  writeRel(root, 'z/entry.js', use);
  const opts = {targets:['main.js'],auto_deps:true};
  const p = await pack(opts);
  assert.equal(p.skeleton_files.length,10);
  assert.deepEqual(p.skeleton_files.slice(0,2),['ref.js','z/entry.js']);
  assert.deepEqual((await pack({...opts,max_auto_deps:1})).skeleton_files,['ref.js']);
  assert.ok(p.skeleton_files.some(f => f.endsWith('.test.js')));
  // Extra incoming edges break the tie and lower the caller's hub-adjusted score.
  writeRel(root,'app.js',"import './z/entry.js';");
  assert.ok((await pack(opts)).skeleton_files.includes('z/entry.js'));
});

test('graph coverage: editing a test keeps its imports but does not unseal sibling tests', async t => {
  const {root, pack, xml} = referenceFixture(t);
  writeRel(root,'unit.test.js',"import './main.js'; import './other.test.js';");
  writeRel(root,'other.test.js','export const privateFixture = 1;');
  for (const flag of ['include_contracts','include_test_contracts']) {
    const p = await pack({targets:['unit.test.js'],[flag]:true,auto_deps:true,skip_repo_map:false});
    assert.equal(p.coverage.indexed_seeds,1);
    assert.deepEqual(p.skeleton_files,['main.js']);
    assert.doesNotMatch(xml(p),/privateFixture/);
    assert.deepEqual([...readMainGrants(xml(p),root).keys()],['unit.test.js']);
  }
});

test('graph coverage: filter before the overflow probe and do not personalize empty queries', async t => {
  const env = makeTempEnv();
  t.after(env.cleanup);
  const root = fs.realpathSync(env.root);
  for (const file of ['hide.js','b.js','a.js','a.min.js']) writeRel(root,file,"import './z.js';");
  writeRel(root,'z.js','export function used() {}');
  if (process.platform !== 'win32') {
    writeRel(root,'a\nbad.js','');
    writeRel(root,'a\\bad.js','');
  }
  const exclude = ['!hide.js'];
  for (const list of [listWorkspaceFiles,walkWorkspaceNodeDetailed]) {
    const result = await list(root,{exclude,maxFiles:2});
    assert.deepEqual(result.files,['a.js','b.js']);
    assert.equal(result.truncated,true);
    assert.equal((await list(root,{exclude,maxFiles:3})).truncated,false);
  }
  const d = await packContext({mode:'discover',workspace_root:root,plugin_data_dir:env.dataDir,exclude,max_discover:1});
  assert.equal(d.coverage.seeds,0);
  assert.equal(d.coverage.listed,3);
  assert.match(d.repo_map,/^z\.js /);
});

test('graph coverage: failed ripgrep with missing or unfinished pipes discards partial results', {timeout:10000}, async t => {
  if (!resolveRipgrepBinary()) return t.skip('ripgrep unavailable');
  const env = makeTempEnv();
  t.after(env.cleanup);
  writeRel(env.root,'real.js','needle');
  let attempts = 0;
  t.mock.method(childProcess,'spawn',() => {
    const child = new EventEmitter();
    if (++attempts > 1) {
      child.stderr = new PassThrough();
      child.stdout = new PassThrough();
      child.stdout.write('phantom.js\0');
      if (attempts === 3) child.stdout.end();
    }
    // Omit close both with and without stdout EOF to exercise both waits.
    setImmediate(() => child.emit('error',new Error('spawn failed')));
    return child;
  });
  const listed = await listWorkspaceFiles(env.root);
  const found = await searchFilesWithMatches(env.root,'needle');
  const ended = await listWorkspaceFiles(env.root);
  assert.equal(attempts,3);
  for (const result of [listed,found,ended]) {
    assert.equal(result.engine,'node-fallback');
    assert.deepEqual(result.files,['real.js']);
  }
});

test('graph coverage: both engines normalize nullable excludes and fractional limits', async t => {
  const env = makeTempEnv();
  t.after(env.cleanup);
  for (const file of ['a.js','b.js']) writeRel(env.root,file,'needle');
  const options = {exclude:null,maxFiles:1.5};
  for (const list of [listWorkspaceFiles,walkWorkspaceNodeDetailed]) {
    const result = await list(env.root,options);
    assert.deepEqual(result.files,['a.js']);
    assert.equal(result.truncated,true);
    assert.deepEqual((await list(env.root,{exclude:null,maxFiles:-1})).files,[]);
  }
  for (const search of [searchFilesWithMatches,searchWorkspaceNode]) {
    assert.deepEqual((await search(env.root,'needle',options)).files,['a.js']);
  }
});

function referenceFixture(t) {
  const env = makeTempEnv();
  t.after(env.cleanup);
  const root = fs.realpathSync(env.root);
  const local = { workspace_root: root, plugin_data_dir: env.dataDir };
  const pack = opts => packContext({ ...local, targets: ['./main.js:beta'], auto_deps: false, skip_repo_map: true, ...opts });
  const xml = p => fs.readFileSync(p.bundle_path, 'utf8');
  writeRel(root, 'main.js', "import './ref.js';\nexport function beta() {}\n\n\n\n\nexport function other() {}\n");
  writeRel(root, 'ref.js', 'export function contract() {\r\n  return 1;\r\n}\r\n\r\n// visible\r\n');
  return { root, local, pack, xml, reference_slices: { 'ref.js': [[5, 5], [2, 3], [1, 1], [2, 2]] } };
}

test('source contracts: reject sibling, packed and over-budget callers before graph assembly', async t => {
  const { root, pack, xml } = referenceFixture(t);
  writeRel(root, 'main.js', [
    "import { helper } from './ordinary.js';",
    'export function alpha(x) { return helper(x); }',
    'export function beta(x) { return x; }',
    'function privateHelper() {}',
  ].join('\n'));
  writeRel(root, 'ordinary.js', 'export function helper(x) { return x; }\n');
  const use = "import { alpha } from './main.js';\n";
  writeRel(root, 'accepted.js', use + 'alpha({correct: 7});\nfunction ignored() {}\n');
  writeRel(root, 'packed.js', use + 'function run() { const side = 1; alpha({ sameLine: 1 }); }\n');
  writeRel(root, 'sibling.js', "import { beta } from './main.js';\nbeta({onlyBeta: 1});\n");
  writeRel(root, 'large.js', use + `alpha({payload: '${'x'.repeat(2600)}'});\n`);
  for (let i = 0; i < 265; i++) writeRel(root, `noise/f${i}.js`, 'export const noise = 1;\n');
  const opts = { targets:['main.js:alpha'], include_contracts:true, auto_deps:true, skip_repo_map:false };
  const opened = t.mock.method(fs, 'openSync');
  const read = t.mock.method(fs, 'readFileSync');
  const p = await pack(opts);
  for (const f of ['accepted.js','ordinary.js','packed.js','sibling.js','large.js']) {
    const abs = path.join(root, f);
    const hits = m => m.mock.calls.filter(c => c.arguments[0] === abs).length;
    assert.equal(hits(opened) + hits(read), 1, f);
  }
  opened.mock.restore();
  read.mock.restore();
  assert.equal(p.contract_stats.scanned, 48);
  assert.equal(p.contract_stats.calls, 1);
  assert.ok(p.contract_stats.skipped_budget >= 1);
  assert.ok(p.skeleton_files.includes('ordinary.js'));
  assert.match(xml(p), /correct: 7/);
  assert.doesNotMatch(xml(p), /onlyBeta|sameLine|ignored|(?:sibling|packed|large)\.js/);
  const sliced = await pack({ ...opts, targets:['main.js'], slices:{ 'main.js':[[4,4]] } });
  assert.equal(sliced.contract_stats.calls, 0);
  assert.doesNotMatch(xml(sliced), /onlyBeta|sameLine|correct: 7/);
});

test('source contracts: exported aliases, imported constants, named re-exports and literal indexing', async t => {
  const { root, pack, xml } = referenceFixture(t);
  writeRel(root, 'model.ts', [
    'export const limits = { scale: 15 };',
    'export function readModel() {',
    '  const selected = { marker: 31 };',
    '  return { selected };',
    '}',
    'const mode = false;',
    'export { mode as lightweight };',
    'const unused = 3;',
  ].join('\n'));
  writeRel(root, 'index.ts', "export {readModel as fetchModel} from './model.js';\n");
  writeRel(root, 'opts.cjs', "exports.style = 'short';\nexports.privateField = 14;\n");
  writeRel(root, 'call.ts', [
    "import * as api from './main';",
    "import {fetchModel} from './index';",
    "import {limits} from './model.js';",
    "api.beta(fetchModel()['selected']);",
    'api.beta(limits);',
    'api.beta(fetchModel()[dynamic]);',
  ].join('\n'));
  writeRel(root, 'loop-a.js', "export {spin} from './loop-b';\n");
  writeRel(root, 'loop-b.js', "export {spin} from './loop-a';\n");
  const p = await pack({ include_contracts:true, mentioned_refs:[
    'model.ts:lightweight','opts.cjs:style','loop-a.js:spin',
  ] });
  assert.equal(p.contract_stats.mentions, 2);
  assert.equal(p.contract_stats.shapes, 2);
  assert.ok(p.contract_stats.unresolved >= 2);
  assert.match(xml(p), /const mode = false;/);
  assert.match(xml(p), /mode as lightweight/);
  assert.match(xml(p), /exports\.style = 'short';/);
  assert.match(xml(p), /marker: 31/);
  assert.match(xml(p), /scale: 15/);
  assert.doesNotMatch(xml(p), /unused|privateField|loop-[ab]\.js/);
});

test('source contracts: temporal scope, mutation, shadowed factory and hoisted declaration', async t => {
  const { root, pack, xml } = referenceFixture(t);
  writeRel(root, 'model.js', 'export function create() { return { fakeImported: 1 }; }\n');
  writeRel(root, 'run.js', [
    "import {beta} from './main';",
    "import {create} from './model';",
    'function local(create) {',
    '  beta(create());',
    '  beta(later());',
    '  const later = () => ({ beforeInit: 1 });',
    '}',
    'function old() { return { outdated: 2 }; }',
    'old = create;',
    'beta(old());',
    'const config = { changed: 1 };',
    'const alias = config;',
    'alias.changed++;',
    'beta(config);',
    'try { run(); } catch (beta) {',
    '  beta({ shadow: 1 });',
    '}',
    'function localMap(Map) {',
    '  const m = new Map();',
    '  m.set(1, { shadow: 2 });',
    '  beta(m);',
    '}',
    'beta(hoisted());',
    'function hoisted() { return { valid: 4 }; }',
  ].join('\n'));
  const p = await pack({ include_contracts:true });
  assert.equal(p.contract_stats.shapes, 1);
  assert.match(xml(p), /valid: 4/);
  assert.doesNotMatch(xml(p), /shadow|fakeImported|beforeInit|outdated|changed/);
});

test('source contracts: no evidence from later, cleared, unrelated or ambiguous map writes', async t => {
  const { root, pack, xml } = referenceFixture(t);
  writeRel(root, 'map.js', [
    "import {beta} from './main';",
    'const first = new Map();',
    'beta(first);',
    'first.set(1, { tooLate: 1 });',
    'const second = new Map();',
    'second.set(2, { stale: 2 });',
    'const handle = second;',
    'handle.clear();',
    'beta(second);',
    'const third = new Map();',
    'function unused() {',
    '  third.set(1, { elsewhere: 1 });',
    '}',
    'beta(third);',
    'const multi = new Map();',
    'multi.set(1, { maybe: 1 });',
    'multi.set(2, { unknown: 1 });',
    'beta(multi);',
  ].join('\n'));
  const p = await pack({ include_contracts:true });
  assert.equal(p.contract_stats.shapes, 0);
  assert.equal(p.contract_stats.calls, 4);
  assert.doesNotMatch(xml(p), /tooLate|stale|elsewhere|maybe|unknown/);
});

test('source contracts: four factory calls, projection, unrelated maps and graph snapshots', async t => {
  const { root, pack, xml, local } = referenceFixture(t);
  const write = (rel, rows) => writeRel(root, rel, rows.join('\r\n') + '\r\n');
  write('sink.ts', ["import {format} from './ordinary';", 'export function emit(x: unknown) { return format(x); }',
    'export function neighbor() {}']);
  write('ordinary.ts', ['export function format(x: unknown) { return x; }']);
  write('use.ts', [
    "import {emit as send, neighbor} from './sink';",
    "import {prepare as assemble} from './bridge';",
    'async function run() {',
    '  const records = await assemble();',
    '  const alias = records;',
    '  send(alias);',
    "  neighbor({outOfFocus: true});",
    '}',
    "function fake(send: Function) { send({shadow: 1}); }",
    "const fakeText = `send({textOnly: true});`;",
  ]);
  write('bridge.ts', [
    "import * as api from './storage';",
    'export async function prepare() {',
    '  const result = await load();',
    '  return result;',
    '}',
    'function load() { return api.read(); }',
  ]);
  write('storage.ts', [
    'export function read() { return decode().index; }',
    'function decode() {',
    '  const wrong = new Map(), selected = new Map();',
    '  wrong.set(1, { unrelated: 1 });',
    '  for (const row of rows) {',
    '    selected.set(row.id, {',
    '      size: row.n,',
    "      encoding: ']]>',",
    '    });',
    '  }',
    '  return { index: selected, wrong };',
    '}',
    'function HiddenStoreInternal() {}',
  ]);
  const opts = { targets: ['sink.ts:emit'], auto_deps: true, skip_repo_map: false, include_contracts: true };
  const open = t.mock.method(fs, 'openSync');
  const p = await pack(opts);
  for (const f of ['storage.ts', 'use.ts', 'bridge.ts', 'ordinary.ts']) {
    assert.equal(open.mock.calls.filter(c => c.arguments[0] === path.join(root, f)).length, 1, f);
  }
  open.mock.restore();
  assert.ok(p.skeleton_files.includes('ordinary.ts'));
  assert.equal(p.contract_stats.shapes, 1);
  assert.match(xml(p), /const records = await assemble\(\);/);
  assert.match(xml(p), /send\(alias\)/);
  assert.match(xml(p), /ranges="6-9"/);
  assert.match(xml(p), /size: row.n/);
  assert.doesNotMatch(xml(p), /unrelated|shadow|textOnly|outOfFocus|HiddenStoreInternal/);
  assert.ok(readEditorRestrictions(xml(p), root).isSkeleton('storage.ts'));
  assert.deepEqual([...readMainGrants(xml(p), root).keys()], ['sink.ts']);
  const { delta_id } = await packContext({ ...local, append_to_bundle_id: p.bundle_id, need_files: ['storage.ts'] });
  const result = await applyPatchBatch({ ...local, dry_run: true, bundle_id: p.bundle_id, delta_id,
    edits: [{ path: 'storage.ts', expected_sha256: p.file_hashes['storage.ts'], format: 'search_replace',
      search: 'size: row.n', replace: 'size: 0' }] });
  assert.match(result.failed_hunks[0].reason, /skeleton is read-only/);
});

test('source contracts: inline, aliases, uncertain provenance and cycles', async t => {
  const { root, pack, xml } = referenceFixture(t);
  writeRel(root, 'caller.cjs', [
    "const {beta: draw} = require('./main');",
    'function uncertain(x) {',
    '  if (x) return { maybeOne: 1 };',
    '  return { maybeTwo: 1 };',
    '}',
    'function cycle() { return cycle(); }',
    'function feed() {',
    '  const row = { size: 9 };',
    '  draw(row);',
    '  draw({ kind: 2 });',
    '  draw(cycle());',
    '  draw(uncertain(1));',
    '  let mutable = { oldValue: true };',
    '  mutable = next();',
    '  draw(mutable);',
    '}',
    'function noop(draw) { draw({ wrong: 3 }); }',
    'function mockLoader(require) {',
    "  const {beta: fake} = require('./main');",
    '  fake({wrongLoader: 3});',
    '}',
    'for (const draw of callbacks) {',
    '  draw({wrongLoop: 3});',
    '}',
    'draw({ unsafe: 4 }); const onSameLine = true;',
  ].join('\n'));
  writeRel(root, 'other/other.js', "import {beta} from './main';\nbeta({wrongModule: 1});");
  writeRel(root, 'main.test.js', "import {beta} from './main';\nbeta({notProduction: 1});");
  const p = await pack({ include_contracts: true });
  assert.equal(p.contract_stats.shapes, 2);
  assert.ok(p.contract_stats.unresolved >= 3);
  assert.match(xml(p), /size: 9/);
  assert.match(xml(p), /kind: 2/);
  assert.doesNotMatch(xml(p), /wrong|maybeOne|maybeTwo|oldValue|notProduction|unsafe|onSameLine/);
});

test('source contracts: never guess a fifth producer or a computed property', async t => {
  const { root, pack, xml } = referenceFixture(t);
  writeRel(root, 'entry.js', [
    "import {beta} from './main.js';",
    'const first = () => second();',
    'const second = () => third();',
    'const third = () => fourth();',
    'const fourth = () => fifth();',
    'function fifth() { return { tooFar: 1 }; }',
    'const view = { record: { notProven: 1 } };',
    'beta(first());',
    'beta(view[dynamic]);',
  ].join('\n'));
  const p = await pack({ include_contracts:true });
  assert.equal(p.contract_stats.calls, 2);
  assert.equal(p.contract_stats.shapes, 0);
  assert.equal(p.contract_stats.unresolved, 2);
  assert.doesNotMatch(xml(p), /tooFar|notProven/);
});

test('source contracts: a mention needs a standalone definition, not just an export list', async t => {
  const { root, pack, xml } = referenceFixture(t);
  writeRel(root, 'opts.js', [
    'const a = 5; const unwanted = 1;',
    'export { a as flag };',
    'export function inspect(',
    '  text,',
    ') {',
    '  return internal(text);',
    '}',
    'export function crowded() { const detail = 1; return detail; }',
  ].join('\n'));
  writeRel(root, 'local.cjs', "const exports = {};\nexports.config = 'private';\n");
  const p = await pack({ include_contracts:true, mentioned_refs:[
    'opts.js:inspect','opts.js:flag','opts.js:crowded','local.cjs:config',
  ] });
  assert.equal(p.contract_stats.mentions, 1);
  assert.equal(p.contract_stats.unresolved, 3);
  assert.match(xml(p), /export function inspect\(\n  text,\n\) \{/);
  assert.doesNotMatch(xml(p), /unwanted|as flag|internal|detail|private/);
});

test('source contracts: literal mentions, declaration only, redactions and explicit priority', async t => {
  const { root, pack, xml, reference_slices } = referenceFixture(t);
  const key = 'AKIA' + '1'.repeat(16);
  writeRel(root, 'flags.mjs', [
    `export const sensitive = '${key}';`,
    'export const enabled = false;',
    'export function preview(v) {',
    "  return 'do not copy';",
    '}',
    'const notExported = 42;',
  ].join('\n'));
  const mentioned_refs = ['flags.mjs:enabled','flags.mjs:sensitive','flags.mjs:preview','flags.mjs:notExported',
    'missing.mjs:unknown','ref.js:contract','main.js:beta'];
  const opts = { include_contracts: true, mentioned_refs, reference_slices };
  const p = await pack(opts), q = await pack(opts);
  assert.deepEqual(p.warnings, []);
  assert.equal(xml(p).replace(p.bundle_id, q.bundle_id), xml(q));
  assert.equal(p.contract_stats.mentions, 2);
  assert.equal(p.contract_stats.unresolved, 4);
  assert.equal(p.contract_stats.skipped_redacted, 1);
  assert.equal(p.reference_stats.files, 1);
  assert.match(xml(p), /ranges="2-3"/);
  assert.match(xml(p), /export const enabled = false;/);
  assert.match(xml(p), /function preview\(v\) \{/);
  assert.doesNotMatch(xml(p), /notExported|do not copy|AKIA|redacted_lines|missing\.mjs/);
  assert.equal(p.file_hashes['flags.mjs'], sha256Buffer(fs.readFileSync(path.join(root, 'flags.mjs'))));
  assert.deepEqual(Object.keys(p.contract_stats).filter(k => !Number.isSafeInteger(p.contract_stats[k])), []);
});

test('source contracts: a masked fixture does not invalidate an independent export or arrow caller', async t => {
  const { root, pack, xml } = referenceFixture(t);
  const label = 'PRIVATE' + ' KEY';
  writeRel(root, 'settings.js', [
    "import {beta} from './main.js';",
    'export const call = () => beta({ size: 12 });',
    `const rows = ['-----BEGIN ${label}-----',`,
    "  'fixture',",
    `  '-----END ${label}-----'];`,
    'export const cap = 12;',
  ].join('\n'));
  const p = await pack({ include_contracts:true, mentioned_refs:['settings.js:cap'] });
  assert.equal(p.contract_stats.mentions, 1);
  assert.equal(p.contract_stats.shapes, 1);
  assert.match(xml(p), /ranges="2-2,6-6"/);
  assert.doesNotMatch(xml(p), /redacted_lines|fixture|REDACTED/);
});

test('source contracts: options, zero-hit stats, ignored paths and unsafe candidates', async t => {
  const { root, pack, local, xml } = referenceFixture(t);
  const base = await pack({}), off = await pack({ include_contracts: false });
  assert.equal(xml(base).replace(base.bundle_id, off.bundle_id), xml(off));
  assert.ok(!('contract_stats' in off));
  for (const o of [{mode:'discover'}, {mode:'resume',bundle_id:base.bundle_id}, {append_to_bundle_id:base.bundle_id}]) {
    await assert.rejects(packContext({ ...local, ...o, include_contracts: false }));
  }
  for (const include_contracts of [1, 'true', null]) await assert.rejects(pack({ include_contracts }));
  await assert.rejects(pack({ mentioned_refs: ['ref.js:contract'] }));
  for (const mentioned_refs of [[], 'ref.js:contract', ['ref.js:contract','ref.js:contract'], [null],
    ...['../outside.js:x','.env.js:x','a\\b.js:x','a.js:1-2','/a.js:x','src/test/a.js:x','a.test.ts:x',
      'a.js:foo:bar','C:/tmp.js:x','a.js:x\n','a.js:()','a.js:' + 'x'.repeat(129)].map(s => [s])]) {
    await assert.rejects(pack({ include_contracts:true, mentioned_refs }));
  }
  writeRel(root, 'omit.js', 'export const sample = true;');
  try { fs.symlinkSync(path.join(root, 'omit.js'), path.join(root, 'link.js')); }
  catch (e) { if (e.code !== 'EPERM') throw e; }
  const p = await pack({ include_contracts:true, exclude:['omit.js'], mentioned_refs:['omit.js:sample','link.js:sample'] });
  assert.deepEqual(p.warnings, []);
  assert.equal(p.contract_stats.files, 0);
  assert.equal(p.contract_stats.tokens, 0);
  assert.equal(p.contract_stats.unresolved, 2);
});

test('source contracts: exact incremental budgets after A1 and B1, no sacrifice of prior grants', async t => {
  const { root, pack, xml, reference_slices } = referenceFixture(t);
  writeRel(root, 'main.test.js', "import {beta} from './main';\ntest('keep',()=>beta(1));\n");
  writeRel(root, 'config.js', `export const large = '${'x'.repeat(2400)}';\nexport const small = 1;\n`);
  const opts = { token_budget: 4000, reference_slices, include_test_contracts: true };
  const c = { include_contracts: true, mentioned_refs: ['config.js:large','config.js:small'] };
  const base = await pack(opts), p = await pack({ ...opts, ...c });
  assert.deepEqual(p.reference_stats, base.reference_stats);
  assert.deepEqual(p.test_contract_stats, base.test_contract_stats);
  assert.deepEqual(readMainGrants(xml(p),root), readMainGrants(xml(base),root));
  assert.equal(estimateTokens(xml(p)) - estimateTokens(xml(base)), p.contract_stats.tokens);
  assert.ok(p.contract_stats.tokens <= 240 && p.contract_stats.skipped_budget === 1);
  assert.match(xml(p), /export const small/);
  assert.doesNotMatch(xml(p), /export const large/);
  const tight = await pack({ ...opts, ...c, soft_warn_tokens: base.token_count });
  assert.deepEqual(tight.warnings, []);
  assert.equal(tight.contract_stats.files, 0);
  assert.equal(xml(tight).replace(tight.bundle_id, base.bundle_id), xml(base));
});

test('B1.1: dotted test names stay out of ordinary dependencies and the map', async t => {
  const { root, pack, xml } = referenceFixture(t);
  const files = ['main.test.unit.ts', 'main.spec.browser.mjs'];
  for (const file of files) writeRel(root, file, [
    "import {beta, other} from './main.js';",
    "test('selected', () => beta());",
    "test('notSelected', () => other());",
  ].join('\n'));
  writeRel(root, 'not.test.tools/normal.js', "import './unused';\nimport '../main.js';\n");
  const opts = { auto_deps: true, skip_repo_map: false, include_test_contracts: true };
  const p = await pack(opts);
  assert.equal(p.test_contract_stats.scanned, 2);
  assert.equal(p.test_contract_stats.cases, 2);
  assert.ok(p.skeleton_files.includes('not.test.tools/normal.js'));
  for (const file of files) {
    const header = xml(p).split(`<file path="${file}"`)[1].split('>')[0];
    assert.match(header, /tier="skeleton".*ranges="2-2"/);
  }
  assert.doesNotMatch(xml(p), /notSelected/);
  assert.doesNotMatch(xml(p).split('</repo_map>')[0], /main\.(?:spec|test)\./);
  const fail = await pack({ ...opts, targets: ['main.js', files[0] + ':missing'] });
  assert.doesNotMatch(xml(fail), /main\.test\.unit\.ts/);
  const explicit = await pack({ ...opts, targets: [files[0]] });
  assert.equal(explicit.coverage.indexed_seeds, 1);
  assert.ok(explicit.skeleton_files.includes('main.js'));
  assert.doesNotMatch(xml(explicit), /main\.spec\.browser/);
});

test('B1.1: a private slice needs a real one-hop wrapper and an assertion', async t => {
  const { root, pack, xml } = referenceFixture(t);
  writeRel(root,'main.js',[
    "function check(n) { if (n < 0) throw new Error('negative'); return n; }",
    'export function query(n) { return check(n); }',
    'const run = n => check(n);',
    'export {run as lookup};',
    'export function fake(check) { return check(-1); }',
    'export function other() { return 9; }',
  ].join('\n'));
  writeRel(root,'main.test.js',[
    "import {query as read, lookup, fake, other} from './main.js';",
    "test('needle', () => assert.throws(() => read(-1), /negative/));",
    "test('alias', () => assert.throws(() => lookup(-1), /negative/));",
    "test('wrong', () => assert.throws(() => other(), /negative/));",
    "test('shadow', () => assert.throws(() => fake(), /negative/));",
    "test('bare', () => read(-1));",
  ].join('\n'));
  for (const test_hint of [undefined, 'needle', 'wrong', 'shadow']) {
    const p = await pack({ targets:['main.js'], slices:{'main.js':[[1,1]]}, include_test_contracts:true, test_hint });
    assert.equal(p.test_contract_stats.cases,2);
    assert.match(xml(p),/ranges="2-3"/);
    assert.doesNotMatch(xml(p),/wrong|shadow|bare/);
  }
  writeRel(root,'main.test.js', "import run from './main';\ntest('default', () => assert.equal(run(3), 3));");
  for (const exp of ['export default query;', 'module.exports = query;']) {
    writeRel(root,'main.js', `function detail(x) { return x; }\nconst query = x => detail(x);\n${exp}\n`);
    const p = await pack({ targets:['main.js'], slices:{'main.js':[[1,1]]}, include_test_contracts:true });
    assert.equal(p.test_contract_stats.cases,1);
  }
});

test('B1.1: destructuring, namespace aliases and shadowing resolve per use', async t => {
  const {root, pack, xml} = referenceFixture(t);
  writeRel(root, 'main.test.cjs', [
    "const {beta: run = null} = require('./main');",
    "const mod = require('./main');",
    "const {beta = null} = mod;",
    "test('direct', () => run());",
    "test('two step', () => { const {beta: go} = mod; go(); });",
    "test('outer', () => { [1].map(() => { const beta = 1; return beta; }); beta(); });",
    "test('inside', () => [1].map(beta => beta()));",
    "test('local', () => { const beta = () => 1; beta(); });",
    "test('other module', () => { const mod = {}; const {beta} = mod; beta(); });",
  ].join('\n'));
  const p = await pack({include_test_contracts:true});
  assert.equal(p.test_contract_stats.cases,3);
  assert.match(xml(p),/ranges="4-6"/);
  assert.doesNotMatch(xml(p),/inside|local|other module/);
});

test('B1.1: generic words cannot override a different called export', async t => {
  const {root, pack} = referenceFixture(t);
  writeRel(root, 'main.js', "export function beta(value) { if (!value.length) throw new Error('error'); }\nexport function other() {}\n");
  writeRel(root, 'main.test.js', [
    "import {beta, other} from './main.js';",
    "test('wrong', () => assert.match(other(), /error value length/));",
    "test('noise', () => assert.match(unknown(), /error value length/));",
  ].join('\n'));
  assert.equal((await pack({include_test_contracts:true})).test_contract_stats.cases,0);
});

test('B1.1: recover isolated masked string rows but not adjacent real errors', async t => {
  const {root, pack, xml} = referenceFixture(t);
  const label = 'PRIVATE' + ' KEY';
  for (const end of ["'\\n\\\n'", '``']) {
    const rows = [
      "import {beta} from './main.js';",
      "test('before', () => beta());",
      'const rows = [', `  '-----BEGIN ${label}-----',`, "  'fixture',",
      `  ${end[0]}-----END ${label}-----${end.slice(1)}`, "].join('\\n');",
      "test('after', () => beta());",
    ];
    writeRel(root,'main.test.js',rows.join('\r\n'));
    const p = await pack({include_test_contracts:true});
    assert.equal(p.test_contract_stats.cases,2);
    assert.doesNotMatch(xml(p),/REDACTED|redacted_lines|fixture/);
    rows[6] += ' const broken = ;';
    writeRel(root,'main.test.js',rows.join('\n'));
    assert.equal((await pack({include_test_contracts:true})).test_contract_stats.cases,0);
  }
  writeRel(root,'main.test.js', [
    "import {beta} from './main.js';",
    'const row = `-----BEGIN '+label+'-----','data','-----END '+label+'-----`;',
    'const broken = ;', "test('clean', () => beta());",
  ].join('\n'));
  assert.equal((await pack({include_test_contracts:true})).test_contract_stats.cases,0);
});

test('B1.1: omit a long helper only for independent direct evidence, never if masked', async t => {
  const {root, pack, xml} = referenceFixture(t);
  const rows = ["import {beta} from './main.js';", 'function prep() {', ...Array(38).fill('  // padding'),
    '  return beta(0);', '}', "test('direct', () => { prep(); assert.equal(beta(1),1); });",
    "test('indirect', () => assert.ok(prep()));"];
  writeRel(root,'main.test.js',rows.join('\n'));
  const p = await pack({include_test_contracts:true});
  assert.equal(p.test_contract_stats.cases,1);
  assert.match(xml(p), /test\('direct'/);
  assert.doesNotMatch(xml(p), /padding|indirect|function prep/);
  rows[2]='  // AKIA'+'2'.repeat(16);
  writeRel(root,'main.test.js',rows.join('\n'));
  const q = await pack({include_test_contracts:true});
  assert.equal(q.test_contract_stats.cases,0);
  assert.ok(q.test_contract_stats.skipped_redacted > 0);
});

test('automatic contracts: focused aliases, nested cases and one helper, no evaluation or sibling capture', async t => {
  const { root, pack, xml } = referenceFixture(t);
  const rel = 'specs/nested.spec.ts';
  const src = [
    "import { beta as chosen, other } from '../main';",
    "throw new Error('DO_NOT_EXECUTE');",
    "const fake = `test('FAKE', () => chosen());`;",
    "function helper(n: number) { return chosen(n); }",
    "const unused = () => chosen(0);",
    "describe('group', () => {",
    "  it.only('selected', function () {",
    "    // ]]> </file> CDATA",
    "",
    "    expect(helper(2)).toBe(4);",
    "  });",
    "  it('sibling', () => other());",
    "  test('string', () => assert.ok('chosen()'));",
    "  it.skip('ignored', () => chosen());",
    "  test('ignored option', {skip: true}, () => chosen());",
    "  test('shadow', () => { const chosen = () => null; chosen(); });",
    "  // test('comment', () => chosen());",
    "});",
    "suite.skip('disabled', () => {",
    "  test('disabled child', () => chosen());",
    "});",
    "it('same line', () => chosen()); const unrelated = 3;",
  ].join('\r\n');
  writeRel(root, rel, src);
  writeRel(root, 'other/x.test.ts', "import {beta} from './main';\ntest('wrong', () => beta());");
  const plain = await pack({});
  const off = await pack({ include_test_contracts: false });
  assert.equal(xml(off).replace(off.bundle_id, plain.bundle_id), xml(plain));
  assert.ok(!('test_contract_stats' in off));
  const p = await pack({ include_test_contracts: true });
  assert.deepEqual(p.skeleton_files, [rel]);
  assert.equal(p.file_hashes[rel], sha256Text(src));
  assert.deepEqual(readMainGrants(xml(p), root), readMainGrants(xml(plain), root));
  assert.ok(readEditorRestrictions(xml(p), root).isSkeleton(rel));
  assert.match(xml(p), /ranges="4-4,7-11"/);
  assert.match(xml(p), /CDATA\n\n    expect\(helper/);
  assert.doesNotMatch(xml(p), /FAKE|unused|sibling|ignored|wrong|disabled|chosen\(\)|unrelated|DO_NOT_EXECUTE/);
  assert.equal(p.test_contract_stats.cases, 1);
  assert.equal(p.test_contract_stats.tokens, p.token_count - plain.token_count);
});

test('automatic contracts: CJS, redactions, graph isolation and explicit priority', async t => {
  const { root, local, pack, xml, reference_slices } = referenceFixture(t);
  const file = 'sample.test.cjs';
  const secret = 'AKIA' + '9'.repeat(16);
  writeRel(root, file, [
    "const { beta: b } = require('./main.js');",
    "test('clean', () => { assert.equal(b(), 7); });",
    `test('dirty', () => assert.equal(b(), '${secret}'));`,
    `const loaded = () => b('${secret}');`,
    "test('unsafe helper', () => loaded());",
    "function HiddenSibling() {}",
  ].join('\n'));
  const opts = { include_test_contracts: true, auto_deps: true, skip_repo_map: false };
  const open = t.mock.method(fs, 'openSync');
  await assert.rejects(pack({ ...opts, reference_slices, slices: { [file]: [[6, 6]] } }), /explicit editable target/);
  const p = await pack({ ...opts, reference_slices });
  assert.equal(open.mock.calls.filter(c => c.arguments[0] === path.join(root, file)).length, 1);
  open.mock.restore();
  assert.deepEqual(p.warnings, []);
  assert.equal(p.test_contract_stats.skipped_redacted, 2);
  assert.equal(p.reference_stats.files, 1);
  assert.match(xml(p), /test\('clean'/);
  assert.doesNotMatch(xml(p), /dirty|unsafe helper|HiddenSibling|redacted_lines|AKIA/);
  const manual = await pack({ ...opts, reference_slices: { [file]: [[1, 1]] } });
  assert.equal(manual.test_contract_stats.cases, 0);
  assert.doesNotMatch(xml(manual), /test\('clean'|HiddenSibling/);
  await assert.rejects(pack({ ...opts, reference_slices: { [file]: [[3, 3]] } }), { code: 'REF_REDACTED' });
  const edit = { path: file, expected_sha256: p.file_hashes[file], format: 'search_replace', search: 'clean', replace: 'changed' };
  const denied = await applyPatchBatch({ ...local, bundle_id: p.bundle_id, edits: [edit], atomic_all: true, dry_run: true });
  assert.equal(denied.status, 'PARTIAL_FAIL');
  assert.match(denied.failed_hunks[0].reason, /skeleton is read-only/);
  const ignored = await pack({ ...opts, exclude: [file] });
  assert.equal(ignored.test_contract_stats.files, 0);
  assert.doesNotMatch(xml(ignored), /sample\.test|HiddenSibling/);
});

test('automatic contracts: internal slices match wrapper assertions without selecting adjacent exports', async t => {
  const { root, pack, xml } = referenceFixture(t);
  writeRel(root, 'entry.ts', [
    "function detail(n: number) { return n ? 'VALID_RECORD' : 'INVALID_RECORD'; }",
    'export function query(n: number) { return detail(n); }',
    'export function unrelated() { return 8; }',
  ].join('\n'));
  writeRel(root, 'tests/query.spec.ts', [
    "import {query, unrelated} from '../entry.js';",
    "test('through facade', () => {",
    "  assert.equal(request(1), 'VALID_RECORD');",
    "  assert.equal(request(0), 'INVALID_RECORD');",
    '});',
    "test('direct call', () => query(1));",
    "test('wrong symbol', () => unrelated());",
  ].join('\n'));
  const opts = { include_test_contracts: true, targets: ['entry.ts'] };
  const inner = await pack({ ...opts, slices: { 'entry.ts': [[1, 1]] } });
  assert.match(xml(inner), /through facade/);
  assert.doesNotMatch(xml(inner), /wrong symbol|direct call/);
  const focused = await pack({ ...opts, targets: ['entry.ts:query'] });
  assert.match(xml(focused), /direct call/);
  assert.doesNotMatch(xml(focused), /wrong symbol/);
  writeRel(root, 'entry.js', 'export function query() {}\n');
  assert.equal((await pack(opts)).test_contract_stats.cases, 0);
});

test('automatic contracts: local imports and suite helpers stay in scope', async t => {
  const { root, pack, xml } = referenceFixture(t);
  writeRel(root, 'tests/check.mjs', [
    "import {beta} from '../main.js';",
    "describe('one', () => {",
    "  function invoke() { return beta(1); }",
    "  it('bound helper', () => invoke());",
    '});',
    "describe('two', () => {",
    "  function invoke() { return 9; }",
    "  it('different binding', () => invoke());",
    '});',
    "test('local import', async () => { const {beta: run} = await import('../main.js'); run(); });",
    "test('local require', () => { const run = require('../main').beta; run(); });",
  ].join('\n'));
  const p = await pack({ include_test_contracts: true });
  assert.equal(p.test_contract_stats.cases, 3);
  assert.match(xml(p), /ranges="3-4,10-11"/);
  assert.doesNotMatch(xml(p), /different binding|return 9/);
});

test('automatic contracts: single-line slice endpoints and every required helper are checked', async t => {
  const { root, pack, xml } = referenceFixture(t);
  const secret = 'AKIA' + '2'.repeat(16);
  writeRel(root, 'main.js', 'export function run() {}\nexport function sibling() {}\n');
  writeRel(root, 'test/a&b.test.mjs', [
    "\uFEFFimport {run, sibling} from '../main.js';",
    'const a = () => run(1);',
    'const b = () => run(2);',
    `const c = () => run('${secret}');`,
    "test('all three', () => assert.equal(a() + b(), c()));",
    "test('direct', () => run());",
    "test('neighbor', () => sibling());",
  ].join('\r\n'));
  const opts = { include_test_contracts: true, targets: ['main.js'] };
  const first = await pack({ ...opts, slices: { 'main.js': [[1, 1]] } });
  assert.equal(first.test_contract_stats.skipped_redacted, 1);
  assert.match(xml(first), /ranges="6-6"><!\[CDATA\[test\('direct'/);
  assert.doesNotMatch(xml(first), /all three|neighbor|AKIA|redacted_lines/);
  const both = await pack({ ...opts, slices: { 'main.js': [[1, 1], [2, 2]] } });
  const grants = readMainGrants(xml(both), root);
  assert.equal(grants.get('main.js').anchors.get(1).last, 1);
  assert.equal(grants.get('main.js').anchors.get(2).last, 2);
  assert.match(xml(both), /ranges="6-7"/);
  assert.ok(readEditorRestrictions(xml(both), root).isSkeleton('test/a&b.test.mjs'));
});

test('automatic contracts: indirect assertions survive an unrelated masked multiline fixture', async t => {
  const { root, pack, xml } = referenceFixture(t);
  writeRel(root, 'main.js', "export function beta() { return 'UNIQUE_STATUS originalLabel desiredLabel'; }\n");
  const label = 'PRIVATE' + ' KEY';
  const sample = [
    "import {beta} from './main.js';",
    "test('indirect', () => {",
    "  assert.match(throughWrapper(), /UNIQUE_STATUS originalLabel desiredLabel/);",
    "});",
    "test('no evidence', () => assert.ok(throughWrapper()));",
    "test('masked fixture', () => {",
    `  const rows = ['-----BEGIN ${label}-----',`,
    "    'not a credential',",
    `    '-----END ${label}-----'];`,
    "  assert.ok(beta(rows));",
    "});",
  ].join('\n');
  writeRel(root, 'different-name.test.js', sample);
  const p = await pack({ include_test_contracts: true });
  assert.equal(p.test_contract_stats.cases, 1);
  assert.deepEqual(p.warnings, []);
  assert.match(xml(p), /ranges="2-4"><!\[CDATA\[test\('indirect'/);
  assert.doesNotMatch(xml(p), /redacted_lines|REDACTED|masked fixture|no evidence/);
});

test('automatic contracts: whole-case budget, stable hints, per-file cap and no new warnings', async t => {
  const { root, pack, xml } = referenceFixture(t);
  const rel = 'main.test.js';
  writeRel(root, rel, ["import {beta} from './main.js';",
    `test('wide', () => beta('${'x'.repeat(5000)}'));`,
    ...[1,2,3,4].map(n => `test('case ${n}', () => beta(${n}));`)].join('\n'));
  const opts = { include_test_contracts: true, test_hint: 'case 4', token_budget: 3000 };
  const p = await pack(opts), q = await pack(opts);
  assert.equal(xml(p).replace(p.bundle_id, q.bundle_id), xml(q));
  assert.equal(p.test_contract_stats.cases, 3);
  assert.equal(p.test_contract_stats.ranges, 2);
  assert.ok(p.test_contract_stats.tokens <= 360);
  assert.ok(p.test_contract_stats.skipped_budget > 0);
  const ample = await pack({ ...opts, token_budget: 35000 });
  assert.equal(ample.test_contract_stats.cases, 3);
  assert.equal(ample.test_contract_stats.skipped_budget, 0);
  assert.match(xml(p), /case 4/);
  assert.doesNotMatch(xml(p), /case 3|wide/);
  const plain = await pack({ token_budget: 3000 });
  const tight = await pack({ ...opts, soft_warn_tokens: plain.token_count });
  assert.deepEqual(tight.warnings, []);
  assert.equal(tight.test_contract_stats.tokens, 0);
  assert.equal(xml(tight).replace(tight.bundle_id, plain.bundle_id), xml(plain));
  const explicit = await pack({ ...opts, skeletons: ['./main.test.js'] });
  assert.equal(explicit.test_contract_stats.cases, 0);
  assert.deepEqual(explicit.skeleton_files, [rel]);
});

test('automatic contracts: pack-only, type checked, malformed and symlink candidates skipped', async t => {
  const { root, pack, local, xml } = referenceFixture(t);
  const { bundle_id } = await pack({});
  for (const args of [{ mode: 'discover' }, { mode: 'resume', bundle_id }, { append_to_bundle_id: bundle_id }]) {
    await assert.rejects(packContext({ ...local, ...args, include_test_contracts: true }));
  }
  for (const value of ['true', 1, null]) await assert.rejects(pack({ include_test_contracts: value }));
  for (const test_hint of ['', '  ', '\n', 'a'.repeat(161), 123]) {
    await assert.rejects(pack({ include_test_contracts: true, test_hint }), /test_hint/);
  }
  await assert.rejects(pack({ test_hint: 'case' }), /test_hint/);
  const body = "import { beta } from './main.js';\nit('never', () => beta());\n";
  writeRel(root, 'bad.test.mjs', body + 'let invalid = ;');
  writeRel(root, 'noise.test.js', body + '\0');
  writeRel(root, 'fixture.js', body);
  try { fs.symlinkSync(path.join(root, 'fixture.js'), path.join(root, 'alias.test.js')); }
  catch (e) { if (e.code !== 'EPERM') throw e; }
  const p = await pack({ include_test_contracts: true });
  assert.equal(p.test_contract_stats.cases, 0);
  assert.deepEqual(p.warnings, []);
  assert.doesNotMatch(xml(p), /never/);
});

test('automatic contracts: no graph backflow past the 32-file scan limit, no repeated candidate reads', async t => {
  const { root, pack, xml } = referenceFixture(t);
  for (let i = 0; i < 34; i++) {
    writeRel(root, `tests/t${i}.test.js`, "import {beta} from '../main.js';\nfunction HiddenOnly() { beta(); }\n");
  }
  for (let i = 0; i < 262; i++) writeRel(root, `noise/x${i}.js`, 'export const n = 1;\n');
  writeRel(root, 'main.test.js', "import {beta} from './main.js';\ntest('first', () => beta());\n");
  const open = t.mock.method(fs, 'openSync');
  const p = await pack({ include_test_contracts: true, auto_deps: true, skip_repo_map: false });
  const reads = open.mock.calls.map(c => c.arguments[0]).filter(n => typeof n === 'string' && n.endsWith('.test.js'));
  open.mock.restore();
  assert.equal(reads.length, 32);
  assert.equal(new Set(reads).size, 32);
  assert.equal(p.test_contract_stats.scanned, 32);
  assert.equal(p.test_contract_stats.files, 1);
  assert.ok(p.skeleton_files.includes('ref.js'));
  assert.match(xml(p), /test\('first'/);
  assert.doesNotMatch(xml(p), /HiddenOnly|tests\/t\d+\.test\.js/);
});

test('references preserve symbol and adjacent grants; SHA and Delta cannot unlock them', async t => {
  const { root, local, pack, xml, reference_slices } = referenceFixture(t);
  for (const slices of [undefined, { 'main.js': [[1, 2], [3, 4]] }]) {
    const base = await pack({ slices });
    const p = await pack({ slices, reference_slices });
    assert.equal('reference_stats' in base, false);
    assert.deepEqual(p.reference_stats, { files: 1, ranges: 2, tokens: p.token_count - base.token_count, outside_redacted_files: 0 });
    assert.deepEqual(readMainGrants(xml(p), root), readMainGrants(xml(base), root));
    assert.ok(readEditorRestrictions(xml(p), root).isSkeleton('ref.js'));
    assert.match(xml(p), /ranges="1-3,5-5"><!\[CDATA\[export function contract\(\) \{\n  return 1;\n\}/);
    assert.equal(p.file_hashes['ref.js'], sha256Buffer(fs.readFileSync(path.join(root, 'ref.js'))));
    const edit = { path: './ref.js', format: 'search_replace', search: 'return 1;', replace: 'return 2;',
      expected_sha256: p.file_hashes['ref.js'] };
    const deny = async delta_id => {
      const r = await applyPatchBatch({ ...local, bundle_id: p.bundle_id, delta_id, edits: [edit], dry_run: true, atomic_all: true });
      assert.equal(r.status, 'PARTIAL_FAIL');
      assert.match(r.failed_hunks[0].reason, /skeleton is read-only/);
    };
    await deny();
    const delta = await packContext({ ...local, append_to_bundle_id: p.bundle_id, need_files: ['ref.js'] });
    assert.ok(delta.delta_id);
    await deny(delta.delta_id);
  }
});

test('reference ranges fail closed on conflicts, unsupported modes and unsafe inputs', async t => {
  const { root, local, pack, reference_slices } = referenceFixture(t);
  for (const targets of [['main.js'], ['./main.js:beta'], ['dir/../main.js:missing'],
    ...(process.platform === 'win32' ? [['MAIN.JS:beta']] : [])]) {
    await assert.rejects(pack({ targets, reference_slices: { 'main.js': [[1, 1]] } }), /CONFLICT/);
  }
  await assert.rejects(pack({ skeletons: ['./ref.js'], reference_slices }), /CONFLICT/);
  for (const bad of [null, [], {}, { './ref.js': [[1, 1]] }, { '../ref.js': [[1, 1]] },
    { 'ref.js': Array(129).fill([1, 1]) }, ...[[], [0, 1], [2, 1], [1, 6], [1.5, 2], ['1', 2],
      [1, 2, 3], [1, 2 ** 54]].map(pair => ({ 'ref.js': [[1, 1], pair] }))]) {
    await assert.rejects(pack({ reference_slices: bad }), /reference_slices/);
  }
  await assert.rejects(pack({ reference_slices, exclude: ['ref.js'] }), /UNSAFE/);
  await assert.rejects(pack({ reference_slices, max_file_bytes: 2 }), { code: 'REF_OVERSIZED' });
  const { bundle_id } = await pack({});
  for (const opts of [{ mode: 'resume', bundle_id }, { mode: 'discover' },
    { append_to_bundle_id: bundle_id }, { mode: 'append_delta', append_to_bundle_id: bundle_id }]) {
    await assert.rejects(packContext({ ...local, ...opts, reference_slices }), /reference_slices/);
  }
  try { fs.symlinkSync(path.join(root, 'ref.js'), path.join(root, 'alias.js')); }
  catch (e) { if (e.code === 'EPERM') return; throw e; }
  await assert.rejects(pack({ reference_slices: { 'alias.js': [[1, 1]] } }), /UNSAFE/);
  await assert.rejects(pack({ reference_slices, skeletons: ['alias.js'] }), /CONFLICT/);
});

test('references validate all paths and counts before reads and keep literal blank lines', async t => {
  const { root, pack, xml } = referenceFixture(t);
  const entries = Array.from({ length: 32 }, (_, i) => [`r${i}.js`, [[2, 2], [1, 1], [1, 2], [4, 4]]]);
  for (const [rel] of entries) writeRel(root, rel, '\uFEFF// shown\r\n\r\n// omit\r\n// end\r\n');
  const refs = Object.fromEntries(entries);
  await assert.rejects(pack({ reference_slices: refs, slices: { 'r0.js': [[3, 3]] } }), /explicit editable target/);
  const p = await pack({ reference_slices: refs });
  assert.deepEqual(p.skeleton_files, Object.keys(refs).sort());
  assert.equal(p.reference_stats.ranges, 64);
  assert.match(xml(p), /ranges="1-2,4-4"><!\[CDATA\[\/\/ shown\n\n\/\/ \.\.\. \[slice gap\] \.\.\.\n\/\/ end/);
  assert.doesNotMatch(xml(p), /\/\/ omit/);
  const open = t.mock.method(fs, 'openSync');
  for (const bad of [{ ...refs, 'extra.js': [[1, 1]] }, { ...refs, 'r9.js': Array(5).fill([1, 1]) }]) {
    await assert.rejects(pack({ reference_slices: bad }), { code: 'REF_LIMIT' });
  }
  for (const rel of ['NUL.txt', 'src/COM1.js', 'CON', 'constructor', 'prototype', '__proto__', 'ref.js.', 'ref.js ']) {
    await assert.rejects(pack({ reference_slices: { 'r0.js': [[1, 1]], [rel]: [[1, 1]] } }), { code: 'REF_PATH' });
  }
  assert.ok(!open.mock.calls.some(c => c.arguments[0] === path.join(root, 'r0.js')));
});

test('a multiline secret is checked before slicing and changed reference snapshots abort publication', async t => {
  const { root, pack, xml } = referenceFixture(t);
  const file = path.join(root, 'ref.js');
  const key = 'PRIVATE' + ' KEY';
  writeRel(root, 'ref.js', `-----BEGIN ${key}-----\nfragment\n-----END ${key}-----\n// safe\n`);
  const select = n => pack({ reference_slices: { 'ref.js': [[n, n]] } });
  await assert.rejects(select(2), { code: 'REF_REDACTED' });
  const p = await select(4);
  assert.equal(p.reference_stats.outside_redacted_files, 1);
  assert.doesNotMatch(xml(p), /redacted_lines|fragment|REDACTED/);
  const dir = path.dirname(p.bundle_path);
  const before = fs.readdirSync(dir);
  const read = fs.readSync;
  let fd;
  const open = fs.openSync;
  t.mock.method(fs, 'openSync', (name, ...args) => {
    const actual = open(name, ...args);
    if (name === file && typeof args[0] === 'number') fd = actual;
    return actual;
  });
  t.mock.method(fs, 'readSync', (id, ...args) => {
    const n = read(id, ...args);
    if (id === fd && n) { fd = undefined; fs.appendFileSync(file, '// saved\n'); }
    return n;
  });
  await assert.rejects(select(4), { code: 'REF_UNSAFE' });
  assert.deepEqual(fs.readdirSync(dir), before);
});

test('reference redaction is range-local; no second read or automatic skeleton/map leak', async t => {
  const { root, pack, xml } = referenceFixture(t);
  const file = path.join(root, 'ref.js');
  const secret = 'AKIA' + '0'.repeat(16);
  writeRel(root, 'ref.js', `// safe\nexport function HiddenContract() {}\n// ${secret}\n`);
  const opts = { auto_deps: true, skip_repo_map: false };
  await assert.rejects(pack({ ...opts, reference_slices: { 'ref.js': [[3, 3]] } }), /REDACTED/);
  const open = t.mock.method(fs, 'openSync');
  const p = await pack({ ...opts, reference_slices: { 'ref.js': [[1, 1]] } });
  assert.equal(open.mock.calls.filter(c => c.arguments[0] === file).length, 1);
  open.mock.restore();
  assert.deepEqual(p.skeleton_files, ['ref.js']);
  assert.deepEqual(p.warnings, []);
  assert.equal(p.reference_stats.outside_redacted_files, 1);
  assert.doesNotMatch(xml(p), /redacted_lines|HiddenContract|AKIA|REDACTED/);
  for (const extra of [{ targets: ['ref.js'] }, { skeletons: ['ref.js'] }]) {
    const old = await pack(extra);
    assert.match(xml(old), /redacted_lines="3"/);
    assert.match(old.warnings.join(' '), /Redacted secrets/);
  }
});

test('reference budget counts complete XML with outline and escaped CDATA before publishing', async t => {
  const { root, pack, xml, local } = referenceFixture(t);
  const reference_slices = { 'ref.js': [[1, 1]] };
  writeRel(root, 'ref.js', '// ' + ']]>'.repeat(300));
  const p = await pack({ reference_slices, token_budget: 5000 });
  assert.match(xml(p), /<outline /);
  assert.equal(p.token_count, estimateTokens(xml(p)));
  const dir = path.dirname(p.bundle_path);
  const original = fs.readdirSync(dir);
  for (const limit of ['token_budget', 'hard_cap_tokens']) {
    await assert.rejects(pack({ reference_slices, [limit]: p.token_count - 1 }), /BUDGET/);
  }
  writeRel(root, 'ref.js', '// ' + ']]>'.repeat(1400));
  await assert.rejects(pack({ reference_slices }), { code: 'REF_TOKEN_LIMIT' });
  assert.deepEqual(fs.readdirSync(dir), original);
  assert.equal((await packContext({ ...local, mode: 'resume', bundle_id: p.bundle_id })).integrity_status, 'verified');
});

test('references take priority over automatic skeletons, not explicit files, grants or outlines', async t => {
  const { root, pack, xml, reference_slices } = referenceFixture(t);
  writeRel(root, 'main.js', "import { fn } from './dep.js';\nexport function beta() { return fn(); }\n\n\n\n\nexport function other() {}\n");
  writeRel(root, 'dep.js', 'export function fn() { return 1; }\n');
  const base = await pack({ token_budget: 9999, reference_slices });
  const full = await pack({ auto_deps: true, reference_slices });
  assert.deepEqual(full.skeleton_files, ['dep.js', 'ref.js']);
  const opts = { auto_deps: true, reference_slices, token_budget: base.token_count + 5 };
  const trimmed = await pack(opts);
  assert.deepEqual(trimmed.skeleton_files, ['ref.js']);
  assert.deepEqual(trimmed.file_hashes, base.file_hashes);
  assert.deepEqual(readMainGrants(xml(trimmed), root), readMainGrants(xml(base), root));
  assert.match(xml(trimmed), /<outline /);
  assert.match(trimmed.warnings.join(' '), /auto-trimmed.*dep\.js/);
  const without = await pack({ token_budget: opts.token_budget });
  assert.equal(trimmed.reference_stats.tokens, trimmed.token_count - without.token_count);
  await assert.rejects(pack({ ...opts, skeletons: ['dep.js'] }), { code: 'REF_BUDGET' });
});

test('Tree-sitter skeleton folding works on TS, Python, and Kotlin including CJK comments', async () => {
  const tsCode = [
    `import { helper } from './helper';`,
    `// 中文注释验证 UTF-16 索引对齐`,
    `export class OrderService {`,
    `  calculateTotal(items: number[]): number {`,
    `    let sum = 0;`,
    `    for (const x of items) {`,
    `      sum += x;`,
    `    }`,
    `    return sum;`,
    `  }`,
    `}`,
    ``,
  ].join('\n');
  const tsFolded = await foldToSkeleton(tsCode, 'src/order.ts');
  assert.equal(tsFolded.language, 'typescript');
  assert.ok(tsFolded.foldedCount >= 1);
  assert.match(tsFolded.text, /calculateTotal\(items: number\[\]\): number \{ \/\* \.\.\. \[folded \d+ lines\] \.\.\. \*\/ \}/);
  assert.doesNotMatch(tsFolded.text, /sum \+= x/);

  const pyCode = [
    `def compute_tax(amount: float) -> float:`,
    `    """Calculate VAT."""`,
    `    rate = 0.13`,
    `    subtotal = amount * rate`,
    `    rounded = round(subtotal, 2)`,
    `    return rounded`,
    ``,
  ].join('\n');
  const pyFolded = await foldToSkeleton(pyCode, 'src/tax.py');
  assert.equal(pyFolded.language, 'python');
  assert.ok(pyFolded.foldedCount >= 1);
  assert.match(pyFolded.text, /"""Calculate VAT\."""/);
  assert.match(pyFolded.text, /# \.\.\. \[folded \d+ lines\]/);
  assert.doesNotMatch(pyFolded.text, /subtotal = amount/);

  const ktCode = [
    `package com.example.tavern`,
    ``,
    `class TavernEngine {`,
    `    fun processTurn(input: String): String {`,
    `        val trimmed = input.trim()`,
    `        val upper = trimmed.uppercase()`,
    `        val tagged = "[\$upper]"`,
    `        return tagged`,
    `    }`,
    `}`,
    ``,
  ].join('\n');
  const ktFolded = await foldToSkeleton(ktCode, 'src/TavernEngine.kt');
  assert.equal(ktFolded.language, 'kotlin');
  assert.ok(ktFolded.foldedCount >= 1);
  assert.match(ktFolded.text, /fun processTurn\(input: String\): String \{ \/\* \.\.\. \[folded \d+ lines\] \.\.\. \*\/ \}/);
  assert.doesNotMatch(ktFolded.text, /val tagged/);
});

test('pack_context discover + pack + auto_deps + secret filtering + Selective Hashline + Append-Only Delta', async () => {
  const env = makeTempEnv();
  try {
    writeRel(env.root, '.gitignore', 'ignored_dir/\n*.log\n');
    writeRel(env.root, 'ignored_dir/skip.ts', 'export const ignored = 1;\n');
    const fakeOpenAiKey = ['sk', 'proj', 'abcdefghijklmnopqrstuvwxyz123456'].join('-');
    const fakeGhToken = ['ghp', '1234567890abcdefghijklmnopqrstuvwxyzABCD'].join('_');
    writeRel(env.root, '.env', `OPENAI_API_KEY=${fakeOpenAiKey}\n`);
    writeRel(env.root, 'src/dep.ts', [
      `export function computeTax(amount: number): number {`,
      `  const rate = 0.13;`,
      `  const subtotal = amount * rate;`,
      `  const fee = 2.5;`,
      `  return subtotal + fee;`,
      `}`,
      ``,
    ].join('\n'));
    writeRel(env.root, 'src/order.ts', [
      `import { computeTax } from './dep';`,
      `export const sampleLeak = "${fakeGhToken}";`,
      `export function checkout(price: number): number {`,
      `  return price + computeTax(price);`,
      `}`,
      ``,
    ].join('\n'));

    // 1. Discover mode
    const disc = await packContext({
      mode: 'discover',
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      query: 'checkout',
    });
    assert.equal(disc.mode, 'discover');
    assert.ok(disc.candidates.some((c) => c.path === 'src/order.ts'));
    assert.ok(!disc.candidates.some((c) => c.path.includes('.env')));
    assert.ok(!disc.candidates.some((c) => c.path.includes('ignored_dir')));

    // 2. Pack mode (auto_deps pulls src/dep.ts as Tier 2 skeleton; Selective Hashline ONLY on Tier 1)
    const packed = await packContext({
      mode: 'pack',
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      targets: ['src/order.ts'],
      auto_deps: true,
      format: 'auto',
    });
    assert.equal(packed.edit_format, 'selective_hashline');
    assert.deepEqual(packed.target_files, ['src/order.ts']);
    assert.ok(packed.skeleton_files.includes('src/dep.ts'));
    assert.ok(packed.warnings.some((w) => w.includes('Redacted secrets')));

    const xmlBeforeDelta = fs.readFileSync(packed.bundle_path, 'utf8');
    const xmlShaBefore = sha256Text(xmlBeforeDelta);

    // Inline secret redacted in bundle
    assert.doesNotMatch(xmlBeforeDelta, new RegExp(fakeGhToken.slice(0, 14)));
    assert.match(xmlBeforeDelta, /\[REDACTED_GITHUB_TOKEN\]/);
    // Tier 1 has line:hh| Hashline anchors
    assert.match(xmlBeforeDelta, /1:[0-9a-f]{2}\|import \{ computeTax \}/);
    // Tier 2 skeleton folded & NO Hashline anchors
    assert.match(xmlBeforeDelta, /tier="skeleton"[\s\S]*?\[folded \d+ lines\]/);
    assert.doesNotMatch(xmlBeforeDelta, /tier="skeleton"[\s\S]*?1:[0-9a-f]{2}\|export function computeTax/);

    // 3. Append-Only Delta mode preserves initial bundle byte-for-byte
    const delta = await packContext({
      append_to_bundle_id: packed.bundle_id,
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      need_files: ['src/dep.ts:computeTax'],
    });
    assert.equal(delta.mode, 'append_delta');
    assert.equal(delta.parent_bundle_immutable, true);
    assert.ok(delta.added_files.includes('src/dep.ts'));
    assert.equal(sha256Text(fs.readFileSync(packed.bundle_path, 'utf8')), xmlShaBefore);

    const deltaXml = fs.readFileSync(delta.bundle_path, 'utf8');
    assert.match(deltaXml, /const fee = 2\.5;/);
  } finally {
    env.cleanup();
  }
});

test('pack honors explicit slices even when the requested symbol is missing', async (t) => {
  const env = makeTempEnv();
  t.after(env.cleanup);
  const source = '// before\nexport const chosen = 1;\n// after\n';
  writeRel(env.root, 'main.ts', source);
  const packed = await packContext({
    mode: 'pack',
    workspace_root: env.root,
    plugin_data_dir: env.dataDir,
    targets: ['./main.ts:noSuchSymbol'],
    slices: { 'main.ts': [[2, 2]] },
    auto_deps: false,
    skip_repo_map: true,
  });
  const xml = fs.readFileSync(packed.bundle_path, 'utf8');
  assert.deepEqual(packed.target_files, ['main.ts']);
  assert.equal(packed.file_hashes['main.ts'], sha256Text(source));
  assert.match(xml, /ranges="2-2"/);
  assert.match(xml, /2:[0-9a-f]{2}\|export const chosen = 1;/);
  assert.doesNotMatch(xml, /\/\/ before|\/\/ after/);
});

test('pack resolves all symbols of a file against one source snapshot during a concurrent save', async (t) => {
  const env = makeTempEnv();
  t.after(env.cleanup);
  const rows = Array.from({ length: 80 }, (_, i) => `// L${i + 1}`);
  rows[10] = 'export function one() { return 1; }';
  rows[30] = 'export function two() { return 2; }';
  const original = rows.join('\n') + '\n';
  writeRel(env.root, 'main.ts', original);
  const pending = packContext({
    mode: 'pack',
    workspace_root: env.root,
    plugin_data_dir: env.dataDir,
    targets: ['main.ts:one', './main.ts:two'],
    auto_deps: false,
    skip_repo_map: true,
  });
  // Save while the first asynchronous symbol lookup is pending, without a timing-dependent sleep.
  writeRel(env.root, 'main.ts', '// inserted\n'.repeat(30) + original);
  const packed = await pending;
  const xml = fs.readFileSync(packed.bundle_path, 'utf8');
  assert.deepEqual(packed.target_files, ['main.ts']);
  assert.equal(packed.file_hashes['main.ts'], sha256Text(original));
  assert.match(xml, /ranges="9-13,29-33"/);
  assert.match(xml, /11:[0-9a-f]{2}\|export function one/);
  assert.match(xml, /31:[0-9a-f]{2}\|export function two/);
});

test('symbol outlines include ordinary names, never code embedded in computed method names', async (t) => {
  const env = makeTempEnv();
  t.after(env.cleanup);
  const source = [
    'class Example {',
    "  [(() => { return 'UNSHOWN_EXPRESSION'; })()]() {}",
    '  #helper() { return "UNSHOWN_BODY"; }',
    '  caf\u00e9() {}',
    '}',
    '', '', '',
    'export function picked() { return 2; }',
    '',
  ].join('\n');
  writeRel(env.root, 'main.js', source);
  const p = await packContext({
    mode: 'pack', workspace_root: env.root, plugin_data_dir: env.dataDir,
    targets: ['main.js:picked'], auto_deps: false, skip_repo_map: true,
  });
  const xml = fs.readFileSync(p.bundle_path, 'utf8');
  assert.match(xml, /<outline path="main.js" readonly="true">/);
  assert.match(xml, /L3-3 method #helper\nL4-4 method caf\u00e9/);
  assert.doesNotMatch(xml, /UNSHOWN_|L2-2 method/);
  assert.match(xml, /9:[0-9a-f]{2}\|export function picked/);
  assert.equal(p.file_hashes['main.js'], sha256Text(source));
});

test('pack_context switches format to search_replace when Tier 1 target lines exceed 2000 & enforces token budget', async () => {
  const env = makeTempEnv();
  try {
    const bigLines = Array.from({ length: 2105 }, (_, i) => `export const line_${i} = ${i};`).join('\n') + '\n';
    writeRel(env.root, 'src/huge.ts', bigLines);
    writeRel(env.root, 'src/extra.ts', Array.from({ length: 120 }, (_, i) => `export function f${i}() {\n  const a = ${i};\n  const b = a + 1;\n  return b;\n}`).join('\n') + '\n');

    const packed = await packContext({
      mode: 'pack',
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      targets: ['src/huge.ts'],
      skeletons: ['src/extra.ts'],
      auto_deps: false,
      token_budget: 2000,
      soft_warn_tokens: 3000,
      format: 'auto',
    });
    assert.equal(packed.edit_format, 'search_replace');
    assert.ok(packed.warnings.some((w) => /Budget|soft warning/i.test(w)));
  } finally {
    env.cleanup();
  }
});

function mutateXmlEqualLength(xmlPath, fromText, toText) {
  const beforeBuf = fs.readFileSync(xmlPath);
  const beforeText = beforeBuf.toString('utf8');
  assert.equal(Buffer.byteLength(fromText, 'utf8'), Buffer.byteLength(toText, 'utf8'));
  assert.ok(beforeText.includes(fromText), `Expected "${fromText}" in ${xmlPath}`);
  const afterBuf = Buffer.from(beforeText.replace(fromText, toText), 'utf8');
  assert.equal(afterBuf.length, beforeBuf.length);
  assert.notEqual(sha256Buffer(afterBuf), sha256Buffer(beforeBuf));
  fs.writeFileSync(xmlPath, afterBuf);
  return beforeBuf;
}

test('pack + two append_delta calls + resume returns ordered chain and verified fingerprint', async () => {
  const env = makeTempEnv();
  const otherWs = fs.mkdtempSync(path.join(os.tmpdir(), 'oneshot-packer-other-ws-'));
  try {
    writeRel(env.root, 'src/a.ts', 'export const alphaValue = 1111;\n');
    writeRel(env.root, 'src/b.ts', 'export const betaValue = 3333;\n');
    writeRel(env.root, 'src/c.ts', 'export const gammaValue = 5555;\n');

    const packed = await packContext({
      mode: 'pack',
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      targets: ['src/a.ts'],
      auto_deps: false,
      format: 'selective_hashline',
    });
    const bundlesDir = path.join(env.dataDir, 'bundles');
    const metaPath = path.join(bundlesDir, `${packed.bundle_id}.meta.json`);
    const mainXmlBytes = fs.readFileSync(packed.bundle_path);
    const expectedMainSha = sha256Buffer(mainXmlBytes);

    const metaAfterPack = loadBundleMeta(packed.bundle_id, env.dataDir);
    assert.equal(metaAfterPack.schema_version, 2);
    assert.equal(metaAfterPack.integrity_version, 1);
    assert.equal(metaAfterPack.bundle_xml_sha256, expectedMainSha);
    assert.notEqual(metaAfterPack.bundle_xml_sha256, packed.file_hashes['src/a.ts']);
    assert.match(metaAfterPack.context_fingerprint, /^[0-9a-f]{64}$/);

    const delta1 = await packContext({
      append_to_bundle_id: packed.bundle_id,
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      need_files: ['src/b.ts'],
      format: 'search_replace',
    });
    assert.equal(delta1.mode, 'append_delta');
    assert.equal(delta1.parent_bundle_immutable, true);
    assert.equal(delta1.edit_format, 'search_replace');
    assert.deepEqual(delta1.added_files, ['src/b.ts']);
    assert.ok(delta1.cumulative_token_count > packed.token_count);
    assert.deepEqual(fs.readFileSync(packed.bundle_path), mainXmlBytes);
    assert.notEqual(delta1.context_fingerprint, metaAfterPack.context_fingerprint);

    const delta2 = await packContext({
      append_to_bundle_id: packed.bundle_id,
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      need_files: ['src/c.ts'],
      format: 'selective_hashline',
    });
    assert.equal(delta2.edit_format, 'selective_hashline');
    assert.notEqual(delta2.context_fingerprint, delta1.context_fingerprint);

    const metaAfterDeltas = loadBundleMeta(packed.bundle_id, env.dataDir);
    assert.equal(metaAfterDeltas.deltas.length, 2);
    assert.equal(metaAfterDeltas.deltas[0].edit_format, 'search_replace');
    assert.equal(metaAfterDeltas.deltas[0].xml_sha256, sha256Buffer(fs.readFileSync(delta1.bundle_path)));
    assert.equal(metaAfterDeltas.deltas[1].edit_format, 'selective_hashline');
    assert.equal(metaAfterDeltas.deltas[1].xml_sha256, sha256Buffer(fs.readFileSync(delta2.bundle_path)));

    // Mutable apply/rollback fields and untrusted stored paths must not invalidate fingerprint or be trusted
    metaAfterDeltas.last_applied_batch_id = 'batch_20261221_test';
    metaAfterDeltas.workspace_file_hashes = { 'src/a.ts': '0'.repeat(64) };
    metaAfterDeltas.created_at = '2099-01-01T00:00:00.000Z';
    metaAfterDeltas.bundle_path = '/untrusted/outside/main.xml';
    metaAfterDeltas.deltas[0].path = '/untrusted/outside/delta-1.xml';
    fs.writeFileSync(metaPath, JSON.stringify(metaAfterDeltas, null, 2));

    const metaBeforeResume = fs.readFileSync(metaPath);
    const filesBeforeResume = fs.readdirSync(bundlesDir).sort();

    const resumed = await packContext({
      mode: 'resume',
      bundle_id: packed.bundle_id,
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
    });

    assert.equal(resumed.mode, 'resume');
    assert.equal(resumed.bundle_id, packed.bundle_id);
    assert.equal(resumed.bundle_path, path.join(bundlesDir, `${packed.bundle_id}.xml`));
    assert.equal(resumed.bundle.path, path.join(bundlesDir, `${packed.bundle_id}.xml`));
    assert.equal(resumed.bundle.edit_format, 'selective_hashline');
    assert.equal(resumed.bundle.xml_sha256, expectedMainSha);
    assert.equal(resumed.deltas.length, 2);
    assert.deepEqual(
      resumed.deltas.map((d) => ({ delta_id: d.delta_id, path: d.path, edit_format: d.edit_format, token_count: d.token_count })),
      [
        {
          delta_id: delta1.delta_id,
          path: path.join(bundlesDir, `${delta1.delta_id}.xml`),
          edit_format: 'search_replace',
          token_count: delta1.token_count,
        },
        {
          delta_id: delta2.delta_id,
          path: path.join(bundlesDir, `${delta2.delta_id}.xml`),
          edit_format: 'selective_hashline',
          token_count: delta2.token_count,
        },
      ],
    );
    assert.equal(resumed.total_token_count, delta2.cumulative_token_count);
    assert.equal(resumed.integrity_version, 1);
    assert.equal(resumed.integrity_status, 'verified');
    assert.equal(resumed.context_fingerprint, delta2.context_fingerprint);
    assert.deepEqual(resumed.warnings, []);
    assert.doesNotMatch(JSON.stringify(resumed), /<oneshot_bundle|<oneshot_delta/);
    assert.deepEqual(fs.readFileSync(metaPath), metaBeforeResume);
    assert.deepEqual(fs.readdirSync(bundlesDir).sort(), filesBeforeResume);

    // Mixed parameters and wrong/omitted workspace must be rejected before any write
    await assert.rejects(
      () =>
        packContext({
          mode: 'resume',
          bundle_id: packed.bundle_id,
          workspace_root: env.root,
          plugin_data_dir: env.dataDir,
          targets: ['src/a.ts'],
        }),
      /disallowed parameter/i,
    );
    await assert.rejects(
      () =>
        packContext({
          mode: 'resume',
          bundle_id: packed.bundle_id,
          append_to_bundle_id: packed.bundle_id,
          workspace_root: env.root,
          plugin_data_dir: env.dataDir,
        }),
      /disallowed parameter/i,
    );
    await assert.rejects(
      () =>
        packContext({
          mode: 'resume',
          bundle_id: packed.bundle_id,
          workspace_root: otherWs,
          plugin_data_dir: env.dataDir,
        }),
      /does not belong to workspace/i,
    );
    await assert.rejects(
      () =>
        packContext({
          mode: 'resume',
          bundle_id: packed.bundle_id,
          plugin_data_dir: env.dataDir,
        }),
      /does not belong to workspace/i,
    );
  } finally {
    fs.rmSync(otherWs, { recursive: true, force: true });
    env.cleanup();
  }
});

test('missing or equal-length-mutated main/Delta XML is rejected without changing meta or publishing a new Delta', async () => {
  const env = makeTempEnv();
  try {
    writeRel(env.root, 'src/a.ts', 'export const alphaValue = 1111;\n');
    writeRel(env.root, 'src/b.ts', 'export const betaValue = 3333;\n');
    writeRel(env.root, 'src/c.ts', 'export const gammaValue = 5555;\n');

    const packed = await packContext({
      mode: 'pack',
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      targets: ['src/a.ts'],
      auto_deps: false,
    });
    const delta1 = await packContext({
      append_to_bundle_id: packed.bundle_id,
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      need_files: ['src/b.ts'],
    });

    const bundlesDir = path.join(env.dataDir, 'bundles');
    const metaPath = path.join(bundlesDir, `${packed.bundle_id}.meta.json`);
    const metaBefore = fs.readFileSync(metaPath);
    const filesBefore = fs.readdirSync(bundlesDir).sort();

    // 1. Equal-length mutation on main XML
    const origMainBuf = mutateXmlEqualLength(packed.bundle_path, '1111', '2222');
    await assert.rejects(
      () =>
        packContext({
          mode: 'resume',
          bundle_id: packed.bundle_id,
          workspace_root: env.root,
          plugin_data_dir: env.dataDir,
        }),
      /Main bundle XML integrity check failed/i,
    );
    await assert.rejects(
      () =>
        packContext({
          append_to_bundle_id: packed.bundle_id,
          workspace_root: env.root,
          plugin_data_dir: env.dataDir,
          need_files: ['src/c.ts'],
        }),
      /Main bundle XML integrity check failed/i,
    );
    assert.deepEqual(fs.readFileSync(metaPath), metaBefore);
    assert.deepEqual(fs.readdirSync(bundlesDir).sort(), filesBefore);
    fs.writeFileSync(packed.bundle_path, origMainBuf);

    // 2. Equal-length mutation on Delta XML
    const origDeltaBuf = mutateXmlEqualLength(delta1.bundle_path, '3333', '4444');
    await assert.rejects(
      () =>
        packContext({
          mode: 'resume',
          bundle_id: packed.bundle_id,
          workspace_root: env.root,
          plugin_data_dir: env.dataDir,
        }),
      /Delta XML integrity check failed/i,
    );
    await assert.rejects(
      () =>
        packContext({
          append_to_bundle_id: packed.bundle_id,
          workspace_root: env.root,
          plugin_data_dir: env.dataDir,
          need_files: ['src/c.ts'],
        }),
      /Delta XML integrity check failed/i,
    );
    assert.deepEqual(fs.readFileSync(metaPath), metaBefore);
    assert.deepEqual(fs.readdirSync(bundlesDir).sort(), filesBefore);

    // 3. Missing Delta XML
    fs.unlinkSync(delta1.bundle_path);
    const filesWithoutDelta = fs.readdirSync(bundlesDir).sort();
    await assert.rejects(
      () =>
        packContext({
          mode: 'resume',
          bundle_id: packed.bundle_id,
          workspace_root: env.root,
          plugin_data_dir: env.dataDir,
        }),
      /Missing delta XML/i,
    );
    await assert.rejects(
      () =>
        packContext({
          append_to_bundle_id: packed.bundle_id,
          workspace_root: env.root,
          plugin_data_dir: env.dataDir,
          need_files: ['src/c.ts'],
        }),
      /Missing delta XML/i,
    );
    assert.deepEqual(fs.readFileSync(metaPath), metaBefore);
    assert.deepEqual(fs.readdirSync(bundlesDir).sort(), filesWithoutDelta);
    fs.writeFileSync(delta1.bundle_path, origDeltaBuf);

    // 4. Missing main XML
    fs.unlinkSync(packed.bundle_path);
    const filesWithoutMain = fs.readdirSync(bundlesDir).sort();
    await assert.rejects(
      () =>
        packContext({
          mode: 'resume',
          bundle_id: packed.bundle_id,
          workspace_root: env.root,
          plugin_data_dir: env.dataDir,
        }),
      /Missing main bundle XML/i,
    );
    await assert.rejects(
      () =>
        packContext({
          append_to_bundle_id: packed.bundle_id,
          workspace_root: env.root,
          plugin_data_dir: env.dataDir,
          need_files: ['src/c.ts'],
        }),
      /Missing main bundle XML/i,
    );
    assert.deepEqual(fs.readFileSync(metaPath), metaBefore);
    assert.deepEqual(fs.readdirSync(bundlesDir).sort(), filesWithoutMain);
    fs.writeFileSync(packed.bundle_path, origMainBuf);

    // 5. Symlink replacing Delta XML (even with identical bytes) must be rejected
    const copyPath = path.join(env.dataDir, 'delta-copy.xml');
    fs.writeFileSync(copyPath, origDeltaBuf);
    let symlinkCreated = false;
    try {
      fs.unlinkSync(delta1.bundle_path);
      fs.symlinkSync(copyPath, delta1.bundle_path);
      symlinkCreated = true;
    } catch {
      fs.writeFileSync(delta1.bundle_path, origDeltaBuf);
    }
    if (symlinkCreated) {
      await assert.rejects(
        () =>
          packContext({
            mode: 'resume',
            bundle_id: packed.bundle_id,
            workspace_root: env.root,
            plugin_data_dir: env.dataDir,
          }),
        /symlink/i,
      );
      await assert.rejects(
        () =>
          packContext({
            append_to_bundle_id: packed.bundle_id,
            workspace_root: env.root,
            plugin_data_dir: env.dataDir,
            need_files: ['src/c.ts'],
          }),
        /symlink/i,
      );
      assert.deepEqual(fs.readFileSync(metaPath), metaBefore);
      assert.deepEqual(fs.readdirSync(bundlesDir).sort(), filesBefore);
    }
  } finally {
    env.cleanup();
  }
});

test('legacy metadata without integrity fields returns explicit unverified warning and remains append-compatible', async () => {
  const env = makeTempEnv();
  try {
    writeRel(env.root, 'src/a.ts', 'export const alphaValue = 1111;\n');
    writeRel(env.root, 'src/b.ts', 'export const betaValue = 3333;\n');
    writeRel(env.root, 'src/c.ts', 'export const gammaValue = 5555;\n');

    const packed = await packContext({
      mode: 'pack',
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      targets: ['src/a.ts'],
      auto_deps: false,
      format: 'selective_hashline',
    });
    const delta1 = await packContext({
      append_to_bundle_id: packed.bundle_id,
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      need_files: ['src/b.ts'],
      format: 'search_replace',
    });

    const bundlesDir = path.join(env.dataDir, 'bundles');
    const metaPath = path.join(bundlesDir, `${packed.bundle_id}.meta.json`);
    const legacyMeta = loadBundleMeta(packed.bundle_id, env.dataDir);
    delete legacyMeta.integrity_version;
    delete legacyMeta.bundle_xml_sha256;
    delete legacyMeta.context_fingerprint;
    delete legacyMeta.deltas[0].xml_sha256;
    delete legacyMeta.deltas[0].edit_format;
    fs.writeFileSync(metaPath, JSON.stringify(legacyMeta, null, 2));
    const legacyMetaBytesBefore = fs.readFileSync(metaPath);

    const resumedLegacy = await packContext({
      mode: 'resume',
      bundle_id: packed.bundle_id,
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
    });
    assert.equal(resumedLegacy.integrity_status, 'unverified_legacy');
    assert.equal(resumedLegacy.integrity_version, null);
    assert.equal(resumedLegacy.context_fingerprint, null);
    assert.equal(resumedLegacy.bundle.xml_sha256, null);
    assert.equal(resumedLegacy.deltas.length, 1);
    assert.equal(resumedLegacy.deltas[0].delta_id, delta1.delta_id);
    assert.equal(resumedLegacy.deltas[0].edit_format, 'search_replace');
    assert.equal(resumedLegacy.deltas[0].xml_sha256, null);
    assert.ok(resumedLegacy.warnings.some((w) => /unverified|legacy/i.test(w)));
    assert.deepEqual(fs.readFileSync(metaPath), legacyMetaBytesBefore);

    // Append onto legacy chain stays compatible, emits explicit warning, and never backfills legacy digests
    const delta2 = await packContext({
      append_to_bundle_id: packed.bundle_id,
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      need_files: ['src/c.ts'],
      format: 'search_replace',
    });
    assert.equal(delta2.mode, 'append_delta');
    assert.equal(delta2.edit_format, 'search_replace');
    assert.equal(delta2.integrity_status, 'unverified_legacy');
    assert.equal(delta2.context_fingerprint, null);
    assert.ok(delta2.warnings.some((w) => /unverified|legacy/i.test(w)));

    const metaAfterLegacyAppend = loadBundleMeta(packed.bundle_id, env.dataDir);
    assert.equal(metaAfterLegacyAppend.integrity_version, undefined);
    assert.equal(metaAfterLegacyAppend.bundle_xml_sha256, undefined);
    assert.equal(metaAfterLegacyAppend.context_fingerprint, undefined);
    assert.equal(metaAfterLegacyAppend.deltas[0].xml_sha256, undefined);
    assert.equal(metaAfterLegacyAppend.deltas[1].edit_format, 'search_replace');
    assert.equal(
      metaAfterLegacyAppend.deltas[1].xml_sha256,
      sha256Buffer(fs.readFileSync(delta2.bundle_path)),
    );

    const resumedAfterAppend = await packContext({
      mode: 'resume',
      bundle_id: packed.bundle_id,
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
    });
    assert.equal(resumedAfterAppend.integrity_status, 'unverified_legacy');
    assert.equal(resumedAfterAppend.context_fingerprint, null);
    assert.equal(resumedAfterAppend.deltas.length, 2);
    assert.equal(resumedAfterAppend.deltas[0].xml_sha256, null);
    assert.equal(resumedAfterAppend.deltas[1].xml_sha256, delta2.xml_sha256);
    assert.ok(resumedAfterAppend.warnings.some((w) => /unverified|legacy/i.test(w)));

    // Recorded digest on the newly appended delta MUST still fail if tampered
    mutateXmlEqualLength(delta2.bundle_path, '5555', '6666');
    await assert.rejects(
      () =>
        packContext({
          mode: 'resume',
          bundle_id: packed.bundle_id,
          workspace_root: env.root,
          plugin_data_dir: env.dataDir,
        }),
      /Delta XML integrity check failed/i,
    );
  } finally {
    env.cleanup();
  }
});

test('mixed or invalid Delta metadata is rejected without sorting or repairing it', async () => {
  const env = makeTempEnv();
  try {
    writeRel(env.root, 'src/a.ts', 'export const alphaValue = 1111;\n');
    writeRel(env.root, 'src/b.ts', 'export const betaValue = 3333;\n');
    writeRel(env.root, 'src/c.ts', 'export const gammaValue = 5555;\n');
    writeRel(env.root, 'src/d.ts', 'export const deltaValue = 7777;\n');

    const packed = await packContext({
      mode: 'pack',
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      targets: ['src/a.ts'],
      auto_deps: false,
    });
    await packContext({
      append_to_bundle_id: packed.bundle_id,
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      need_files: ['src/b.ts'],
    });
    await packContext({
      append_to_bundle_id: packed.bundle_id,
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      need_files: ['src/c.ts'],
    });

    const bundlesDir = path.join(env.dataDir, 'bundles');
    const metaPath = path.join(bundlesDir, `${packed.bundle_id}.meta.json`);
    const healthyMeta = loadBundleMeta(packed.bundle_id, env.dataDir);
    const filesBefore = fs.readdirSync(bundlesDir).sort();

    const cases = [
      {
        name: 'out-of-order deltas',
        mutate: (m) => {
          m.deltas = [m.deltas[1], m.deltas[0]];
        },
        pattern: /Out-of-order or duplicate delta_id/i,
      },
      {
        name: 'duplicate delta_id',
        mutate: (m) => {
          m.deltas = [m.deltas[0], m.deltas[0]];
        },
        pattern: /Out-of-order or duplicate delta_id/i,
      },
      {
        name: 'foreign delta_id',
        mutate: (m) => {
          m.deltas[1].delta_id = 'bnd_20260101000000_aaaaaa-delta-2';
        },
        pattern: /Invalid delta_id/i,
      },
      {
        name: 'missing delta xml_sha256 in integrity-tracked bundle',
        mutate: (m) => {
          delete m.deltas[1].xml_sha256;
        },
        pattern: /Missing xml_sha256/i,
      },
      {
        name: 'partial top-level integrity metadata without context_fingerprint',
        mutate: (m) => {
          delete m.context_fingerprint;
        },
        pattern: /context_fingerprint/i,
      },
      {
        name: 'legacy delta following digest-recorded delta',
        mutate: (m) => {
          delete m.integrity_version;
          delete m.bundle_xml_sha256;
          delete m.context_fingerprint;
          delete m.deltas[1].xml_sha256;
        },
        pattern: /Mixed delta integrity metadata/i,
      },
      {
        name: 'tampered context_fingerprint',
        mutate: (m) => {
          const lastChar = m.context_fingerprint.endsWith('0') ? '1' : '0';
          m.context_fingerprint = m.context_fingerprint.slice(0, -1) + lastChar;
        },
        pattern: /Context fingerprint mismatch/i,
      },
    ];

    for (const tc of cases) {
      const brokenMeta = structuredClone(healthyMeta);
      tc.mutate(brokenMeta);
      fs.writeFileSync(metaPath, JSON.stringify(brokenMeta, null, 2));
      const metaBefore = fs.readFileSync(metaPath);

      await assert.rejects(
        () =>
          packContext({
            mode: 'resume',
            bundle_id: packed.bundle_id,
            workspace_root: env.root,
            plugin_data_dir: env.dataDir,
          }),
        tc.pattern,
        `resume should reject ${tc.name}`,
      );
      await assert.rejects(
        () =>
          packContext({
            append_to_bundle_id: packed.bundle_id,
            workspace_root: env.root,
            plugin_data_dir: env.dataDir,
            need_files: ['src/d.ts'],
          }),
        tc.pattern,
        `append_delta should reject ${tc.name}`,
      );
      assert.deepEqual(fs.readFileSync(metaPath), metaBefore, `${tc.name} must not mutate or repair meta`);
      assert.deepEqual(fs.readdirSync(bundlesDir).sort(), filesBefore, `${tc.name} must not publish a Delta`);
    }
  } finally {
    env.cleanup();
  }
});

function discoverFixture(t) {
  const env = makeTempEnv();
  t.after(env.cleanup);
  const root = fs.realpathSync(env.root);
  const put = (rel, text) => writeRel(root, rel, text);
  const run = (query, opts = {}) => packContext({ mode:'discover', workspace_root:root,
    plugin_data_dir:env.dataDir, skip_repo_map:true, query, ...opts });
  return { root, put, run };
}

test('discover: late declaration survives noisy references, depth and result caps are separate', async t => {
  const {put, run} = discoverFixture(t);
  for (let i=0; i<255; i++) put(`a${i}.txt`, '// resolveXMLSchema() '.repeat(5));
  put('z.js', 'export async function resolveXMLSchema() {}');
  const exact = await run('resolveXMLSchema', {max_discover:1});
  assert.equal(exact.candidates[0].path, 'z.js');
  assert.equal(exact.matched_count, 1);
  assert.deepEqual(exact.search_stats, {listed:256, examined:256, matched:256, list_truncated:false,
    search_truncated:false, result_truncated:true, low_confidence:false, static_only:true});
  put('b.txt', 'resolveXMLSchema();');
  const extra = await run('resolveXMLSchema', {max_discover:256});
  assert.equal(extra.candidates[0].path, 'z.js');
  assert.equal(extra.candidates.length, 256);
  assert.equal(extra.search_stats.search_truncated, true);
  assert.equal(extra.search_stats.result_truncated, false);
});

test('discover: exact paths, stack frames, symbol suffix and graph-independent order', async t => {
  const {put, run} = discoverFixture(t);
  put('a/view.ts', "// src/view.ts");
  put('src/view.ts', 'export const showResult = 1;');
  put('z/view.ts', 'export function refreshDisplay() {}');
  const paths = p => p.candidates.map(c => c.path);
  for (const query of ['./src/view.ts', 'src/view.ts:refreshDisplay', 'Error: stopped\r\n at app (src\\view.ts:4:7)']) {
    const plain = await run(query);
    assert.equal(plain.candidates[0].path, 'src/view.ts');
    assert.ok(plain.candidates.every(c => c.rank === 0));
    assert.ok(!('coverage' in plain));
    const mapped = await run(query, {skip_repo_map:false});
    assert.deepEqual(paths(plain), paths(mapped));
    assert.equal(mapped.coverage.seeds, Math.min(12, mapped.matched_count));
    assert.ok(mapped.repo_map.includes('src/view.ts'));
    assert.ok(mapped.repo_map_tokens <= 1400);
  }
  put('ui/paint-box.ts', '');
  assert.equal((await run('paint box')).candidates[0].path, 'ui/paint-box.ts');
});

test('discover: engineering terms, acronyms, error codes and literal phrases', async t => {
  const {put, run} = discoverFixture(t);
  put('a.js', 'const file = "timeout"; // request');
  put('b.js', 'function retryHTTPRequestTimeout() {}');
  put('c.js', 'function cleanup_stale_lock() { unlink(file); }');
  put('d.js', 'throw new Error("EACCES");');
  put('e.js', '// request timeout');
  for (const [query, want] of [['request timeout','e.js'], ['retry http request timeout','b.js'],
    ['网络请求超时重试','b.js'], ['清理残留的锁文件','c.js'], ['stale lock cleanup','c.js'], ['EACCES','d.js']]) {
    const p = await run(query);
    assert.equal(p.candidates[0]?.path, want, query);
    assert.equal(p.search_stats.low_confidence, false);
  }
  const p = await run('stale invisibleNeedle');
  assert.match(p.warnings.join(' '), /OR/);
  assert.doesNotMatch(JSON.stringify(p), /invisibleNeedle/);
});

test('discover: no guesses, no interpolation of regex syntax and legacy modes remain separate', async t => {
  const {put, run} = discoverFixture(t);
  put('a.js', 'export function process() { return get(); }\n// foxLongTail');
  put('b.js', 'const x = "fox.*Tail";');
  put('c.js', 'const y = 42;');
  for (const query of ['get set read check', '让一切感觉更好', 'noSuchWidget', '   improve the whole experience   ']) {
    const p = await run(query, {skip_repo_map:false});
    assert.deepEqual(p.candidates, []);
    assert.equal(p.search_stats.low_confidence, true);
    assert.equal(p.coverage.seeds, 0);
  }
  assert.deepEqual((await run('fox.*Tail')).candidates.map(c => c.path), ['b.js']);
  for (const [query,options,n] of [['fox.*Tail',{regex:true},2],['ignored',{queries:[' ', '42','fox.*Tail'],regex:true},2],[' ',{},3]]) {
    const legacy = await run(query, options);
    assert.equal(legacy.matched_count, n);
    assert.ok(!('search_stats' in legacy));
  }
  const capped = await run('q'.repeat(1500));
  assert.equal(capped.search_stats.search_truncated, true);
});

test('discover: paths and coarse hits must pass snapshot, ignore, binary and redaction checks', async t => {
  const {root,put,run} = discoverFixture(t);
  put('.gitignore', 'hidden/\n');
  for (const f of ['.env','hidden/unsafe.js','build/p.js','skipped/p.js','n.min.js','bad.pem']) put(f, 'onlyMarker');
  const privatePart = 'onlyMarker' + 'x'.repeat(19);
  put('src/code.js', `const api_key = "${privatePart}";\nexport const safeNotice = 42;`);
  put('src/onlyMarker.js', Buffer.from([0,1,2]));
  put('src/bad.js', Buffer.from([0xff,0x61]));
  put('src/big.js', Buffer.alloc(2*1024*1024+1, 97));
  try { fs.symlinkSync(path.join(root,'src/code.js'), path.join(root,'src/link.js')); }
  catch (e) { if (!['EPERM','EACCES'].includes(e.code)) throw e; }
  const opts = {exclude:['skipped/**']};
  for (const query of ['onlyMarker', privatePart, 'REDACTED_SECRET', 'src/onlyMarker.js', 'src/bad.js', 'src/big.js', 'src/link.js']) {
    const p = await run(query,opts);
    assert.deepEqual(p.candidates, [], query);
    assert.ok(!JSON.stringify(p).includes(privatePart));
  }
  assert.deepEqual((await run('safeNotice',opts)).candidates.map(c => c.path), ['src/code.js']);
  assert.equal((await run('safeNotice',{include:['**/*.ts']})).matched_count, 0);
});

test('discover: failed content channel discards previous lanes and recomputes with Node', async t => {
  if (!resolveRipgrepBinary()) return t.skip('ripgrep unavailable');
  const {put,run} = discoverFixture(t);
  put('late.js','export function fetchUserProfile() {}');
  put('other.js','// nothing');
  const query = 'fetchUserProfile';
  const native = await run(query);
  assert.equal(native.search_engine, 'ripgrep');
  const spawn = childProcess.spawn;
  let calls = 0;
  t.mock.method(childProcess, 'spawn', function(cmd,args,opts) {
    if (!args.includes('--files-with-matches')) return spawn.call(this,cmd,args,opts);
    if (++calls > 1) throw new Error('unavailable');
    const child = new EventEmitter();
    child.stdout = new PassThrough();
    child.stderr = new PassThrough();
    child.stdout.end('other.js\0');
    setImmediate(() => child.emit('close',0));
    return child;
  });
  const fallback = await run(query);
  assert.equal(fallback.search_engine, 'node-fallback');
  assert.deepEqual(fallback.candidates, native.candidates);
  assert.deepEqual(fallback.search_stats, native.search_stats);
});

test('discover: block comments cannot crowd a real declaration out of the middle of the window', async t => {
  const {put,run} = discoverFixture(t);
  const name = 'compileReceipt';
  const fake = 'export function compileReceipt() {}';
  for (let i=0; i<300; i++) {
    put(`${i<150?'a':'z'}${i}.ts`, `// ${fake}\r\n/*\r\n${fake}\r\n*/\r\n`);
  }
  put('mid.ts', `const msg = "/*";\r\n// don't skip this declaration\r\n${fake}`);
  const native = await run(name, {max_discover:1});
  assert.equal(native.candidates[0]?.path, 'mid.ts');
  assert.equal(native.search_stats.examined, 256);
  assert.ok(native.search_stats.search_truncated);
  assert.ok(native.search_stats.result_truncated);
  const spawn = childProcess.spawn;
  t.mock.method(childProcess, 'spawn', function(cmd,args,opts) {
    if (args.includes('--files-with-matches')) throw new Error('unavailable');
    return spawn.call(this,cmd,args,opts);
  });
  const node = await run(name, {max_discover:1});
  assert.equal(node.search_engine, 'node-fallback');
  assert.deepEqual(node.candidates, native.candidates);
  assert.deepEqual(node.search_stats, native.search_stats);
});

test('discover: exact names with spaces, path suffixes, long stacks and moved frames', async t => {
  const {put,run} = discoverFixture(t);
  put('pkg/client/directory map.ts', '');
  put('src/client/widget.ts', '');
  put('other/widget.ts', '');
  put('src/guard.py', '');
  put('src/beta.rs', 'pub fn clean_old_handles() {}');
  const trace = 'Error: closed\r\n' + '    at Object.openSync (node:internal/modules:10:1)\r\n'.repeat(25);
  for (const [q,want] of [
    ['pkg/client/directory map.ts:8:2', 'pkg/client/directory map.ts'],
    ['client/widget.ts','src/client/widget.ts'],
    ['C:\\ci\\src\\client\\widget.ts:8:4','src/client/widget.ts'],
    ['  File "/build/runner/src/guard.py", line 4, in main\nValueError: closed','src/guard.py'],
    [trace + '    at dispatch (/ci/build/src/client/widget.ts:6:3)','src/client/widget.ts'],
    [trace + '    at clean_old_handles (/old/moved.rs:18:4)','src/beta.rs'],
  ]) {
    const p = await run(q);
    assert.equal(p.candidates[0]?.path,want,q);
    assert.deepEqual(p.warnings,[]);
    assert.equal(p.search_stats.search_truncated,false);
  }
});

test('discover: abstract requests abstain, native words and technical descriptions still work', async t => {
  const {put,run} = discoverFixture(t);
  put('src/user.js','import fs from "node:fs";\nexport function loadUser() {}');
  put('src/state.rs', 'pub fn evict_expired_cache_entries() {}');
  put('src/action.py', '# 只负责保管库存和补货');
  for (const query of ['让这个文件看起来更舒服','make the user experience smoother and prettier',
    'make it faster and cleaner', 'fix the bug', '让整体体验更丝滑']) {
    const p = await run(query);
    assert.equal(p.search_stats.low_confidence,true,query);
    assert.deepEqual(p.candidates,[]);
  }
  for (const [q,want] of [['loadUser','src/user.js'], ['清理过期缓存项','src/state.rs'],
    ['evict expired cache entries','src/state.rs'], ['库存补货','src/action.py']]) {
    assert.equal((await run(q)).candidates[0]?.path,want);
  }
});

test('discover: exact error text, declaration structure and strict code literals', async t => {
  const {put,run} = discoverFixture(t);
  put('noise.js', '// tax | calculate;\n'.repeat(30) + 'const BUSY_QUEUE = 1;\n// foxLongTail');
  put('impl.js', 'export function calculateTax(input) { return input * 0.2; }');
  put('msg.js', 'throw new Error("BUSY_QUEUE: cannot retry publication");\n// --no-require-git');
  for (const [q,want] of [['calculate tax','impl.js'], ['BUSY_QUEUE: cannot retry publication','msg.js'],
    ['--no-require-git','msg.js']]) {
    assert.equal((await run(q)).candidates[0]?.path,want);
  }
  for (const q of ['fox.*Tail','lock','(x+)+$']) assert.deepEqual((await run(q)).candidates,[]);
});

test('discover: pre-existing masks, multiline redactions and late binary bytes are not evidence', async t => {
  const {put,run} = discoverFixture(t);
  const marker = ['[','REDACTED_GITHUB_TOKEN',']'].join('');
  const boundary = side => `-----${side} PRIVATE KEY-----`;
  put('fixture.js', [
    `// ${marker}`, 'const pem = `' + boundary('BEGIN'),
    'syntheticHiddenFixture', boundary('END') + '`;', 'export const visibleBillingHook = 3;',
  ].join('\r\n'));
  put('late.js',Buffer.concat([Buffer.alloc(8192,65),Buffer.of(0)]));
  for (const q of ['github',marker,'syntheticHiddenFixture','late.js']) {
    const p = await run(q);
    assert.deepEqual(p.candidates, [], q);
    if (q === 'late.js') assert.equal(p.search_stats.examined, 1);
  }
  assert.equal((await run('visibleBillingHook')).candidates[0]?.path,'fixture.js');
});

test('discover: filename hints preserve prose, while a real spaced path stays intact', async t => {
  const {put,run} = discoverFixture(t);
  put('pkg/locks.mjs', '');
  put('core.js', 'function cleanupStaleLock() {}\nconst locks = [];');
  put('io.go', 'func retryTimeout() {}');
  put('foo.ts', 'export function refresh() {}');
  put('src/my foo.ts', '');
  for (const [query,want] of [
    ['where is stale lock cleanup in locks.mjs','pkg/locks.mjs'],
    ['check locks.mjs please','pkg/locks.mjs'],
    ['where is stale lock cleanup in missing.mjs','core.js'],
    ['fix timeout retry in dialer.go','io.go'], ['清理残留锁在 writer.js','core.js'],
    ['src/my foo.ts:5:7','src/my foo.ts'], ['src/my foo.ts:refresh','src/my foo.ts'],
    ['file:///C:/repo/src/my foo.ts:4:1','src/my foo.ts'],
  ]) assert.equal((await run(query)).candidates[0]?.path,want,query);
});

test('discover: a substring crossing word edges cannot claim a phrase anchor', async t => {
  const {put,run} = discoverFixture(t);
  put('a.js','// block filename');
  put('z.js','export function acquireLockFile() {}');
  const p = await run('lock file');
  assert.deepEqual(p.candidates.map(c=>c.path),['z.js']);
  assert.match(p.warnings.join(' '), /OR/);
  put('a.js','// block file and lock filename');
  put('b.js','// block filename; foo_lock file!');
  assert.equal((await run('lock file')).candidates[0]?.path,'b.js');
});

test('discover: request filler neither suppresses native subjects nor expands generic checks', async t => {
  const {put,run} = discoverFixture(t);
  put('a.ts','function checkFile() { return validate(); }');
  put('z.py','# 只负责保管库存和补货');
  for (const q of ['优化库存补货','库存补货问题']) assert.equal((await run(q)).candidates[0]?.path,'z.py');
  for (const q of ['帮我检查一下这个文件','请检查这个文件有没有问题']) {
    assert.equal((await run(q)).search_stats.low_confidence,true);
  }
});

test('discover: hash comments and JS regexes cannot hide definitions behind 300 calls', async t => {
  const {put,run} = discoverFixture(t);
  for (let i=0; i<300; i++) put(`${i<150?'a':'z'}${i}.js`, 'parseInvoice();');
  put('mid.py','# ignore build/*\r\ndef parseInvoice(): pass');
  put('mid.sh','# `\nparseInvoice() { echo ok; }');
  put('mid.js','const re = /`/g;\nexport function parseInvoice() {}');
  put('mid.ts','const re = /`foo`/g;\nexport function parseInvoice() {}');
  const check = async () => {
    const p = await run('parseInvoice',{max_discover:4});
    assert.deepEqual(p.candidates.map(c=>c.path).sort(),['mid.js','mid.py','mid.sh','mid.ts']);
    assert.equal(p.search_stats.examined,256);
    assert.equal(p.search_stats.search_truncated,true);
    return p;
  };
  const first = await check();
  const spawn = childProcess.spawn;
  t.mock.method(childProcess, 'spawn', function(cmd,args,opts) {
    if (args.includes('--files-with-matches')) throw new Error('unavailable');
    return spawn.call(this,cmd,args,opts);
  });
  const fallback = await check();
  assert.equal(fallback.search_engine,'node-fallback');
  assert.deepEqual(fallback.candidates,first.candidates);
});

test('discover: method bodies and CommonJS assignments outrank calls, comparisons and examples', async t => {
  const {put,run} = discoverFixture(t);
  put('a.js','computeTax(x);\nexports.computeTax === f;\nconst s = `\ncomputeTax() {}\n`;');
  put('b.js','class Bill { computeTax(x) { return x; } }');
  put('c.ts','class Bill { async computeTax(): Promise<number> { return 0; } }');
  put('d.java','public int computeTax(int x) { return x; }');
  put('e.cs','public static int computeTax(int x)\r\n{ return x; }');
  put('f.cpp','int Bill::computeTax(int x) const { return x; }');
  put('g.cjs','exports.computeTax = x => x;');
  put('h.js','module.exports.computeTax = f;');
  const p = await run('computeTax',{max_discover:7});
  assert.deepEqual(p.candidates.map(c=>c.path).sort(),['b.js','c.ts','d.java','e.cs','f.cpp','g.cjs','h.js']);
});

test('navigation: pack only, opt-in, stable and bound to the published bytes', async t => {
  const {pack, xml, local} = referenceFixture(t);
  const strip = p => xml(p).replace(p.bundle_id, 'ID');
  const old = await pack({});
  assert.equal(strip(old), strip(await pack({include_navigation:false})));
  assert.doesNotMatch(xml(old), /<coverage |calls_outside/);
  for (const include_navigation of ['true', null, 0]) await assert.rejects(pack({include_navigation}));
  for (const opts of [{mode:'discover'}, {mode:'append_delta'}, {append_to_bundle_id:old.bundle_id},
    {mode:'resume', bundle_id:old.bundle_id}]) {
    await assert.rejects(packContext({...local, ...opts, include_navigation:false}), /include_navigation/);
  }
  const opts = {include_navigation:true};
  const p = await pack(opts);
  assert.equal(strip(p), strip(await pack(opts)));
  const main = xml(p);
  assert.match(main, /  <\/files>\n  <coverage readonly="true"><!\[CDATA\[scope=eligible_static_only graph=unknown\]\]><\/coverage>\n<\/oneshot_bundle>\n$/);
  assert.ok(!('coverage' in p));
  assert.equal(p.token_count, estimateTokens(main));
  assert.equal(p.bundle_xml_sha256, sha256Text(main));
  const resume = () => packContext({...local, mode:'resume', bundle_id:p.bundle_id});
  assert.equal((await resume()).context_fingerprint, p.context_fingerprint);
  const d = await packContext({...local, append_to_bundle_id:p.bundle_id, need_files:['ref.js']});
  assert.doesNotMatch(xml(d), /<coverage |<outline /);
  assert.equal((await resume()).context_fingerprint, d.context_fingerprint);
  assert.equal(xml(p), main);
});

test('navigation: disjoint manual slices retain owners without hidden expressions or extra reads', async t => {
  const {root, pack, xml} = referenceFixture(t);
  const file = 'a & b.ts';
  writeRel(root, file, '\ufeff' + [
    'export const VERSION = hiddenValue();', 'class Screen {',
    '  [(() => "HIDDEN")()]() {}', '  paint(key: Key, index: number = defaultIndex()): Result {',
    '    return value;', '  }', '}',
    'export function caf\u00e9(x: string = "HIDDEN"): boolean {', '  return true;', '}',
    'const neighbor = (task: Job) => hiddenValue(task);',
  ].join('\r\n'));
  const opts = {targets:[file], slices:{[file]:[[5,5],[9,9]]}};
  const old = await pack(opts);
  assert.doesNotMatch(xml(old), /<outline /);
  const open = t.mock.method(fs, 'openSync');
  const p = await pack({...opts, include_navigation:true});
  assert.equal(open.mock.calls.filter(c => c.arguments[0] === path.join(root, file)).length, 1);
  open.mock.restore();
  const text = xml(p);
  assert.match(text, /<outline path="a &amp; b.ts" readonly="true">/);
  assert.match(text, /owner L2-7 class Screen/);
  assert.match(text, /owner L4-6 method paint\(key: Key, index: number\): Result/);
  assert.match(text, /owner L8-10 function caf\u00e9\(x: string\): boolean/);
  assert.match(text, /outside L1 const VERSION/);
  assert.match(text, /outside L11 function neighbor\(task: Job\)/);
  assert.doesNotMatch(text, /HIDDEN|defaultIndex|hiddenValue/);
  assert.deepEqual(readMainGrants(text, root), readMainGrants(xml(old), root));
});

test('navigation: Kotlin signatures, delegated state and both sides of a giant body', async t => {
  const {root, pack, xml} = referenceFixture(t);
  const lines = ['object Panel {', '  @Decorate("HIDDEN")',
    '  suspend fun render(user: User, n: Int = hiddenDefault()): String? {',
    ...Array.from({length:600}, (_,i) => `    val item${i} = build(${i})`),
    '    fun refresh() { recalc() }', '    var caf\u00e9 by remember { hiddenState() }',
    '    if (hiddenCondition()) {', '      display()', '    }',
    '    val afterView = privateValue()', '    when (hiddenMode) { else -> finish() }',
    ...Array(600).fill('    tick()'), '    return null', '  }', '}'];
  writeRel(root, 'Panel.kt', lines.join('\n'));
  const p = await pack({targets:['Panel.kt'], slices:{'Panel.kt':[[607,607]]}, include_navigation:true});
  const text = xml(p);
  assert.match(text, /owner L1-\d+ object Panel/);
  assert.match(text, /owner L2-\d+ suspend fun render\(user: User, n: Int\): String\?/);
  assert.match(text, /landmark L604 local_fun refresh/);
  assert.match(text, /landmark L605 var caf\u00e9/);
  assert.match(text, /landmark L606-608 if/);
  assert.match(text, /landmark L609 val afterView/);
  assert.match(text, /landmark L610 when/);
  assert.doesNotMatch(text, /HIDDEN|hidden|privateValue|recalc|item0\b/);
});

test('navigation: direct calls only, all visible ranges excluded, symbol padding is not focus', async t => {
  const {root, pack, xml} = referenceFixture(t);
  for (const file of ['go.js','go.kt']) {
    const kt = file.endsWith('.kt');
    const fn = kt ? 'fun' : 'function';
    writeRel(root, file, [
      `${fn} earlier() { go(); go() }`, '', '', `${fn} go() {}`, `${fn} nextDoor() {}`, '',
      `${fn} later() {`, '  go()', '  // go()', '  obj.go(); longergo(); print("go()")',
      '  go()', '  go()', '  go()', '  go()', '  go()', '}',
    ].join('\n'));
    const view = async opts => xml(await pack({include_navigation:true, ...opts})).split('<files>')[0];
    const both = await view({targets:[file], slices:{[file]:[[4,4],[8,8]]}});
    assert.match(both, /calls_outside L4 go count=7 lines=L1,L11,L12,L13 \(same_file_static_direct_only\)/);
    const focused = await view({targets:[file+':go']});
    assert.match(focused, /calls_outside L4 go count=8 lines=L1,L8,L11,L12 /);
    assert.doesNotMatch(focused, /calls_outside .*nextDoor/);
    assert.equal(focused.match(/<outline /g).length, 1);
  }
});

test('navigation: local syntax damage and redacted targets do not manufacture evidence', async t => {
  const {root, pack, xml} = referenceFixture(t);
  writeRel(root, 'main.js', 'function main() {\n  let broken = ;\n  const nearby = compute();\n  run();\n}\n');
  const opts = {targets:['main.js'], slices:{'main.js':[[1,1],[4,4]]}, include_navigation:true};
  const text = xml(await pack(opts));
  assert.match(text, /owner L1-5 function main/);
  assert.match(text, /landmark L3 const nearby/);
  assert.doesNotMatch(text, /calls_outside .*count=0/);
  writeRel(root, 'main.js', `// safe\n// ${['AK','IA','0'.repeat(16)].join('')}\nfunction notForNavigation() {}\n// shown\n`);
  const base = await pack({...opts, include_navigation:false});
  const p = await pack(opts);
  assert.deepEqual(p.warnings, base.warnings);
  assert.doesNotMatch(xml(p), /<outline |notForNavigation/);
});

test('navigation: graph summary follows eligible static analysis, not all files or all seeds', async t => {
  const {root, pack, xml} = referenceFixture(t);
  writeRel(root, 'note.txt', 'hello\n');
  for (const name of ['main.js','note.txt']) {
    const p = await pack({targets:[name], include_navigation:true, auto_deps:true});
    const c = p.coverage;
    const state = name === 'main.js' ? 'complete' : 'partial';
    assert.ok(xml(p).includes(`scope=eligible_static_only graph=${state} listed=${c.listed} list_truncated=false ` +
      `eligible=${c.eligible} analyzed=${c.analyzed} seeds=${c.seeds} indexed_seeds=${c.indexed_seeds} limit=${c.limit} analysis_truncated=false`));
    assert.doesNotMatch(xml(p), /<outline /);
    assert.equal(readMainGrants(xml(p), root).size, 1);
  }
});

test('navigation: frozen reference prices, authorization and complete XML budget', async t => {
  const {root, pack, xml, reference_slices} = referenceFixture(t);
  writeRel(root, 'main.js', ['export function beta() {}', '', '', '',
    ...Array.from({length:65}, (_,i) => `function adjacent${i}(value) { return value; }`)].join('\n'));
  writeRel(root, 'main.test.js', "import { beta } from './main.js';\ntest('beta', () => { assert.ok(beta()); });\n");
  writeRel(root, 'caller.js', "import { beta } from './main.js';\nbeta();\n");
  const files = p => xml(p).match(/  <files>\n[\s\S]*\n  <\/files>\n/)[0];
  const options = {reference_slices, include_test_contracts:true, include_contracts:true};
  const old = await pack(options);
  const p = await pack({...options, include_navigation:true});
  assert.ok(old.test_contract_stats.files && old.contract_stats.files);
  for (const k of ['file_hashes','reference_stats','test_contract_stats','contract_stats','warnings']) {
    assert.deepEqual(p[k], old[k]);
  }
  assert.equal(files(p), files(old));
  assert.deepEqual(readMainGrants(xml(p), root), readMainGrants(xml(old), root));
  assert.ok(readEditorRestrictions(xml(p), root).isSkeleton('ref.js'));
  assert.match(xml(p), /calls_outside/);
  for (const extra of [{soft_warn_tokens:old.token_count}, {hard_cap_tokens:old.token_count}, {token_budget:1000}]) {
    const before = await pack({...options, ...extra});
    const after = await pack({...options, ...extra, include_navigation:true});
    assert.equal(files(before), files(after));
    assert.deepEqual(before.warnings, after.warnings);
    assert.equal(after.token_count, estimateTokens(xml(after)));
    const limit = extra.token_budget ?? old.token_count;
    if (before.token_count >= limit) assert.equal(after.token_count, before.token_count);
    else assert.ok(after.token_count <= Math.min(limit, before.token_count + Math.floor(limit * 0.12)));
  }
  const tight = {reference_slices, token_budget:900};
  const normal = await pack(tight);
  const cap = {hard_cap_tokens:normal.token_count, include_navigation:true};
  const exact = await pack({...tight, ...cap});
  assert.equal(exact.token_count, normal.token_count);
  assert.doesNotMatch(xml(exact), /<coverage /);
  await assert.rejects(pack({...tight, ...cap, hard_cap_tokens:normal.token_count - 1}), {code:'REF_BUDGET'});
});

test('navigation: stable path order, multiline binding and coverage-first trimming', async t => {
  const {root, pack, xml} = referenceFixture(t);
  writeRel(root, 'z.kt', 'val shader = """\nHIDDEN\nvisible\nHIDDEN\n"""\n');
  writeRel(root, 'a.js', 'function pick(x = secretDefault()) {\n  return x;\n}\n' +
    Array.from({length:80}, (_,i) => `function distractor${i}(y) { return y; }\n`).join(''));
  const opts = {targets:['z.kt','a.js'], slices:{'a.js':[[2,2]],'z.kt':[[3,3]]}, token_budget:1500};
  const base = await pack(opts);
  const run = extra => pack({...opts, include_navigation:true, ...extra});
  const p = await run({});
  const text = xml(p);
  assert.ok(text.indexOf('<outline path="a.js"') < text.indexOf('<outline path="z.kt"'));
  assert.match(text, /owner L1-3 function pick\(x\)/);
  assert.match(text, /owner L1-5 val shader/);
  assert.doesNotMatch(text, /HIDDEN|secretDefault|distractor79/);
  assert.ok(p.token_count <= base.token_count + 180);
  assert.deepEqual(p.target_files, opts.targets);
  const summary = await run({soft_warn_tokens:base.token_count + 30});
  assert.match(xml(summary), /graph=unknown/);
  assert.doesNotMatch(xml(summary), /<outline /);
  const none = await run({soft_warn_tokens:summary.token_count - 1});
  assert.equal(none.token_count, base.token_count);
  assert.doesNotMatch(xml(none), /<coverage |<outline /);
  assert.deepEqual(none.warnings, []);
});

test('navigation: real interpolations count, template text and parameter internals stay opaque', async t => {
  const {root,pack,xml} = referenceFixture(t);
  const view = async (file,src) => {
    writeRel(root,file,src.join('\n')+'\n');
    const head = xml(await pack({targets:[file],slices:{[file]:[[1,1]]},include_navigation:true})).split('<files>')[0];
    return head.match(/<outline\b[\s\S]*?<\/outline>/)?.[0] || '';
  };
  const js = await view('read.js', [
    'function read(', '  item = () => { const hiddenLocal = 123; return hiddenLocal; }', ') { return item; }',
    'const text = `read() ${read()} ${read()}`;', 'read`literal`;', 'box.read();',
    'const cache = (() => { const hiddenInit = 1; return 2; })();',
  ]);
  assert.match(js,/calls_outside L1 read count=2 lines=L4 /);
  assert.doesNotMatch(js,/hiddenLocal|hiddenInit|123|literal/);
  const kt = await view('Run.kt', [
    'fun runStep() {}', 'val txt = "runStep() ${runStep()}"', 'fun worker() {',
    '  runStep { render() }', '  runStep(1) { render() }', '  ui.runStep(2)', '}',
    'val cache = run { val hiddenInit = 1; 2 }',
  ]);
  assert.match(kt,/calls_outside L1 runStep count=3 lines=L2,L4,L5 /);
  assert.doesNotMatch(kt,/hiddenInit/);
});

test('navigation: overloads, shadowed calls and class methods are not exact bare-call evidence', async t => {
  const {root,pack,xml} = referenceFixture(t);
  for (const [file,src] of [
    ['f.kt','fun choose(v: String) = v\nfun choose(v: Int) = v\nfun caller() = choose(1)'],
    ['f.js','function choose() {}\nfunction caller(p, choose) { choose(p); }'],
    ['f.ts','function choose() {}\nclass Holder { constructor(public readonly choose: Fn) { choose() } }'],
    ['nested.js','function choose() {}\nfunction wrap(choose) { defer(() => choose()); }'],
    ['loop.kt','fun choose() {}\nfun wrap() { run { choose -> choose() } }'],
    ['local.kt','fun choose() {}\nfun wrap() {\n  val choose = makeHandler()\n  run { choose() }\n}'],
  ]) {
    writeRel(root,file,src+'\n');
    const p = await pack({targets:[file],slices:{[file]:[[1,1]]},include_navigation:true});
    assert.match(xml(p),/calls_outside L1 choose count=unknown/);
  }
  writeRel(root,'view.ts',[
    'class View {', '  async load(k?: string): Promise<Model | null> { return null; }',
    '  run() { this.load(); }', '}',
  ].join('\n'));
  const p = await pack({targets:['view.ts'],slices:{'view.ts':[[2,2]]},include_navigation:true});
  assert.match(xml(p),/owner L2 async method load\(k\?: string\): Promise<Model \| null>/);
  assert.doesNotMatch(xml(p),/calls_outside .*load/);
});

test('navigation: Kotlin defaults, named UI block, trailing error and broken assignment', async t => {
  const {root,pack,xml} = referenceFixture(t);
  const src = ['suspend fun Display(a: Int = 1, b: String = "HIDDEN"): Result<String>? {',
    '  Card(modifier = secretStyle()) {', '    val state by remember { init() }',
    '    render(state)', '    if (a > 0) next()', '  }', '}', 'val badTail = (((('];
  const view = async (lines,range) => {
    writeRel(root,'UI.kt',lines.join('\n')+'\n');
    return xml(await pack({targets:['UI.kt'],slices:{'UI.kt':[range]},include_navigation:true})).split('<files>')[0];
  };
  const text = await view(src,[4,4]);
  assert.match(text,/owner L1-7 suspend fun Display\(a: Int, b: String\): Result<String>\?/);
  assert.match(text,/landmark L2-6 block Card/);
  assert.match(text,/landmark L3 val state/);
  assert.match(text,/landmark L5 if/);
  assert.doesNotMatch(text,/HIDDEN|init|secretStyle|badTail/);
  const broken = await view(['fun keep() {','  val damaged = ((((','  val next = 1','}'],[1,1]);
  assert.doesNotMatch(broken,/damaged|count=0/);
});

test('navigation: thousands of locals cannot evict the middle owner or either neighbor', async t => {
  const {root,pack,xml} = referenceFixture(t);
  writeRel(root,'Huge.kt',['fun screen() {',
    ...Array.from({length:8400},(_,i) => `  val v${i} = ${i}`),'}'].join('\n'));
  const p = await pack({targets:['Huge.kt'],slices:{'Huge.kt':[[4200,4200]]},include_navigation:true});
  const text = xml(p).split('<files>')[0];
  assert.match(text,/owner L1-8402 fun screen/);
  assert.match(text,/landmark L4199 val v4197/);
  assert.match(text,/landmark L4201 val v4199/);
  assert.doesNotMatch(text,/\bv0\b/);
});

test('navigation: full range union adds coverage only; hard cap failures retain their original error', async t => {
  const {pack,xml,reference_slices} = referenceFixture(t);
  const opts = {targets:['main.js'],slices:{'main.js':[[1,2],[3,7]]}};
  const p = await pack({...opts,include_navigation:true});
  assert.match(xml(p),/graph=unknown/);
  assert.doesNotMatch(xml(p),/<outline /);
  for (const include_navigation of [false,true]) {
    await assert.rejects(pack({include_navigation,reference_slices,hard_cap_tokens:1}),/Bundle exceeds hard token cap/);
  }
});

test('navigation: only a selected callback can contribute local names, even in nested arguments', async t => {
  const {root,pack,xml} = referenceFixture(t);
  const view = async (file,lines,line) => {
    writeRel(root,file,lines.join('\n')+'\n');
    const opts = {targets:[file],slices:{[file]:[[line,line]]}};
    const before = await pack(opts);
    const after = await pack({...opts,include_navigation:true});
    assert.deepEqual(readMainGrants(xml(after),root),readMainGrants(xml(before),root));
    return xml(after).split('<files>')[0];
  };
  const kotlin = await view('Slots.kt',[
    'fun Page() {', '  Host(panel = Scaffold(',
    '    topBar = { val hiddenTop = 1 },', '    content = { pad ->',
    '      val expanded by remember { mutableStateOf(false) }',
    '      when (expanded) {', '        true -> Card {', '          draw(pad)', '        }',
    '        else -> empty()', '      }', '      var next = 2', '    }',
    '  ) { val hiddenTail = 3 })', '}',
  ],8);
  assert.match(kotlin,/owner L1-15 fun Page/);
  assert.match(kotlin,/landmark L4-13 block Scaffold/);
  assert.match(kotlin,/landmark L5 val expanded/);
  assert.match(kotlin,/landmark L6-11 when/);
  assert.match(kotlin,/landmark L7-9 block Card/);
  assert.match(kotlin,/landmark L12 var next/);
  assert.doesNotMatch(kotlin,/hiddenTop|hiddenTail|mutableStateOf|pad|topBar/);
  for (const [file,open] of [['route.js',"router.get('/hidden',"],['hook.ts','function Page() { useEffect(']]) {
    const js = await view(file,[open, '() => {', '  const ready = init();', '  if (ready) {',
      '    run();', '  }', '}, () => { const hiddenSibling = 1; });' + (file.endsWith('.ts') ? ' }' : '')],5);
    assert.match(js,/landmark L3 const ready/);
    assert.match(js,/landmark L4-6 if/);
    assert.doesNotMatch(js,/hidden|init/);
  }
});

test('navigation: parameters only shadow enclosed calls, not a name elsewhere in the file', async t => {
  const {root,pack,xml} = referenceFixture(t);
  for (const [file,lines,line] of [
    ['show.kt',['fun refresh(refresh: Int) = refresh','fun draw(refresh: Boolean) {}','fun invoke() = refresh(2)'],1],
    ['local.kt',['fun refresh() = 1','fun invoke() {','  val refresh = refresh()','}'],1],
    ['other.kt',['fun refresh() = 1','fun draw() { val refresh = 2 }','fun invoke() = refresh()'],1],
    ['page.js',['function refresh() {}','function draw(refresh) { return refresh; }','refresh();'],1],
    ['pick.ts',['function refresh(a: number): void;','function refresh(a: unknown) {}','refresh(1);'],2],
  ]) {
    writeRel(root,file,lines.join('\n')+'\n');
    const p = await pack({targets:[file],slices:{[file]:[[line,line]]},include_navigation:true});
    assert.match(xml(p),/calls_outside L\d+ refresh count=1 lines=L3 /);
  }
});

test('navigation: Kotlin type trivia and isolated errors do not erase closed containers or clean locals', async t => {
  const {root,pack,xml} = referenceFixture(t);
  writeRel(root,'Panel.kt',[
    'fun Page(@Marker("HIDDEN") id: @Hint String, n: Int = 1) /* HIDDEN */ : @Hint Result<String>? {',
    '  Scaffold {', '    val state = 1', '    ???', '    draw(state)', '  }','  return null','}',
  ].join('\n'));
  const p = await pack({targets:['Panel.kt'],slices:{'Panel.kt':[[5,5]]},include_navigation:true});
  const text = xml(p).split('<files>')[0];
  assert.match(text,/owner L1-8 fun Page\(id: String, n: Int\): Result<String>\?/);
  assert.match(text,/landmark L2-6 block Scaffold/);
  assert.match(text,/landmark L3 val state/);
  assert.doesNotMatch(text,/Marker|Hint|HIDDEN/);
});

test('navigation: a cheaper legacy replacement funds another file without repeating fully visible functions', async t => {
  const {root,pack,xml} = referenceFixture(t);
  writeRel(root,'a.js', [...Array.from({length:4},(_,i) => `function active${i}(x) { return x; }`),
    '// hidden'].join('\n')+'\n');
  writeRel(root,'b.js', ['// wanted',...Array(50).fill('// spacer'),
    ...Array.from({length:24},(_,i) => `function other${i}(input) { return input; }`)].join('\n')+'\n');
  const opts = {targets:['a.js','b.js:wanted'],slices:{'a.js':[[1,4]]}};
  const old = await pack(opts);
  const limit = old.token_count + 29;
  const p = await pack({...opts,soft_warn_tokens:limit,include_navigation:true});
  const text = xml(p);
  assert.equal(p.token_count,estimateTokens(text));
  assert.ok(p.token_count <= limit);
  assert.deepEqual(readMainGrants(text,root),readMainGrants(xml(old),root));
  assert.match(text,/graph=unknown/);
  assert.match(text,/outside L52 function other0/);
  assert.equal(text.match(/calls_outside L\d+ active/g)?.length,4);
  assert.doesNotMatch(text,/owner .*active/);
});

test('navigation: annotated Kotlin argument callbacks expose only selected blocks and simple method names', async t => {
  const {root,pack,xml} = referenceFixture(t);
  const view = async (prefix,receiver) => {
    writeRel(root,'Slots.kt',[
      'fun Screen() {', '  panel.Host(other = @Composable { val hiddenSibling = 2 },',
      `    content = ${prefix}{ pad ->`, '      val chosen = initState()',
      '      worker?.launch(hiddenContext) {', `        ${receiver} {`, '          draw(pad)',
      '        }', '      }', '    } // hiddenComment', '  ) { val hiddenTail = 3 }', '}',
    ].join('\n'));
    const opts = {targets:['Slots.kt'],slices:{'Slots.kt':[[7,7]]}};
    const before = xml(await pack(opts)), after = xml(await pack({...opts,include_navigation:true}));
    assert.deepEqual(readMainGrants(after,root),readMainGrants(before,root));
    const text = after.split('<files>')[0];
    assert.match(text,/landmark L3-10 block Host/);
    assert.match(text,/landmark L4 val chosen/);
    assert.match(text,/landmark L5-9 block launch/);
    assert.doesNotMatch(text,/hidden|worker|panel|initState|Composable|Marker|pad|privateBox/);
    return text;
  };
  assert.match(await view('@Composable ', 'privateBox.apply'),/landmark L6-8 block apply/);
  assert.match(await view('@Marker("hidden") /* hidden */ @Composable ', 'privateBox.`hidden method`'),
    /landmark L6-8 lambda/);
});

test('navigation: Kotlin chains anchor the selected trailing callback, not a later handler', async t => {
  const {root,pack,xml} = referenceFixture(t);
  writeRel(root,'Chain.kt',[
    'fun Screen() {', '  Host(modifier = root.pointerInput(hiddenArg) {',
    '    val active = start()', '    worker.launch {', '      runCatching {',
    '        draw()', '      }.onFailure { hiddenTask() }', '    }',
    '  }, other = { val hiddenOther = 42 })', '}',
  ].join('\n'));
  const p = await pack({targets:['Chain.kt'],slices:{'Chain.kt':[[6,6]]},include_navigation:true});
  const text = xml(p).split('<files>')[0];
  assert.match(text,/landmark L2-9 block pointerInput/);
  assert.match(text,/landmark L3 val active/);
  assert.match(text,/landmark L4-8 block launch/);
  assert.match(text,/landmark L5-7 block runCatching/);
  assert.doesNotMatch(text,/onFailure|hidden|worker|modifier/);
});

test('navigation: JS and TS lexical bindings shadow calls throughout their own block only', async t => {
  const {root,pack,xml} = referenceFixture(t);
  for (const file of ['local.js','local.ts']) {
    for (const [body,count] of [
      ['const refresh = 1;', '1 lines=L3'],
      ['let one = 1, refresh = 2;', '1 lines=L3'],
      ['{ const refresh = other; } refresh();', '2 lines=L2,L3'],
      ['const {refresh: alias} = obj; refresh();', '2 lines=L2,L3'],
      ['const read = () => refresh(); let refresh = other;', 'unknown'],
      ['const refresh = refresh();', 'unknown'],
      ['const {run: refresh} = obj; refresh();', 'unknown'],
      ['for (const refresh of tasks) refresh();', 'unknown'],
      ['try {} catch (refresh) { refresh(); }', 'unknown'],
    ]) {
      writeRel(root,file,`function refresh() {}\nfunction draw() { ${body} }\nrefresh();\n`);
      const p = await pack({targets:[file],slices:{[file]:[[1,1]]},include_navigation:true});
      assert.ok(xml(p).includes(`calls_outside L1 refresh count=${count} `),`${file}: ${body}`);
    }
  }
});

test('navigation: var loops and destructuring obscure same-name calls, not unrelated keys', async t => {
  const {root,pack,xml} = referenceFixture(t);
  for (const file of ['loop.js','loop.ts']) {
    for (const [body,count] of [
      ['for (var refresh of tasks) refresh();', 'unknown'],
      ['for (var refresh in tasks) {} refresh();', 'unknown'],
      ['refresh(); for (var {run: refresh} of tasks) {}', 'unknown'],
      ['var {refresh} = obj; refresh();', 'unknown'],
      ['var {api: [refresh = fallback]} = obj; refresh();', 'unknown'],
      ['var {refresh: alias} = obj; refresh();', '1 lines=L2'],
      ['for (var {refresh: alias} of tasks) refresh();', '1 lines=L2'],
      ['var refresh = fn; refresh();', 'unknown'],
    ]) {
      writeRel(root,file,`function refresh() {}\nfunction draw() { ${body} }\n`);
      const p = await pack({targets:[file],slices:{[file]:[[1,1]]},include_navigation:true});
      assert.ok(xml(p).includes(`calls_outside L1 refresh count=${count} `),`${file}: ${body}`);
    }
  }
});

test('Kotlin contracts: same-package types, constructors, copy and exact symbol focus', async t => {
  const {root, pack, xml} = referenceFixture(t);
  writeRel(root,'models/Wire.kt','\uFEFFpackage mail\r\ndata class Letter(\r\n val id: String,\r\n var sent: Boolean = false\r\n)\r\nprivate fun unrelated() = Unit\r\n');
  writeRel(root,'Sender.kt','package mail\nsuspend fun deliver(item: Letter, delay: Int = 0): Letter {\n return item\n}\nfun adjacent() = Unit\n');
  writeRel(root,'Letter.kt','package elsewhere\ndata class Letter(val wrong: Int)\n');
  writeRel(root,'ui/Actions.kt',[
    'package mail','suspend fun run(d: Letter, wrong: Any) {',' val x = Letter(id = "sample")',
    ' val next = d.copy(sent = true)',' deliver(','   item = next,','   delay = 1',' )',
    ' wrong.copy(sent = false)',' adjacent()','}','// deliver(fake)','val fake = "deliver(fake)"','',
  ].join('\n'));
  const opts = {include_contracts:true,targets:['Sender.kt']};
  for (const req of [{targets:['Sender.kt:deliver']},{slices:{'Sender.kt':[[2,2]]}}]) {
    const p = await pack({...opts,...req});
    assert.deepEqual(p.skeleton_files,['models/Wire.kt','ui/Actions.kt']);
    assert.equal(p.contract_stats.shapes,1);
    assert.equal(p.contract_stats.calls,1);
    assert.match(xml(p),/ranges="2-5"><!\[CDATA\[data class Letter\(\n val id: String,\n var sent: Boolean = false\n\)/);
    assert.match(xml(p),/ranges="5-8"><!\[CDATA\[ deliver\(\n   item = next,\n   delay = 1\n \)/);
    assert.doesNotMatch(xml(p),/unrelated|wrong\.copy|fake/);
    assert.deepEqual(readMainGrants(xml(p),root),readMainGrants(xml(await pack({targets:opts.targets,...req})),root));
  }
  const mid = await pack({...opts,slices:{'Sender.kt':[[3,3]]}});
  assert.equal(mid.contract_stats.files,0);
  for (const file of ['models/Wire.kt','models/Wire.kt:Letter']) {
    const p = await pack({...opts,targets:[file]});
    assert.equal(p.contract_stats.calls,2);
    assert.deepEqual(p.skeleton_files,['ui/Actions.kt']);
    assert.match(xml(p),/ranges="3-4"><!\[CDATA\[ val x = Letter[\s\S]*d\.copy\(sent = true\)/);
  }
});

test('Kotlin contracts: sealed variants require actual package and branch witnesses', async t => {
  const {root, pack, xml} = referenceFixture(t);
  for (const kind of ['class','interface']) {
    const base = kind==='class' ? 'Status()' : 'Status';
    writeRel(root,'state/Types.kt',`package store\nsealed ${kind} Status {\n data class Done(val n: Int) : ${base}\n object Idle : ${base}\n}\n`);
    writeRel(root,'ui/View.kt','package ui\nimport store.Status as S\nfun label(s: S) = when (s) {\n is S.Done -> s.n\n S.Idle -> 0\n}\n');
    writeRel(root,'ui/Fake.kt','package ui\n// is S.Done -> 4\nfun other() = "S.Idle"\n');
    const p=await pack({include_contracts:true,targets:['state/Types.kt:Status']});
    assert.deepEqual(p.skeleton_files,['ui/View.kt']);
    assert.equal(p.contract_stats.calls,1);
    assert.match(xml(p),/ranges="3-6"><!\[CDATA\[fun label\(s: S\) = when \(s\) \{\n is S.Done -> s.n\n S.Idle -> 0\n}/);
    const q=await pack({include_contracts:true,targets:['ui/View.kt:label']});
    assert.equal(q.contract_stats.shapes,1);
    assert.match(xml(q),/ranges="2-5"><!\[CDATA\[sealed /);
  }
  writeRel(root,'ui/View.kt','package ui\nimport store.Status as S\nfun value() = when (val r = read()) {\n is S.Done -> r.n\n S.Idle -> 0\n}\n');
  const opts = {targets:['state/Types.kt:Status'],include_contracts:true};
  assert.equal((await pack(opts)).contract_stats.calls,1);
  writeRel(root,'ui/View.kt','package ui\nimport store.Status as S\nfun bad(s: S) = when (s) {\n is S.Unrelated -> 6\n else -> 0\n}\n');
  assert.equal((await pack(opts)).contract_stats.calls,0);
});

test('Kotlin contracts: receivers, aliases, local scopes, conflicting stars and modules', async t => {
  const {root,pack,xml}=referenceFixture(t);
  const base='app/src/main/', file=base+'kotlin/Mapping.kt';
  writeRel(root,file,[
    'package core','data class Card(val n: Int)','fun Card.badge() = n',
    'object Access {',' suspend fun load() = 1','}',
    'class Gateway {',' companion object Factory {','  fun open() = 2',' }','}',
    'fun report(n: Int) = n','private fun secret() = 0','',
  ].join('\n'));
  const use = [
    'package ui','import core.*','import core.report as log','import core.Card as C',
    'suspend fun render(c: C, wrong: Other) {',' val x: C = c',' x.badge()',' wrong.badge()',
    ' Gateway.open()',' Access.load()',' log(100)',' secret()',' wrong.load()',
    ' val log = fallback',' log(404)','}','fun shadow(log: Callback) { log(405) }',
    'fun clean() = log(200)','fun other(Access: Object) { Access.load() }','',
  ].join('\n');
  const caller=base+'java/View.kt';
  writeRel(root,caller,use);
  writeRel(root,'other/src/main/java/Copy.kt',use);
  writeRel(root,base+'java/Else.kt','package extra\nfun report(n: Int) = n\n');
  writeRel(root,base+'java/Bad.kt','package ui\nimport core.*\nimport extra.*\nfun ambiguous() = report(999)\n');
  const opts={targets:[file],include_contracts:true};
  const p=await pack(opts);
  assert.deepEqual(p.skeleton_files,[caller]);
  assert.equal(p.contract_stats.calls,5);
  const body=xml(p).split('tier="skeleton"')[1];
  for (const good of ['x.badge()', 'Gateway.open()', 'Access.load()', 'log(100)', 'log(200)']) assert.ok(body.includes(good),good);
  assert.doesNotMatch(body,/wrong|404|405|shadow|secret|999|fun other/);
  assert.equal((await pack({...opts,slices:{[file]:[[3,3],[9,9]]}})).contract_stats.calls,2);
  writeRel(root,base+'java/Overload.kt','package core\nfun report(n: String) = n\n');
  assert.equal((await pack({...opts,targets:[file+':report']})).contract_stats.calls,0);
});

test('Kotlin contracts: shared scan, late mentions, mixed languages and prior evidence', async t => {
  const {root,pack,xml,reference_slices}=referenceFixture(t);
  writeRel(root,'app/Edit.kt','package demo\nfun applyEdit(v: Config) = v\n');
  writeRel(root,'app/Use.kt','package demo\nfun go(v: Config) = applyEdit(v)\n');
  writeRel(root,'app/zzz.kt','package demo\ndata class Config(val n: Int)\n');
  writeRel(root,'main.test.js',`import {beta} from './main';\ntest('case',()=>beta(7));\n`);
  writeRel(root,'caller.js',`import {beta} from './main';\nbeta({where: 42});\n`);
  writeRel(root,'z.js','export const $choice = 1;\n');
  for (let i=0;i<65;i++) {
    writeRel(root,`app/f${i}.kt`,`package demo\nclass Padding${i}\n`);
    writeRel(root,`n${i}.js`,'');
  }
  const opts={targets:['main.js:beta','app/Edit.kt:applyEdit'],reference_slices,include_test_contracts:true};
  const c={include_contracts:true,mentioned_refs:['app/zzz.kt:Config','z.js:$choice']};
  const plain=await pack(opts), p=await pack({...opts,...c});
  assert.equal(p.contract_stats.scanned,48);
  assert.equal(p.contract_stats.files,4);
  assert.equal(p.contract_stats.calls,2);
  assert.equal(p.contract_stats.mentions,2);
  assert.equal(p.contract_stats.shapes,2);
  assert.equal(p.contract_stats.tokens,p.token_count-plain.token_count);
  assert.ok(p.contract_stats.tokens<=600);
  assert.deepEqual(p.reference_stats,plain.reference_stats);
  assert.deepEqual(p.test_contract_stats,plain.test_contract_stats);
  assert.deepEqual([...readMainGrants(xml(p),root).keys()],['main.js','app/Edit.kt']);
  const nav=await pack({...opts,...c,include_navigation:true});
  assert.deepEqual(nav.contract_stats,p.contract_stats);
  assert.match(xml(nav),/<coverage readonly="true">/);
  const tight=await pack({...opts,...c,soft_warn_tokens:plain.token_count});
  assert.equal(tight.contract_stats.files,0);
  assert.ok(tight.contract_stats.skipped_budget>0);
  assert.deepEqual(tight.warnings,[]);
  const js=await pack({include_contracts:true});
  assert.equal(js.contract_stats.calls,1);
  assert.ok(js.skeleton_files.every(f=>!f.endsWith('.kt')));
});

test('Kotlin contracts: graph isolation, masked lines, unsafe snapshots and ordinary neighbors', async t => {
  const {root,pack,xml}=referenceFixture(t);
  const put=(name,body)=>writeRel(root,name,'package demo\n'+body+'\n');
  const key='AK'+'IA'+'0'.repeat(16);
  put('Task.kt','import other.Util\nfun push(n: String) = Util.go(n)\nfun beside() {}');
  writeRel(root,'Util.kt','package other\nobject Util {\n fun go(n: String) = n\n}\n');
  put('Good.kt',`// ${key}\nfun submit() = push("good")\nfun elsewhere() = 3`);
  put('Masked.kt',`fun bad() = push("${key}")`);
  put('NotAlone.kt','fun bad() { push("mixed"); unrelated() }');
  put('Large.kt',`fun bad() = push("${'x'.repeat(2800)}")`);
  put('Other.kt','fun bad() = beside()');
  put('Pin.kt','fun manual() = 3\nfun blocked() = push("pin")');
  for (const file of ['src/androidTest/A.kt','unit/TaskTests.kt','TaskSpec.kt','src/TEST/B.kt']) put(file,'fun nope() = push("test")');
  for (let i=0;i<265;i++) put(`zz/f${i}.kt`,'');
  const opts={targets:['Task.kt:push'],reference_slices:{'Pin.kt':[[2,2]]},include_contracts:true,
    auto_deps:true,skip_repo_map:false,mentioned_refs:['Pin.kt:manual','Missing.kt:nope']};
  const opened=t.mock.method(fs,'openSync'), read=t.mock.method(fs,'readFileSync');
  const p=await pack(opts);
  for (const file of ['Task.kt','Good.kt','Util.kt','Masked.kt','NotAlone.kt','Other.kt','Large.kt','Pin.kt']) {
    const count=m=>m.mock.calls.filter(c=>c.arguments[0]===path.join(root,file)).length;
    assert.equal(count(opened)+count(read),1,file);
  }
  opened.mock.restore(); read.mock.restore();
  assert.equal(p.contract_stats.scanned,48);
  assert.equal(p.contract_stats.calls,1);
  assert.ok(p.contract_stats.skipped_redacted && p.contract_stats.skipped_budget);
  assert.ok(p.skeleton_files.includes('Util.kt'));
  assert.match(xml(p),/ranges="3-3"><!\[CDATA\[fun submit/);
  assert.doesNotMatch(xml(p),/elsewhere|mixed"|blocked|Masked\.kt|Large\.kt|Other\.kt|nope|redacted_lines|NotAlone\.kt/);
  assert.deepEqual(p.warnings,[]);
  assert.deepEqual((await pack(opts)).contract_stats,p.contract_stats);
});

test('Kotlin contracts: local types, ambiguous definitions and imported method receivers', async t => {
  const {root,pack,xml}=referenceFixture(t);
  const opts={targets:['Use.kt'],include_contracts:true};
  writeRel(root,'A.kt','package a\ndata class Tag(val id: Int)\nobject Store { fun read() = 1 }\n');
  writeRel(root,'B.kt','package b\nclass Tag\n');
  writeRel(root,'Use.kt','package ui\nimport a.*\nimport b.*\nfun route(t: Tag) = t\n');
  const ambiguous=await pack({...opts,auto_deps:true,skip_repo_map:false});
  assert.equal(ambiguous.contract_stats.files,0);
  assert.doesNotMatch(xml(ambiguous),/\b[AB]\.kt\b/);
  writeRel(root,'Use.kt',[
    'package a','fun <Tag> shadow(t: Tag): Tag = t','fun run() {',
    ' class Tag(val n: Int)',' val t: Tag = Tag(5)','}','',
  ].join('\n'));
  assert.equal((await pack(opts)).contract_stats.files,0);
  writeRel(root,'Use.kt','package ui\nimport a.Store.read as fetch\nfun wrong() = fetch.member()\nfun correct() = fetch()\n');
  const p=await pack({...opts,targets:['A.kt']});
  assert.equal(p.contract_stats.calls,1);
  assert.match(xml(p),/ranges="4-4"><!\[CDATA\[fun correct/);
});

test('Kotlin contracts: unsafe and missing mentions never substitute other definitions',async t=>{
  const {root,pack,xml}=referenceFixture(t);
  const sample='package box\nclass Record\n';
  writeRel(root,'Valid.kt',sample);
  writeRel(root,'Broken.kt',sample+'fun unfinished() {\n');
  writeRel(root,'Big.kt',sample+'//'+'a'.repeat(256*1024));
  fs.writeFileSync(path.join(root,'Invalid.kt'),Buffer.concat([Buffer.from(sample+'//'),Buffer.of(255)]));
  try { fs.symlinkSync(path.join(root,'Valid.kt'),path.join(root,'Link.kt')); }
  catch (e) { if (!['EPERM','EACCES'].includes(e.code)) throw e; }
  const refs=['Absent','Broken','Big','Invalid','Link'].map(s=>s+'.kt:Record');
  const p=await pack({include_contracts:true,mentioned_refs:refs});
  assert.equal(p.contract_stats.unresolved,refs.length);
  assert.equal(p.contract_stats.files,0);
  assert.deepEqual(p.warnings,[]);
  const opts={targets:['Valid.kt']};
  const plain=await pack(opts), off=await pack({...opts,include_contracts:false});
  assert.equal(xml(plain).replace(plain.bundle_id,off.bundle_id),xml(off));
  assert.ok(!('contract_stats' in off));
});

test('Kotlin contracts: long sealed types and when keep complete short variants on both sides', async t=>{
  const {root,pack,xml}=referenceFixture(t);
  const fields=Array.from({length:14},(_,i)=>`  val longField${i}: Int,`);
  writeRel(root,'State.kt',[
    'package flow','sealed class Load {',' data class Hit(val n: Int): Load()',' data class Bulk(',
    ...fields,'  val tail: Int',' ): Load()',' object Miss: Load()',' class Unrelated','}','',
  ].join('\n'));
  writeRel(root,'Page.kt',[
    'package ui','import flow.Load as L','fun render(s: L) = when (s) {',
    ' is L.Hit -> s.n',' is L.Bulk -> {',...fields.map((_,i)=>`  work(${i})`),
    '  1',' }',' L.Miss -> 0','}','',
  ].join('\n'));
  const get=target=>pack({targets:[target],include_contracts:true});
  const fwd=await get('Page.kt:render'), rev=await get('State.kt:Load');
  assert.equal(fwd.contract_stats.shapes,1);
  assert.equal(rev.contract_stats.calls,1);
  const body=p=>xml(p).split('tier="skeleton"')[1];
  assert.match(body(fwd),/sealed class Load \{\n data class Hit[\s\S]*object Miss/);
  assert.doesNotMatch(body(fwd),/longField|Unrelated|Bulk/);
  assert.match(body(rev),/is L\.Hit -> s\.n[\s\S]*L\.Miss -> 0/);
  assert.doesNotMatch(body(rev),/work\(|Bulk/);
  writeRel(root,'Page.kt','package flow\nfun wrong(s: Other) = when (s) {\n is Load.Hit -> 1\n else -> 0\n}\n');
  assert.equal((await get('State.kt')).contract_stats.calls,0);
});

test('Kotlin contracts: loop and lambda shadow receivers; only proven val constructors infer copy',async t=>{
  const {root,pack,xml}=referenceFixture(t);
  writeRel(root,'Payload.kt','package data\ndata class Payload(val id: Int)\n');
  writeRel(root,'Calls.kt',[
    'package ui','import data.Payload as Msg','fun use(m: Msg) {',' for (m in others) {',
    '  m.copy(id=11)',' }',' others.map { m ->','  m.copy(id=12)',' }',' val inferred = Msg(1)',
    ' inferred.copy(id=13)',' val unproven = factory()',' unproven.copy(id=14)',' m.copy(id=15)',
    '}','fun create() = data.Payload(16)','',
  ].join('\n'));
  const p=await pack({targets:['Payload.kt:Payload'],include_contracts:true});
  assert.equal(p.contract_stats.calls,4);
  const body=xml(p).split('tier="skeleton"')[1];
  assert.match(body,/inferred\.copy\(id=13\)[\s\S]*m\.copy\(id=15\)[\s\S]*data\.Payload\(16\)/);
  assert.doesNotMatch(body,/id=11|id=12|id=14/);
  const q=await pack({targets:['Calls.kt:create'],include_contracts:true});
  assert.equal(q.contract_stats.shapes,1);
});

test('Kotlin contracts: fun interface, enum and symbol focus within one physical line',async t=>{
  const {root,pack,xml}=referenceFixture(t);
  writeRel(root,'Api.kt','package sample\nfun interface Provider {\n fun read(): String\n}\nenum class Mode { LIVE, OFF }\n');
  writeRel(root,'Logic.kt','package sample\nfun run(p: Provider) = p.read(); fun other(m: Mode) = m\n');
  writeRel(root,'Use.kt','package sample\nfun start(p: Provider) = run(p)\nfun stop(m: Mode) = other(m)\n');
  writeRel(root,'Display.kt','package sample\nfun title(m: Mode) = when(m) {\n Mode.LIVE -> 1\n Mode.OFF -> 0\n}\n');
  const get=target=>pack({targets:[target],include_contracts:true});
  const p=await get('Logic.kt:run');
  assert.equal(p.contract_stats.shapes,1);
  assert.equal(p.contract_stats.calls,1);
  const skeletons=xml(p).split('tier="skeleton"').slice(1).join('');
  assert.match(skeletons,/fun interface Provider \{/);
  assert.doesNotMatch(skeletons,/fun read|enum class|fun stop/);
  const mode=await get('Api.kt:Mode');
  assert.equal(mode.contract_stats.calls,1);
  assert.match(xml(mode),/ranges="2-5"><!\[CDATA\[fun title/);
});

test('Kotlin contracts: qualified calls require unique owners and independent Unicode lines', async t=>{
  const {root,pack,xml}=referenceFixture(t);
  writeRel(root,'Api.kt',[
    'package lib.io','fun route(s: String) = s','object Store { fun load() = 1 }',
    'class Port {',' companion object Factory {','  fun open() = 2',' }','}','',
  ].join('\n'));
  const label = '\u8def\u7531\u{1f33f}';
  writeRel(root,'Ui.kt',[
    'package ui','fun show() {',` lib.io.route("${label}"); // ok`,
    ' lib.io.Store.load() /* nested /* note */ done */',' lib.io.Port.open()',
    ' lib.io.Port.Factory.open()',` lib.io.route("${label}"); /* no */ hidden()`,
    ' fake.io.Store.load()',' lib.io.Port.load()','}','fun shadow(lib: Other) = lib.io.Store.load()','',
  ].join('\n'));
  const get=()=>pack({targets:['Api.kt'],include_contracts:true});
  const p=await get(), body=xml(p).split('tier="skeleton"')[1];
  assert.equal(p.contract_stats.calls,4);
  assert.ok(body.includes(label));
  assert.match(body,/nested[\s\S]*Port\.open[\s\S]*Factory\.open/);
  assert.doesNotMatch(body,/hidden|fake|Port\.load|shadow/);
  writeRel(root,'Collision.kt','package lib.io\nclass Store\n');
  const q=await get();
  assert.equal(q.contract_stats.calls,3);
  assert.doesNotMatch(xml(q).split('tier="skeleton"')[1],/Store/);
});

test('Kotlin contracts: nested types prefer the referenced late variant even without a parent annotation',async t=>{
  const {root,pack,xml}=referenceFixture(t);
  writeRel(root,'States.kt',[
    'package flow','sealed interface Result {',
    ...Array.from({length:7},(_,i)=>` data class Case${i}(\n  val item${i}: Int\n ): Result`),
    ' private class Hidden: Result','}','',
  ].join('\n'));
  const opts={targets:['Build.kt:make'],include_contracts:true};
  for (const decl of ['() = R.Case6(7)','(): R = R.Case6(7)','(x: R.Case6) = x','() = Last(7)','() = flow.Result.Case6(7)']) {
    writeRel(root,'Build.kt',`package ui\nimport flow.Result as R\nimport flow.Result.Case6 as Last\nfun make${decl}\n`);
    const p=await pack(opts);
    assert.equal(p.contract_stats.shapes,1);
    const body=xml(p).split('tier="skeleton"')[1];
    assert.match(body,/sealed interface Result [\s\S]*class Case6\(\n  val item6: Int\n \): Result/);
    assert.doesNotMatch(body,/Hidden/);
  }
  writeRel(root,'Build.kt','package ui\nimport flow.Result as R\nfun make() = R.Hidden()\n');
  assert.equal((await pack(opts)).contract_stats.files,0);
});

test('Kotlin contracts: inferred immutable receivers and implicit lambda parameters stay scoped',async t=>{
  const {root,pack,xml}=referenceFixture(t);
  writeRel(root,'Row.kt','package app.data\ndata class Row(val value:Int)\n');
  writeRel(root,'List.kt',[
    'package ui','import app.data.Row','val top = app.data.Row(1)','class Screen {',
    ' val item = app.data.Row(2)',' fun draw(it: Row) {','  val local = app.data.Row(3)',
    '  local.copy(value=4)','  item.copy(value=5)','  top.copy(value=6)',
    '  tasks.map {','   it.copy(value=71)','  }','  tasks.map { task ->','   it.copy(value=8)','  }',
    '  tasks.map { it ->','   it.copy(value=91)','  }',' }','}','',
  ].join('\n'));
  const p=await pack({targets:['Row.kt'],include_contracts:true});
  assert.equal(p.contract_stats.calls,7);
  const body=xml(p).split('tier="skeleton"')[1];
  assert.match(body,/local\.copy[\s\S]*item\.copy[\s\S]*top\.copy[\s\S]*it\.copy\(value=8\)/);
  assert.doesNotMatch(body,/value=71|value=91/);
});

test('Kotlin contracts: subjectless and inferred when need an unambiguous state family',async t=>{
  const {root,pack,xml}=referenceFixture(t);
  writeRel(root,'State.kt',[
    'package flow','sealed class Status {',' object Idle: Status()','}',
    'data class Done(val id:Int): Status()','',
  ].join('\n'));
  const key='AK'+'IA'+'0'.repeat(16);
  writeRel(root,'View.kt',[
    'package ui','import flow.Status as S','import flow.Done as Hit','sealed class Other {',' object Off: Other()','}',
    'fun typed(x:S) = when {',' x is S.Idle -> 1',' else -> 0','}',
    'fun read() = when (val x = fetch()) {',' is Hit -> x.id',` else -> "${key}"`,'}',
    'fun wrong(x:Foreign) = when {',' x is S.Idle -> 2',' else -> 0','}',
    'fun mixed() = when (val x = fetch()) {',' is Hit -> 3',' is Other.Off -> 4','}',
    'fun long(x:S) = when(x) {',' is Hit -> 5',' else -> {',...Array(14).fill('  skip()'),'  0',' }','}','',
  ].join('\n'));
  const p=await pack({targets:['State.kt:Status'],include_contracts:true});
  assert.equal(p.contract_stats.calls,3);
  const body=xml(p).split('tier="skeleton"')[1];
  assert.match(body,/x is S\.Idle -> 1[\s\S]*is Hit -> x\.id[\s\S]*when\(x\) \{\n is Hit -> 5/);
  assert.doesNotMatch(body,/mixed|wrong|-> 2|-> 3|-> 4|skip\(|else -> "/);
  assert.ok(!body.includes(key));
});

test('Kotlin contracts: extensions compete only on the same resolved receiver', async t=>{
  const {root,pack,xml}=referenceFixture(t);
  writeRel(root,'Labels.kt',[
    'package core','class Draft','class Note','fun Draft.badge()=1','fun Note.badge()=2','fun badge()=3','',
  ].join('\n'));
  writeRel(root,'Ui.kt',[
    'package ui','import core.badge as tag','import core.Draft as D','import core.Note',
    'fun show(d:D,n:Note) {',' d.tag()',' n.tag()',' tag()','}','',
  ].join('\n'));
  const opts={targets:['Labels.kt'],include_contracts:true};
  assert.equal((await pack(opts)).contract_stats.calls,3);
  for (const [line,call] of [[4,'d.tag()'],[5,'n.tag()'],[6,'tag()']]) {
    const p=await pack({...opts,slices:{'Labels.kt':[[line,line]]}});
    assert.equal(p.contract_stats.calls,1);
    assert.ok(xml(p).includes(`<![CDATA[ ${call}]]>`));
  }
  writeRel(root,'Overload.kt','package core\nimport core.Draft as Item\nfun Item.badge(i:Int)=i\n');
  const p=await pack(opts);
  assert.equal(p.contract_stats.calls,2);
  assert.doesNotMatch(xml(p).split('tier="skeleton"')[1],/d\.tag/);
});

test('Kotlin contracts: interface and factory share a name, not a call or mention', async t=>{
  const {root,pack,xml}=referenceFixture(t);
  const api='package lib\ninterface Client\nfun Client(url:String):Client = create(url)\n';
  writeRel(root,'Api.kt',api);
  writeRel(root,'Use.kt','package ui\nimport lib.Client as C\nfun show(c:C)=c\nfun make()=C("local")\n');
  const run=(file,extra)=>pack({targets:[file],include_contracts:true,...extra});
  const fwd=await run('Use.kt',{mentioned_refs:['Api.kt:Client']});
  assert.equal(fwd.contract_stats.mentions,0);
  assert.equal(fwd.contract_stats.shapes,1);
  assert.match(xml(fwd),/<!\[CDATA\[interface Client\]\]>/);
  const calls=line=>run('Api.kt',{slices:{'Api.kt':[[line,line]]}}).then(p=>p.contract_stats.calls);
  assert.equal(await calls(2),0);
  assert.equal(await calls(3),1);
  writeRel(root,'Api.kt',api.replace('interface','class'));
  assert.equal((await run('Use.kt')).contract_stats.shapes,1);
  assert.equal((await run('Use.kt:make')).contract_stats.shapes,0);
  assert.equal((await run('Api.kt')).contract_stats.calls,0);
});

test('Kotlin contracts: split when subjects accept inferred calls but not contradictory types', async t=>{
  const {root,pack,xml}=referenceFixture(t);
  writeRel(root,'Data.kt','package flow\nsealed interface Status\ndata class Done(val id:Int):Status\n');
  const view=(name,init,subject='x')=>`fun ${name}(r:Repo, read:()->Status) {
 ${init}
 when(${subject}) {
  is Done -> ${name}Result(x)
  else -> skip()
 }
}`;
  writeRel(root,'Ui.kt',[
    'package flow','class Wrong',view('remote','val x = r.fetch()'),view('callback','val x = (read())'),
    view('typed','val x: Other = r.fetch()','(x)'),view('known','val x = Wrong()'),view('mutable','var x = r.fetch()'),'',
  ].join('\n'));
  const p=await pack({targets:['Data.kt:Status'],include_contracts:true});
  assert.equal(p.contract_stats.calls,2);
  const body=xml(p).split('tier="skeleton"')[1];
  assert.match(body,/remoteResult[\s\S]*callbackResult/);
  assert.doesNotMatch(body,/typedResult|knownResult|mutableResult/);
});

test('Kotlin contracts: nested object calls require every owner to be unique and visible', async t=>{
  const {root,pack,xml}=referenceFixture(t);
  const api='package lib\nclass Outer {\n object Inner {\n  fun go()=1\n }\n}\n';
  writeRel(root,'Api.kt',api);
  writeRel(root,'Use.kt',[
    'package ui','import lib.Outer as O','import lib.Outer.Inner as I','fun run() {',
    ' O.Inner.go()',' I.go()',' lib.Outer.Inner.go()',' O.Other.go()','}','',
  ].join('\n'));
  const run=()=>pack({targets:['Api.kt'],slices:{'Api.kt':[[4,4]]},include_contracts:true});
  const p=await run();
  assert.equal(p.contract_stats.calls,3);
  assert.doesNotMatch(xml(p).split('tier="skeleton"')[1],/Other/);
  writeRel(root,'Api.kt',api.replace('class','private class'));
  assert.equal((await run()).contract_stats.calls,0);
  writeRel(root,'Api.kt',api);
  writeRel(root,'Duplicate.kt','package lib\nclass Outer\n');
  assert.equal((await run()).contract_stats.calls,0);
});

test('Kotlin contracts: unrelated methods and shadowed calls leave ordinary dependencies intact',async t=>{
  const {root,pack,xml}=referenceFixture(t);
  writeRel(root,'Task.kt','package demo\nimport other.Util\nfun push(n:Int)=Util.go(n)\n');
  writeRel(root,'Util.kt',[
    'package other','import demo.push as send','object Util {',' fun go(n:Int)=n','}',
    'fun work(stack:Stack, push:Callback) {',' stack.push(1)',' push(2)',' val send=fallback',' send(3)','}',
    'fun foreign()=elsewhere.push(4)','',
  ].join('\n'));
  const opts={targets:['Task.kt'],auto_deps:true,skip_repo_map:false};
  const cold=await pack({...opts,include_contracts:true});
  const hot=await pack({...opts,include_contracts:true});
  const plain=await pack(opts);
  assert.ok(plain.skeleton_files.includes('Util.kt'));
  for (const p of [cold,hot]) {
    assert.deepEqual(p.skeleton_files,plain.skeleton_files);
    assert.deepEqual(readMainGrants(xml(p),root),readMainGrants(xml(plain),root));
    assert.equal(p.contract_stats.unresolved,0);
    assert.equal(p.contract_stats.calls,0);
  }
});

test('Kotlin contracts: only conflicts reaching a target slot fence a cached graph neighbor',async t=>{
  const {root,pack,xml}=referenceFixture(t);
  writeRel(root,'Task.kt','package demo\nimport other.Util\nfun push(n:Int)=Util.go(n)\n');
  for (const pkg of ['misc','remote']) writeRel(root,pkg+'.kt',`package ${pkg}\nfun push(i:Int)=i\n`);
  const opts={targets:['Task.kt'],include_contracts:true,auto_deps:true,skip_repo_map:false};
  for (const pkg of ['remote','demo','remote']) {
    writeRel(root,'Util.kt',[
      'package other','import misc.push as act',`import ${pkg}.push as act`,
      'object Util {',' fun go(n:Int)=n','}','fun run()=act(1)','',
    ].join('\n'));
    for (let i=0;i<2;i++) {
      const p=await pack(opts);
      assert.equal(p.skeleton_files.includes('Util.kt'),pkg!=='demo');
      if (pkg==='demo') assert.doesNotMatch(xml(p),/Util\.kt/);
      assert.equal(p.contract_stats.calls,0);
      assert.equal(p.contract_stats.unresolved,Number(pkg==='demo'));
    }
  }
});

test('Kotlin contracts: split property reads require positive, consistent when witnesses',async t=>{
  const {root,pack,xml}=referenceFixture(t);
  writeRel(root,'Flow.kt','package demo\nsealed interface State\ndata class Done(val id:Int):State\n');
  const view=(name,init,other='else -> 0')=>`fun ${name}(r:Repo) {
 ${init}
 x.copy(id=2)
 when((x)) {
  is Done -> ${name}Result(x)
  ${other}
 }
}`;
  writeRel(root,'Use.kt',[
    'package demo','sealed interface Remote','class Failure:Remote',
    view('read','val x=r.current'),view('nested','val x=(r.ui?.current)'),
    view('wrong','val x:Other=r.current'),view('mutable','var x=r.current'),
    view('mixed','val x=r.current','is Failure -> 0'),'',
  ].join('\n'));
  const p=await pack({targets:['Flow.kt'],include_contracts:true});
  assert.equal(p.contract_stats.calls,2);
  const body=xml(p).split('tier="skeleton"')[1];
  assert.match(body,/readResult[\s\S]*nestedResult/);
  assert.doesNotMatch(body,/copy|wrongResult|mutableResult|mixedResult/);
});

test('Kotlin contracts: bind symbol focus to the locator, never a homonym in padding',async t=>{
  const {root,pack,xml}=referenceFixture(t);
  writeRel(root,'State.kt','package view\nclass State\n');
  writeRel(root,'Other.kt','package view\nclass Other\n');
  writeRel(root,'Use.kt','package view\nfun render(s:State)=title(s)\n');
  const run=async prefix=>{
    writeRel(root,'View.kt',`package view\n${prefix}\nfun title(s:State)=s\n`);
    const opts={targets:['View.kt:title'],include_navigation:true};
    const p=await pack({...opts,include_contracts:true});
    assert.deepEqual(readMainGrants(xml(p),root),readMainGrants(xml(await pack(opts)),root));
    return p;
  };
  for (const prefix of ['fun header() {\n val title = Other()\n}\n\n\n',
    'fun header() {\n val title = Other()\n}', 'class Panel {\n val title = Other()\n}',
    'fun header() {\n if (true) {\n  fun title(x:Other)=x\n }\n}']) {
    const p=await run(prefix);
    assert.deepEqual(p.skeleton_files,['State.kt','Use.kt']);
    assert.equal(p.contract_stats.calls,1);
    assert.equal(p.contract_stats.shapes,1);
  }
  // The existing locator can select a shallow local function itself.
  const local=await run('fun header() {\n fun title(x:Other)=x\n}');
  assert.deepEqual(local.skeleton_files,['Other.kt']);
  assert.equal(local.contract_stats.calls,0);
});

test('Kotlin contracts: recover compact states across independent redacted comments',async t=>{
  const {root,pack,xml}=referenceFixture(t);
  const key='AK'+'IA'+'0'.repeat(16);
  for (const [kind,a,b] of [['sealed interface','class Ready:Mode','object Idle:Mode'],
    ['sealed class','class Ready:Mode()','object Idle:Mode()'],['enum class','READY,','IDLE']]) {
    writeRel(root,'Mode.kt',`package app\n${kind} Mode {\n ${a}\n // ${key}\n ${b}\n}\n`);
    for (const mention of [false,true]) {
      writeRel(root,'Use.kt',`package app\nfun use(s:${mention?'String':'Mode'})=s\n`);
      const p=await pack({targets:['Use.kt'],include_contracts:true,...(mention && {mentioned_refs:['Mode.kt:Mode']})});
      assert.equal(p.contract_stats[mention?'mentions':'shapes'],1);
      assert.equal(p.contract_stats.skipped_redacted,0);
      assert.deepEqual(p.warnings,[]);
      const body=xml(p).split('tier="skeleton"')[1];
      assert.ok(body.includes(`ranges="2-3,5-5"><![CDATA[${kind} Mode {\n ${a}\n// ... [slice gap] ...\n ${b}]]>`));
      assert.ok(!body.includes(key));
    }
  }
  writeRel(root,'Mode.kt',`package app\nsealed interface Mode {\n class Ready(val id:String="${key}"):Mode\n object Idle:Mode\n}\n`);
  writeRel(root,'Use.kt','package app\nfun make()=Mode.Ready()\n');
  const blocked=await pack({targets:['Use.kt'],include_contracts:true});
  assert.equal(blocked.contract_stats.skipped_redacted,1);
  assert.deepEqual(blocked.skeleton_files,[]);
});

test('Kotlin contracts: aliases exclude implicit package and star lookups, not explicit imports',async t=>{
  const {root,pack,xml}=referenceFixture(t);
  writeRel(root,'Api.kt','package lib\nclass Item\nfun Item.label()=1\n');
  for (const imports of ['package lib','package ui\nimport lib.*','package ui\nimport lib.Item\nimport lib.label']) {
    writeRel(root,'Use.kt',[
      imports,'import lib.Item as I','import lib.label as tag','fun a()=I()','fun b()=Item()',
      'fun c()=lib.Item()','fun d(x:I)=x.tag()','fun e(x:I)=x.label()','',
    ].join('\n'));
    const p=await pack({targets:['Api.kt'],include_contracts:true});
    const explicit=imports.includes('import lib.Item');
    assert.equal(p.contract_stats.calls,explicit?5:3);
    const body=xml(p).split('tier="skeleton"')[1];
    assert.match(body,/a\(\)=I\(\)[\s\S]*c\(\)=lib\.Item\(\)[\s\S]*x\.tag\(\)/);
    assert.equal(body.includes('b()=Item()'),explicit);
    assert.equal(body.includes('x.label()'),explicit);
  }
});

test('Kotlin contracts: preceding annotations allow one short expression, not additional statements',async t=>{
  const {root,pack,xml}=referenceFixture(t);
  writeRel(root,'Edit.kt','package api\nfun work()=1\n');
  const get=async body=>{
    writeRel(root,'Lib.kt',`package api\nclass Draft\n@Suppress("X")\nfun send(d: Draft) ${body}\n`);
    return pack({targets:['Edit.kt'],include_contracts:true,mentioned_refs:['Lib.kt:send']});
  };
  const p=await get('= d');
  assert.equal(p.contract_stats.mentions,1);
  assert.match(xml(p),/ranges="3-4"><!\[CDATA\[@Suppress\("X"\)\nfun send\(d: Draft\) = d\]\]>/);
  for (const extra of ['{ print(d); hidden() }','= d; fun hidden()=1']) {
    assert.equal((await get(extra)).contract_stats.mentions,0);
  }
});

test('Kotlin contracts: erased generic receiver alone cannot prove a specialized extension',async t=>{
  const {root,pack,xml}=referenceFixture(t);
  writeRel(root,'Api.kt','package lib\nclass Box<T>\nfun Box<Int>.tag()=1\n');
  writeRel(root,'Use.kt',[
    'package lib','fun draw(item:Box<Int>, text:Box<String>, any:Box<*>) {',
    ' item.tag()',' text.tag()',' any.tag()',' val good = Box<kotlin.Int>()',' good.tag()',
    ' val wrong = Box<String>()',' wrong.tag()','}','',
  ].join('\n'));
  const p=await pack({targets:['Api.kt:tag'],include_contracts:true});
  assert.equal(p.contract_stats.calls,2);
  const body=xml(p).split('tier="skeleton"')[1];
  assert.match(body,/item\.tag\(\)[\s\S]*good\.tag\(\)/);
  assert.doesNotMatch(body,/text\.tag|any\.tag|wrong\.tag/);
});

test('Kotlin contracts: secondary constructors bind and release their own parameters',async t=>{
  const {root,pack,xml}=referenceFixture(t);
  writeRel(root,'Record.kt','package demo\ndata class Record(val id:Int)\nfun Record.mark()=id\n');
  writeRel(root,'Use.kt',[
    'package demo','class Panel {',' val row:Record = initial',
    ' constructor(row:Other) {','  row.copy(id=1)','  row.mark()',' }',
    ' constructor(item:Record) {','  item.copy(id=2)','  item.mark()',' }',
    ' fun later() {','  row.copy(id=3)',' }','}','',
  ].join('\n'));
  const p=await pack({targets:['Record.kt'],include_contracts:true});
  const body=xml(p).split('tier="skeleton"')[1];
  assert.equal(p.contract_stats.calls,3);
  assert.match(body,/item\.copy\(id=2\)[\s\S]*item\.mark\(\)[\s\S]*row\.copy\(id=3\)/);
  assert.doesNotMatch(body,/id=1|row\.mark/);
  writeRel(root,'Use.kt',[
    'package demo','class Panel {',' constructor(r:Record) { r.copy(id=4) }',
    ' constructor(r:Record, n:Int) { r.copy(id=5); work() }','}','',
  ].join('\n'));
  const q=await pack({targets:['Record.kt'],include_contracts:true});
  assert.equal(q.contract_stats.calls,1);
  assert.match(xml(q).split('tier="skeleton"')[1],/ranges="3-3"><!\[CDATA\[ constructor\(r:Record\) \{ r\.copy\(id=4\) }\]\]>/);
});

test('Kotlin contracts: only a proven specialization mismatch preserves a graph neighbor',async t=>{
  const {root,pack,xml}=referenceFixture(t);
  writeRel(root,'Task.kt','package demo\nimport other.Util\nclass Box<T>\nfun Box<Int>.tag()=Util.go()\n');
  const opts={targets:['Task.kt'],auto_deps:true,skip_repo_map:false};
  for (const [arg,keep,calls,rejected] of [
    ['String',true,0,0],['*',false,0,1],['Int',false,1,0],['kotlin.String',true,0,0],
    ['Other',true,0,0],['T',false,0,1],['List<Int>',false,0,1],
  ]) {
    writeRel(root,'Util.kt',[
      'package other','import demo.Box','import demo.tag','object Util {',' fun go()=1','}',
      `fun ${arg==='T'?'<T> ':''}aux(x:Box<${arg}>)=x.tag()`,'class Other','',
    ].join('\n'));
    const plain=await pack(opts);
    assert.ok(plain.skeleton_files.includes('Util.kt'));
    for (let i=0;i<2;i++) {
      const p=await pack({...opts,include_contracts:true});
      assert.equal(p.contract_stats.calls,calls,arg);
      assert.equal(p.contract_stats.unresolved,rejected,arg);
      assert.equal(p.contract_stats.files,calls,arg);
      if (keep) assert.deepEqual(p.skeleton_files,plain.skeleton_files);
      else if (calls) assert.match(xml(p),/ranges="7-7"><!\[CDATA\[fun aux\(x:Box<Int>\)=x\.tag\(\)/);
      else assert.doesNotMatch(xml(p),/Util\.kt/);
    }
  }
});

test('Kotlin contracts: properties see outer calls in initializers and remain visible to siblings',async t=>{
  const {root,pack,xml}=referenceFixture(t);
  writeRel(root,'Api.kt','package demo\nfun build(n:Int)=n\n');
  for (const prefix of ['package demo','package ui\nimport demo.build']) {
    for (const member of [true,false]) {
      const lines=['fun before()=build(1)','val build = build(2)','fun after()=build(3)'];
      if (member) { lines.unshift('class View {'); lines.push('}'); }
      writeRel(root,'Use.kt',[prefix,...lines,''].join('\n'));
      const p=await pack({targets:['Api.kt'],include_contracts:true});
      assert.equal(p.contract_stats.calls,1,`${prefix} member=${member}`);
      assert.equal(p.contract_stats.unresolved,0);
      assert.match(xml(p).split('tier="skeleton"')[1],/<!\[CDATA\[val build = build\(2\)\]\]>/);
    }
  }
  writeRel(root,'Api.kt','package demo\ndata class Row(val id:Int)\n');
  writeRel(root,'Use.kt','package demo\nclass View {\n fun before()=Row.copy(id=2)\n val Row = Row(1)\n}\n');
  const p=await pack({targets:['Api.kt'],include_contracts:true});
  assert.equal(p.contract_stats.calls,2);
  assert.match(xml(p).split('tier="skeleton"')[1],/Row\.copy\(id=2\)[\s\S]*val Row = Row\(1\)/);
});

test('Kotlin contracts: loop and when bindings start after their inputs, not before',async t=>{
  const {root,pack,xml}=referenceFixture(t);
  writeRel(root,'Api.kt','package demo\nfun next()=values\n');
  for (const name of ['fresh','next']) {
    writeRel(root,'Use.kt',[
      'package demo','fun run() {',` for (${name} in next()) {`,`  ${name}()`,' }',
      ` when (val ${name} = next()) {`,`  else -> ${name}()`,' }',' next()','}','',
    ].join('\n'));
    const p=await pack({targets:['Api.kt'],include_contracts:true});
    // Neither control header is an independently deliverable statement.
    assert.equal(p.contract_stats.unresolved,2,name);
    assert.equal(p.contract_stats.calls,1,name);
    assert.match(xml(p).split('tier="skeleton"')[1],/ranges="9-9"><!\[CDATA\[ next\(\)\]\]>/);
  }
});

test('Kotlin contracts: the wildcard cap counts distinct packages independent of import order',async t=>{
  const {root,pack}=referenceFixture(t);
  writeRel(root,'Api.kt','package lib\nfun send()=1\n');
  const stars=Array.from({length:33},(_,i)=>`import bucket${i}.*`);
  for (const n of [31,32,33]) for (const first of [false,true]) {
    const list=stars.slice(0,n);
    if (first) list.push(stars[0]);
    if (first) list.unshift('import lib.send'); else list.push('import lib.send');
    writeRel(root,'Use.kt',['package ui',...list,'fun run()=send()',''].join('\n'));
    const p=await pack({targets:['Api.kt'],include_contracts:true});
    assert.equal(p.contract_stats.calls,Number(n<=32),`${n} first=${first}`);
  }
});

test('Kotlin contracts: compact types admit a single visible literal property, not implementation',async t=>{
  const {root,pack,xml}=referenceFixture(t);
  writeRel(root,'Edit.kt','package demo\nfun use(c:Config)=c\n');
  for (const [head,member,ok] of [
    ['object','val timeout = 30',true],['class','val y = 1',true],['object','const val flag = true',true],
    ['object','private val secret = 1',false],['class','protected val y = 1',false],
    ['object','val a = 1; val y = 2',false],['object','val x get() = 1',false],
    ['object','val x = run { work() }',false],['object','val x = "${work()}"',false],
    ['object','val x by lazy { work() }',false],['object','val message = "safe"',true],
  ]) {
    const source=`${head} Config${head==='class'?'(val x:Int)':''} { ${member} }`;
    writeRel(root,'Config.kt',`package demo\n${source}\n`);
    const p=await pack({targets:['Edit.kt'],include_contracts:true,mentioned_refs:['Config.kt:Config']});
    assert.equal(p.contract_stats.shapes,Number(ok),source);
    assert.equal(p.contract_stats.mentions,Number(ok),source);
    assert.equal(p.contract_stats.files,Number(ok),source);
    if (ok) assert.ok(xml(p).includes(`ranges="2-2"><![CDATA[${source}]]>`));
  }
});

function b2Fixture(t) {
  const fixture = referenceFixture(t);
  const {root, pack, xml} = fixture;
  const put = (name, text) => writeRel(root,name,Array.isArray(text) ? text.join('\n') + '\n' : text);
  const api = 'Api.kt', rel = 'tests/Queue.kt';
  const source = ['package demo','fun step(n: Int = 0) = n + 1','fun other() = 0'];
  const header = ['package demo','import org.junit.Test','import org.junit.Assert.*','class Queue {'];
  const run = (opts={}) => pack({targets:[api+':step'],include_test_contracts:true,...opts});
  const suite = (...rows) => put(rel,[...header,...rows,'}']);
  const extract = (p,name=rel) => {
    const marker = `<file path="${name}" tier="skeleton" `;
    const parts = xml(p).split(marker);
    assert.equal(parts.length,2,name);
    const item = parts[1].split('</file>')[0];
    const ranges = item.match(/ ranges="([0-9,-]+)"/)[1];
    const bytes = fs.readFileSync(path.join(root,name));
    const lines = bytes.toString().replace(/^\uFEFF/,'').replaceAll('\r\n','\n').replace(/\n$/,'').split('\n');
    const body = ranges.split(',').map(pair=>{
      const [a,b]=pair.split('-').map(Number);
      return lines.slice(a-1,b).join('\n');
    }).join('\n// ... [slice gap] ...\n');
    assert.equal(p.file_hashes[name],sha256Buffer(bytes));
    assert.ok(item.startsWith(`sha256="${p.file_hashes[name]}" total_lines="${lines.length}" ranges="${ranges}">`));
    assert.equal(item.slice(item.indexOf('<![CDATA[')+9,-3).replaceAll(']]]]><![CDATA[>',']]>'),body);
    return {ranges,body};
  };
  put(api,source);
  return {...fixture,put,run,suite,extract,api,rel,source,header};
}

test('B2: module boundaries, non-mirror runBlocking and runTest, manual and symbol focus',async t=>{
  const {root,put,run,extract,xml} = b2Fixture(t);
  const api='mail/src/main/kotlin/Send.kt', file='mail/src/test/java/not/the/package/Queue.kt';
  put(api,['package mail','suspend fun send(n:Int=1):Int {',' return n','}','fun next()=1']);
  const text=['package mail','import org.junit.*','import org.junit.Assert.assertEquals',
    'import kotlinx.coroutines.runBlocking','import kotlinx.coroutines.test.runTest','class Queue {',
    ' @Test fun sibling() { assertEquals(1,next()) }',' @Test',' fun `unicode \u8bfb retry`() = runBlocking {',
    '   val actual = send(','     n=3','   )','   assertEquals(3,actual)',' } // tail',
    ' @Test fun gap() { assertEquals(0,0) }',' @Test(timeout=300)',' public fun defaultCase() = runTest {',
    '   assertEquals(1,send())',' }',' @Ignore @Test fun disabled() = runTest { assertEquals(1,send()) }','}'];
  put(file,'\uFEFF'+text.join('\r\n')+'\r\n');
  for (const f of ['other/src/test/java/SendTest.kt','SendSpec.kt','src/test/Queue.kt']) put(f,text);
  put('mail/src/test/kotlin/SendTest.kt',['package mail','import org.junit.Test','class Mirror {',
    ' @Test fun sendOnly() { org.junit.Assert.assertTrue("send()" != "") }','}']);
  const opts={targets:[api+':send']};
  const p=await run(opts);
  assert.deepEqual(p.skeleton_files,[file]);
  assert.equal(p.test_contract_stats.scanned,2);
  assert.equal(p.test_contract_stats.cases,2);
  assert.equal(extract(p,file).ranges,'8-14,16-19');
  for (const [line,expected] of [[2,'8-14,16-19'],[3,''],[5,'7-7']]) {
    const args={...opts,slices:{[api]:[[line,line]]}};
    const result=await run(args);
    assert.deepEqual(readMainGrants(xml(result),root),readMainGrants(xml(await run({...args,include_test_contracts:false})),root));
    assert.equal(result.test_contract_stats.cases ? extract(result,file).ranges : '',expected);
  }
  for (const targets of [[api],[api+':send',api+':next'],[api+':send',api]]) {
    assert.equal(extract(await run({targets}),file).ranges,'7-14,16-19');
  }
});

test('B2: Android aliases, multiline expected, constructor expression and atomic helper',async t=>{
  const {put,run,extract}=b2Fixture(t);
  const src='chat/src/main/java/Checks.kt', file='chat/src/androidTest/kotlin/Screen.kt';
  put(src,['package domain','data class Row(val code:Int)','fun accept(n:Int) = Row(n)']);
  const rows=['package ui','import domain.accept as submit','import domain.Row as ResultRow',
    'import org.junit.Test as Check','import org.junit.Assert.assertEquals','class Screen {',
    ' @Check()',' fun roundTrip() = kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.Default) {',
    '   assertEquals(4,forward(4).code)',' }',' @Check fun shape() = assertEquals(5,ResultRow(code=5).code)',
    ' @Suppress("unused")',' @org.junit.Test(','   expected = IllegalArgumentException::class,','   timeout = 20',
    ' )',' public fun rejects() { submit(-1) }',' private fun unused() = submit(9)',
    ' @Suppress("unused")',' private suspend fun forward(n:Int):ResultRow {','  return submit(n=n)',' }','}'];
  put(file,rows);
  const check=async (suffix,ranges,cases)=>{
    const p=await run({targets:[src+suffix]});
    assert.equal(p.test_contract_stats.cases,cases);
    assert.equal(extract(p,file).ranges,ranges);
  };
  await check(':accept','7-10,12-17,19-22',2);
  await check(':Row','11-11',1);
  await check('','7-17,19-22',3);
  put(file,[...rows.slice(0,18),'}']);
  await check(':accept','12-17',1);
});

test('B2: method hint is literal, case insensitive and never grants eligibility',async t=>{
  const {suite,run,extract}=b2Fixture(t);
  suite(...['one','two','three','`slow (retry)+`'].map(name=>` @Test fun ${name}() = assertEquals(1,step())`),
    ' @Test fun `fake (retry)+`() = assertTrue("step()" != "")');
  for (const [test_hint,ranges] of [[undefined,'5-7'],['  (ReTrY)+  ','5-6,8-8'],['fake','5-7'],['.*','5-7']]) {
    const p=await run({test_hint});
    assert.equal(p.test_contract_stats.cases,3);
    assert.equal(extract(p).ranges,ranges);
  }
});

test('B2: assertions and exception bodies require executed, scoped expressions',async t=>{
  const {suite,run,extract}=b2Fixture(t);
  suite(' @Test(timeout=9) fun noAssert() { step() }',
    ' @Test fun unrelated() { val result = step(); assertEquals(1,42) }',
    ' @Test fun closure() { val f = { assertTrue(step() > 0) }; assertNotNull(f) }',
    ' @Test fun local() { fun go() = assertNotNull(step()) }',
    ' @Test fun nested() { later { assertFalse(step()==0) } }',
    ' @Test fun objectOnly() { val o = object { fun call()=step() }; assertNotNull(o) }',
    ' @Test fun named() { val n=step(); assertTrue(flag(n=true)) }',
    ' @Test fun parameter(step: () -> Int) { assertNotNull(step()) }',
    ' @Test fun lambda() = kotlinx.coroutines.runBlocking { step -> assertTrue(step()) }',
    ' @Test fun shadow() { val step = { 4 }; assertEquals(4,step()) }',
    ' @Test fun another() { assertTrue(wrong.step()) }',
    ' @Test fun yes() { val step = step(); assertTrue(step > 0) }',
    ' @Test fun trapped() { assertThrows(IllegalArgumentException::class.java) { step(-1) } }',
    ' @Test fun also() = org.junit.Assert.assertThrows("bad", E::class.java, { step(2) })');
  const p=await run();
  assert.equal(extract(p).ranges,'16-18');
  assert.equal(p.test_contract_stats.cases,3);
});

test('B2: explicit, star, renamed and qualified owners resolve without borrowing other modules',async t=>{
  const {put,rel,api,run,extract}=b2Fixture(t);
  put(api,['package demo','object Catalog {',' fun load()=1',' fun different()=2','}','private fun hidden()=3']);
  const set=(imports,body)=>put(rel,['package ui','import org.junit.*',...imports,'class C {',
    ...body.map((call,i)=>` @Test fun t${i}() { Assert.assertNotNull(${call}) }`),'}']);
  set(['import demo.*','import demo.Catalog as Books'],['Catalog.load()','Books.different()','other.Catalog.load()',
    'Books.load()','demo.Catalog.load()','hidden()']);
  const opts={targets:[api+':load']};
  assert.equal(extract(await run(opts)).ranges,'9-10');
  set(['import demo.*'],['Catalog.load()','Else.load()']);
  assert.equal(extract(await run(opts)).ranges,'5-5');
  put('Second.kt',['package d','object Catalog {',' fun load()=1','}']);
  set(['import demo.*','import d.*'],['Catalog.load()']);
  assert.equal((await run({targets:[api,'Second.kt']})).test_contract_stats.cases,0);
  set(['import demo.Catalog.load as fetch'],['fetch()']);
  assert.equal(extract(await run(opts)).ranges,'5-5');
});

test('B2: same-line siblings, overloads, local locator and manual ranges never widen focus',async t=>{
  const {put,suite,api,run,extract}=b2Fixture(t);
  suite(' @Test fun a() = assertNotNull(step())',' @Test fun b() = assertNotNull(other())');
  put(api,['package demo','fun step()=1; fun other()=2']);
  assert.equal(extract(await run()).ranges,'5-5');
  assert.equal(extract(await run({slices:{[api]:[[2,2]]}})).ranges,'5-6');
  for (const body of ['fun step()=0\nfun step(n:Int)=n','private fun step()=0',
    'fun container(){\n fun step()=3\n}\nfun step()=1']) {
    put(api,['package demo',body]);
    assert.equal((await run()).test_contract_stats.cases,0,body);
  }
});

test('B2: disabled, fake annotations, unbound Test, only setup and class members are not witnesses',async t=>{
  const {rel,put,run}=b2Fixture(t);
  for (const [head,member] of [
    ['', '@Test fun check() = assertTrue(step())'],['import custom.Test','@Test fun check() = assertTrue(step())'],
    ['import org.junit.*\nannotation class Test','@Test fun check() = assertTrue(step())'],
    ['import org.junit.Ignore as Old\n@Old','@org.junit.Test fun check() = assertTrue(step())'],
    ['@org.junit.jupiter.api.Disabled','@org.junit.Test fun check() = assertTrue(step())'],
    ['import org.junit.*','@Before fun init() { step() }\n@Test fun check() = Assert.assertTrue(true)'],
    ['import org.junit.*','@Test fun check() = Assert.assertTrue(step())\nfun step()=true'],
    ['import org.junit.*','@Test fun check() = Assert.assertTrue(step())\nval step = { true }'],
    ['import org.junit.*','@Test fun check() = Assert.assertTrue(step())\n}\nfun step()=true\nclass Other {'],
    ['import org.junit.*','@org.junit.jupiter.api.TestFactory fun check() = Assert.assertTrue(step())'],
  ]) {
    put(rel,['package demo','import org.junit.Assert.assertTrue',head,'class C {',member,'}']);
    assert.equal((await run()).test_contract_stats.cases,0,head+' '+member);
  }
});

test('B2: complete independent lines, broken sibling, CDATA, no class shell or partly attached test',async t=>{
  const {suite,run,extract}=b2Fixture(t);
  suite(' @Test fun broken( { step() }',
    ' @Test fun a() = assertNotNull(step()); fun unrelated() = 1',
    ' fun earlier() = 1; @Test',' fun b() = assertNotNull(step())',
    ' @Test fun c() = assertNotNull(step()) /* unclosed on this row',' comment */',
    ' @Test fun good() = assertNotNull(step()); /* tail */ // ]]>');
  assert.equal(extract(await run()).ranges,'11-11');
});

test('B2: helper and case line boundaries apply before merging and repeated helpers deduplicate',async t=>{
  const {suite,run,extract}=b2Fixture(t);
  const trial=async (a,b)=>{
    suite(' private fun forward():Int {',...Array(a-3).fill('  // pad'),'  return step()',' }',
      ' @Test fun one() {',...Array(b-3).fill('  // fill'),'  assertEquals(1,forward())',' }',
      ' @Test fun two() { assertNotNull(forward()); assertNotNull(forward()) }');
    return run();
  };
  const full=await trial(40,120);
  assert.equal(full.test_contract_stats.cases,2);
  assert.equal(extract(full).ranges,'5-165');
  assert.equal((await trial(41,120)).test_contract_stats.files,0);
  assert.equal(extract(await trial(40,121)).ranges,'5-44,166-166');
});

test('B2: no transitive, recursive or ambiguous helper and no unrelated private baggage',async t=>{
  const {suite,run,extract}=b2Fixture(t);
  for (const definition of ['private fun f()=g()\n private fun g()=step()',
    'private fun f()=step(f())','private fun f()=step()\n private fun f(n:Int)=step(n)',
    'private fun f(step:()->Int)=step()','private fun f()=step(); fun more()=3',
    'private fun f():Int { val k = 0; return step(k) }']) {
    suite(' '+definition,' @Test fun indirect() = assertNotNull(f())',
      ' @Test fun direct() { assertTrue(f()); assertNotNull(step()) }');
    assert.equal(extract(await run()).body,' @Test fun direct() { assertTrue(f()); assertNotNull(step()) }',definition);
  }
});

test('B2: redaction rejects whole necessary groups only; outside comments do not leak',async t=>{
  const {suite,run,extract,xml}=b2Fixture(t);
  const key='AK'+'IA'+'9'.repeat(16);
  const marker='[RED'+'ACTED_'+'PASSWORD]';
  suite(' // '+key,' private fun wrapped() = step() // '+key,
    ' @Test fun masked() { assertNotNull(wrapped()); assertNotNull(wrapped()) }',
    ' @Test fun dirty() { assertTrue(step()) } // '+marker,
    ' @Test fun safe() { assertNotNull(step()); assertNotNull(wrapped()) }');
  const p=await run();
  assert.deepEqual(p.warnings,[]);
  assert.equal(p.test_contract_stats.skipped_redacted,2);
  assert.equal(extract(p).ranges,'9-9');
  for(const s of [key,marker,'redacted_lines','masked()','dirty()']) assert.ok(!xml(p).includes(s));
});

test('B2: explicit reads win, test targets are not seeds for discovery of other tests, editor refuses writes',async t=>{
  const {root,local,suite,rel,run,xml,extract,put}=b2Fixture(t);
  suite(' @Test fun see() = assertNotNull(step())');
  const p=await run();
  const edit={path:rel,expected_sha256:p.file_hashes[rel],format:'search_replace',search:'see',replace:'newName'};
  const denied=await applyPatchBatch({...local,bundle_id:p.bundle_id,edits:[edit],atomic_all:true,dry_run:true});
  assert.equal(denied.status,'PARTIAL_FAIL');
  assert.match(denied.failed_hunks[0].reason,/skeleton is read-only/);
  const manual=await run({reference_slices:{[rel]:[[1,1]]}});
  assert.equal(manual.test_contract_stats.scanned,0);
  assert.equal(extract(manual).ranges,'1-1');
  const explicit=await run({skeletons:['./'+rel]});
  assert.equal(explicit.test_contract_stats.scanned,0);
  assert.deepEqual(explicit.skeleton_files,[rel]);
  put('tests/Hidden.kt',['package demo','class Hidden {',' @org.junit.Test fun bad() = step()','}']);
  const targeted=await run({targets:[rel],auto_deps:true,skip_repo_map:false});
  assert.deepEqual([...readMainGrants(xml(targeted),root).keys()],[rel]);
  assert.equal(targeted.test_contract_stats.scanned,0);
  assert.doesNotMatch(xml(targeted),/Hidden\.kt/);
});

test('B2: graph partition precedes scan even when warm, preserves a non-test neighbor',async t=>{
  const {api,put,run,xml,extract}=b2Fixture(t);
  put(api,['package demo','import other.Util','fun step()=Util.go()']);
  put('Util.kt',['package other','object Util {',' fun go()=1','}']);
  put('ApiTest.kt',['package demo','import org.junit.Test','class Mirror {',
    ' @Test fun yes() = org.junit.Assert.assertNotNull(step())',' fun no() = step()','}']);
  for (let i=0;i<37;i++) put(`tests/F${i}.kt`,['package demo',`fun never${i}()=step()`]);
  const args={auto_deps:true,skip_repo_map:false};
  for (const include_contracts of [false,true]) {
    await run({...args,include_test_contracts:false});
    for (let repeat=0;repeat<2;repeat++) {
      const p=await run({...args,include_contracts});
      assert.equal(p.test_contract_stats.scanned,32);
      assert.equal(extract(p,'ApiTest.kt').ranges,'4-4');
      assert.ok(p.skeleton_files.includes('Util.kt'));
      assert.doesNotMatch(xml(p),/never\d+|tests\/F\d+\.kt|fun no\(/);
      assert.doesNotMatch(xml(p).split('<files>')[0],/ApiTest\.kt/);
    }
  }
});

test('B2: JS and Kotlin share 32 opens and three files; unused scan positions are lent',async t=>{
  const {root,put,run,api}=b2Fixture(t);
  const kotlin=['package demo','import org.junit.Test','class K {',' @Test fun works() = org.junit.Assert.assertTrue(step())','}'];
  const js="import {beta} from './main.js';\ntest('title',()=>beta());\n";
  const opts={targets:[api,'main.js']};
  for(let i=0;i<36;i++) put(`main.test.${i}.js`,js);
  put('ApiTest.kt',kotlin);
  const count=async(jsN,ktN,args)=>{
    const open=t.mock.method(fs,'openSync');
    const p=await run(args);
    const names=open.mock.calls.map(c=>c.arguments[0]).filter(s=>typeof s==='string' && s.startsWith(root+path.sep)).map(s=>path.basename(s));
    open.mock.restore();
    assert.equal(names.filter(s=>s.includes('.test.')).length,jsN);
    assert.equal(names.filter(s=>s.endsWith('Test.kt')).length,ktN);
    assert.equal(p.test_contract_stats.scanned,jsN+ktN);
    assert.equal(p.test_contract_stats.files,3);
    assert.equal(p.skeleton_files.some(s=>s.endsWith('.kt')),ktN>0);
    assert.equal(p.skeleton_files.some(s=>s.endsWith('.js')),jsN>0);
    return p;
  };
  await count(31,1,opts);
  const plain=await count(32,0,{targets:['main.js']});
  for(let i=0;i<36;i++) put(`Q${i}Test.kt`,kotlin);
  const mixed=await count(16,16,opts);
  assert.ok(mixed.skeleton_files.includes('ApiTest.kt'));
  await count(0,32,{targets:[api]});
  assert.deepEqual((await count(32,0,{targets:['main.js']})).test_contract_stats,plain.test_contract_stats);
  await count(1,31,{...opts,exclude:Array.from({length:35},(_,i)=>`main.test.${i}.js`)});
});

test('B2: only one contract parse and one snapshot; independent C2 and navigation accounting',async t=>{
  const {root,api,rel,put,suite,pack,xml,reference_slices}=b2Fixture(t);
  const source='package demo\nfun step(n:Box) = n\n';
  put(api,source);
  put('Box.kt',['package demo','data class Box(val n:Int)']);
  suite(' @Test fun fromBox() = assertNotNull(step(Box(9)))');
  const opts={targets:[api],reference_slices,include_test_contracts:true};
  const bare=await pack({...opts,include_test_contracts:false});
  const tests=await pack(opts);
  // web-tree-sitter seals Parser.parse. Count completed parses at disposal instead.
  const {parseSource}=await import('../server/lib/treesitter.mjs');
  const probe=await parseSource('package example','Probe.kt');
  const proto=Object.getPrototypeOf(probe.tree), dispose=proto.delete;
  probe.tree.delete();
  const released=[];
  const track=t.mock.method(proto,'delete',function() {
    try { released.push(this.rootNode.text.trimEnd()); }
    finally { dispose.call(this); }
  });
  const open=t.mock.method(fs,'openSync');
  const both=await pack({...opts,include_contracts:true});
  for (const name of [api,rel]) {
    assert.equal(open.mock.calls.filter(c=>c.arguments[0]===path.join(root,name)).length,1,name);
    const value=fs.readFileSync(path.join(root,name),'utf8').trimEnd();
    assert.equal(released.filter(text=>text===value).length,1,name);
  }
  open.mock.restore();track.mock.restore();
  assert.equal(both.test_contract_stats.cases,1);
  assert.deepEqual(both.test_contract_stats,tests.test_contract_stats);
  assert.equal(estimateTokens(xml(tests))-bare.token_count,tests.test_contract_stats.tokens);
  assert.equal(both.contract_stats.shapes,1);
  assert.equal(both.token_count-tests.token_count,both.contract_stats.tokens);
  assert.deepEqual(both.reference_stats,bare.reference_stats);
  const nav=await pack({...opts,include_contracts:true,include_navigation:true});
  assert.deepEqual(nav.test_contract_stats,both.test_contract_stats);
  assert.deepEqual(nav.contract_stats,both.contract_stats);
});

test('B2: oversized high-priority helper cannot orphan a piece or crowd out a short test',async t=>{
  const {suite,run,extract,reference_slices,xml}=b2Fixture(t);
  suite(' private fun f() = step() // '+ 'x'.repeat(2100),
    ' @Test fun preferred() = assertTrue(f())',' @Test fun shorter() = assertTrue(step())');
  const opts={test_hint:'preferred',token_budget:4000,reference_slices};
  const p=await run(opts);
  assert.equal(extract(p).ranges,'7-7');
  assert.equal(p.test_contract_stats.skipped_budget,1);
  assert.ok(p.test_contract_stats.tokens<=480);
  const exact=await run({...opts,soft_warn_tokens:p.token_count});
  assert.deepEqual(exact.test_contract_stats,p.test_contract_stats);
  const tight=await run({...opts,soft_warn_tokens:p.token_count-1});
  assert.equal(tight.test_contract_stats.tokens,0);
  assert.equal(tight.test_contract_stats.skipped_budget,2);
  assert.equal(estimateTokens(xml(p))-tight.token_count,p.test_contract_stats.tokens);
  assert.deepEqual(tight.warnings,[]);
});

test('B2: invalid UTF-8, large snapshots and excluded paths do not fall back to graph entries',async t=>{
  const {root,suite,rel,run,put,xml}=b2Fixture(t);
  suite(' @Test fun yes() = assertNotNull(step())');
  const valid=fs.readFileSync(path.join(root,rel));
  put('BadTest.kt',Buffer.concat([valid,Buffer.of(255)]));
  put('BigTest.kt',valid.toString()+'//'+ 'a'.repeat(256*1024));
  put('OmitTest.kt',valid);
  const p=await run({exclude:['OmitTest.kt'],auto_deps:true,skip_repo_map:false});
  assert.equal(p.test_contract_stats.scanned,3);
  assert.equal(p.test_contract_stats.cases,1);
  assert.doesNotMatch(xml(p),/(?:Omit|Bad|Big)Test\.kt/);
  assert.deepEqual(p.warnings,[]);
});

test('B2: nested Jupiter titles promote only literal, enabled, independent methods',async t=>{
  const {put,rel,run,extract}=b2Fixture(t);
  put(rel,['package demo','import org.junit.jupiter.api.*','import org.junit.jupiter.api.Assertions.assertTrue',
    'class Parent {',' @Nested inner class Checks {',
    '  @Test fun first() = assertTrue(step())','  @Test fun second() = assertTrue(step())',
    '  @Test @DisplayName("dynamic $target") fun third() = assertTrue(step())',
    '  @DisplayName("target") @Test fun fourth() = assertTrue(step())',
    ' }',' @Disabled @Nested inner class Old {','  @Test fun target() = assertTrue(step())',' }','}']);
  assert.equal(extract(await run({test_hint:'target'})).ranges,'6-7,9-9');
});

test('B2: root source set, unmarked paths and reserved skeletons do not alias a nested src marker',async t=>{
  const {put,run,extract}=b2Fixture(t);
  const target='src/main/kotlin/hidden/src/main/Api.kt';
  put(target,['package demo','fun step()=0']);
  const tests=['package demo','import org.junit.*','class Row {',' @Test fun pass() = Assert.assertNotNull(step())','}'];
  for (const file of ['ApiTest.kt','m/src/test/kotlin/Other.kt','src/androidTest/java/Actual.kt','src/test/kotlin/Reserved.kt']) put(file,tests);
  const p=await run({targets:[target],skeletons:['src/test/kotlin/Reserved.kt']});
  assert.equal(p.test_contract_stats.scanned,1);
  assert.equal(extract(p,'src/androidTest/java/Actual.kt').ranges,'4-4');
});

test('B2: V2 unbound assertion names never establish a JUnit constraint',async t=>{
  const {put,rel,run,extract}=b2Fixture(t);
  const rows=['package demo','import org.junit.Test','class C {',
    ' @Test fun a() = assertEquals(1,step())',' @Test fun b() = assertTrue(step()>0)',
    ' @Test fun c() = assertFalse(step()<0)',' @Test fun d() = assertNotNull(step())',
    ' @Test fun e() = assertThrows(E::class.java) { step() }',
    ' @Test fun good() = org.junit.Assert.assertNotNull(step())','}'];
  put(rel,rows);
  assert.equal(extract(await run()).ranges,'9-9');
  put(rel,[...rows.slice(0,2),'import org.junit.Assert.assertTrue as verify',
    'import other.assertFalse',...rows.slice(2,-1),' @Test fun alias() = verify(step()>0)','}']);
  assert.equal(extract(await run()).ranges,'11-12');
});

test('B2: V2 coroutine shells require a binding even inside expected tests',async t=>{
  const {put,rel,run,extract}=b2Fixture(t);
  const rows=['class C {',' @Test fun fake() = runBlocking { assertNotNull(step()) }',
    ' @Test(expected=E::class) fun wrong() { runTest { step() } }',
    ' @Test fun real() = kotlinx.coroutines.test.runTest { assertNotNull(step()) }','}'];
  const head=['package demo','import org.junit.Test','import org.junit.Assert.assertNotNull'];
  put(rel,[...head,...rows]);
  assert.equal(extract(await run()).ranges,'7-7');
  put(rel,[...head,'import kotlinx.coroutines.*','import kotlinx.coroutines.test.runTest',...rows]);
  assert.equal(extract(await run()).ranges,'7-9');
  put(rel,[...head,'import kotlinx.coroutines.runBlocking as block','import custom.runTest',...rows.slice(0,-1),
    ' @Test fun alias() = block { assertNotNull(step()) }','}']);
  assert.equal(extract(await run()).ranges,'9-10');
});

test('B2: V2 an owner from the default package needs an import in named tests',async t=>{
  const {put,api,rel,run,extract}=b2Fixture(t);
  put(api,['object Catalog { fun load() = 1 }']);
  const ranges=async (...head)=>{
    put(rel,[...head,'class C {',' @org.junit.Test fun original() = org.junit.Assert.assertNotNull(Catalog.load())',
      ' @org.junit.Test fun alias() = org.junit.Assert.assertNotNull(Books.load())','}']);
    const p=await run({targets:[api+':load']});
    assert.equal(p.test_contract_stats.scanned,1);
    return p.test_contract_stats.cases ? extract(p).ranges : '';
  };
  assert.equal(await ranges('package ui'),'');
  assert.equal(await ranges('package ui','import Catalog as Books'),'5-5');
  assert.equal(await ranges('package ui','import Catalog'),'4-4');
  assert.equal(await ranges(),'2-2');
  assert.equal(await ranges('import Catalog as Books'),'4-4');
  assert.equal(await ranges('import Catalog','import Catalog as Books'),'4-5');
});

test('B2: V2 member aliases block implicit owners but retain explicit and qualified calls',async t=>{
  const {put,api,rel,run,extract}=b2Fixture(t);
  put(api,['package demo','object Catalog { fun load() = 1 }']);
  for (const [pkg,imp,expected] of [['demo','','7-8'],['ui','import demo.*','7-8'],
    ['demo','import demo.Catalog','6-8'],['ui','import demo.Catalog','6-8'],['','','7-8']]) {
    put(rel,[pkg && 'package '+pkg,'import demo.Catalog.load as fetch',imp,'import org.junit.*','class Checks {',
      ' @Test fun original() = Assert.assertNotNull(Catalog.load())',
      ' @Test fun alias() = Assert.assertNotNull(fetch())',
      ' @Test fun qualified() = Assert.assertNotNull(demo.Catalog.load())','}']);
    assert.equal(extract(await run({targets:[api+':load']})).ranges,expected,pkg+' '+imp);
  }
});

test('B2: V2 object symbols include only callable methods of the selected declaration',async t=>{
  const {api,put,suite,run,extract}=b2Fixture(t);
  put(api,['package demo','fun load() = 9','object Catalog {',' fun load() = 1',' fun next() = 2',
    ' private fun hidden() = 3','}','object Other { fun load() = 4 }']);
  suite(...['load()','Other.load()','Catalog.hidden()','Catalog.load()','Catalog.next()'].map((call,i)=>
    ` @Test fun t${i}() = assertNotNull(${call})`));
  const opts={targets:[api+':Catalog']};
  assert.equal(extract(await run(opts)).ranges,'8-9');
  assert.equal(extract(await run({targets:[api+':load',...opts.targets]})).ranges,'5-5,8-9');
  assert.equal((await run({...opts,slices:{[api]:[[3,3]]}})).test_contract_stats.cases,0);
  assert.equal(extract(await run({...opts,slices:{[api]:[[4,4]]}})).ranges,'8-8');
  put(api,['package demo','object Catalog { fun load() = 1 }; fun load() = 9']);
  assert.equal(extract(await run(opts)).ranges,'8-8');
});

test('B2: V2 comments stay on forwarding lines and do not hide a literal display name',async t=>{
  const {suite,put,rel,run,extract}=b2Fixture(t);
  suite(' private fun f(n:Int) = step(n=n) // tail',' private fun g():Int {',
    '  return step() /* note */ // end',' }',' @Test fun a() = assertNotNull(f(3))',
    ' @Test fun b() = assertNotNull(g())');
  const p=await run();
  assert.equal(p.test_contract_stats.cases,2);
  assert.equal(extract(p).ranges,'5-10');
  put(rel,['package demo','import org.junit.jupiter.api.*','import org.junit.jupiter.api.Assertions.assertNotNull',
    'class C {',...['a','b','c'].map(name=>` @Test fun ${name}() = assertNotNull(step())`),
    ' @Test @DisplayName("promote" /* c */) fun d() = assertNotNull(step())','}']);
  assert.equal(extract(await run({test_hint:'promote'})).ranges,'5-6,8-8');
});

test('B2: V2 extension members are neither tests nor unqualified helper bindings',async t=>{
  const {suite,run,extract}=b2Fixture(t);
  suite(' @Test fun Int.bad() = assertNotNull(step())',
    ' private fun String.forward() = step()',' @Test fun fake() = assertNotNull(forward())',
    ' @Test fun good() = assertNotNull(step())');
  assert.equal(extract(await run()).ranges,'8-8');
  suite(' private fun String.step() = 0',' private fun forward() = step()',
    ' private fun <T> List<T>.forward() = step()', ' @Test fun real() = assertNotNull(forward())',
    ' @Test fun direct() = assertNotNull(step())');
  assert.equal(extract(await run()).ranges,'6-6,8-9');
});

test('B2: V2 source set markers follow platform case rules before scanning',async t=>{
  const {put,run,extract,source}=b2Fixture(t);
  const api='m/Src/Main/Api.kt', standard='m/src/test/kotlin/Example.kt', flat='tests/Flat.kt';
  put(api,source);
  const rows=['package demo','class C {',' @org.junit.Test fun active() = org.junit.Assert.assertNotNull(step())','}'];
  for (const name of [standard,flat]) put(name,rows);
  const p=await run({targets:[api]});
  const chosen=process.platform === 'win32' ? standard : flat;
  assert.equal(p.test_contract_stats.scanned,1);
  assert.deepEqual(p.skeleton_files.map(s=>s.toLowerCase()),[chosen.toLowerCase()]);
  assert.equal(extract(p,p.skeleton_files[0]).ranges,'3-3');
});

test('B2: V2 grouped annotations inspect every sibling and keep invocation arguments local',async t=>{
  const {put,rel,run,extract}=b2Fixture(t);
  put(rel,['package demo','import org.junit.*','import org.junit.Ignore as Off',
    'class C {',' @[Test Ignore] fun a() = Assert.assertNotNull(step())',
    ' @[Test() Off] fun b() = Assert.assertNotNull(step())',
    ' @[Test() Off("pause")] fun c() = Assert.assertNotNull(step())',
    ' @[Test org.junit.jupiter.api.Disabled] fun d() = Assert.assertNotNull(step())',
    ' @[Suppress("x") Test] fun good() = Assert.assertNotNull(step())',
    ' @[Suppress("x") Test(expected=E::class)] fun throwsCase() { step() }',
    ' @[Other(expected=E::class) Test()] fun noConstraint() { step() }','}',
    '@[Suppress("unused") Off] class Old {',' @Test fun old() = Assert.assertNotNull(step())','}']);
  assert.equal(extract(await run()).ranges,'9-10');
});

test('B2: V2 qualified expected exceptions are constraints but None and ordinary references are not',async t=>{
  const {suite,run,extract}=b2Fixture(t);
  suite(' @Test(expected=org.junit.Test.None::class) fun none() { step() }',
    ' @Test(expected=demo.Bad::other) fun ref() { step() }',
    ' @Test(expected=java.lang.IllegalArgumentException::class) fun rejects() { step() }');
  assert.equal(extract(await run()).ranges,'7-7');
});

test('B2: V2 imports across blank lines share aliases, conflicts and wrapper bindings',async t=>{
  const {put,rel,run,extract}=b2Fixture(t);
  const rows=['package demo','import org.junit.Test as Check','','import kotlinx.coroutines.runBlocking as block',
    '','import org.junit.Assert.assertNotNull as verify'];
  const body=['class C {',' @Check fun active() = block { verify(step()) }','}'];
  put(rel,[...rows,...body]);
  assert.equal(extract(await run()).ranges,'8-8');
  for (const other of ['Check','block','verify']) {
    put(rel,[...rows,'','import custom.wrong as '+other,...body]);
    assert.equal((await run()).test_contract_stats.cases,0,other);
  }
});

test('B2: V3 infix operator names do not read local vals, but operands do',async t=>{
  const {suite,run,extract}=b2Fixture(t);
  suite(' @Test fun unrelated() { val to=step(); assertEquals(1 to 2, 1 to 2) }',
    ' @Test fun nested() { val to=step(); assertNotNull(1 to 2 to 3) }',
    ' @Test fun left() { val to=step(); assertNotNull(to to 1) }',
    ' @Test fun right() { val to=step(); assertNotNull(1 to to) }',
    ' @Test fun direct() = assertNotNull(step() to 2)');
  assert.equal(extract(await run()).ranges,'7-9');
});

test('B2: V3 when binds after its initializer, with the same scope in arguments and statements',async t=>{
  const {suite,run,extract}=b2Fixture(t);
  suite(' @Test fun fake() = assertEquals(9, when (val step = { 9 }) { else -> step() })',
    ' @Test fun bad() { val x=step(); when(val x=42) { else -> assertEquals(42,x) } }',
    ' @Test fun unused() { when(val x=step()) { else -> assertEquals(9,9) } }',
    ' @Test fun chain() { val v=step(); when(val x=v) { else -> assertNotNull(x) } }',
    ' @Test fun actual() { when(val step=step()) { else -> assertNotNull(step) } }',
    ' @Test fun nested() = kotlinx.coroutines.runBlocking { when(val x=step()) { else -> assertTrue(x>0) } }',
    ' @Test fun after() { when(val step={9}) { else -> step() }; assertNotNull(step()) }');
  assert.equal(extract(await run()).ranges,'9-11');
});

test('B2: V3 coroutine results may consume local tails but never re-enable outer val chains',async t=>{
  const {suite,run,extract}=b2Fixture(t);
  const block='kotlinx.coroutines.runBlocking';
  suite(` @Test fun extra() { val x=step(); val y=${block} { x }; assertNotNull(y) }`,
    ` @Test fun discarded() { val x=${block} { val y=step(); 9 }; assertNotNull(x) }`,
    ` @Test fun chain() { val x=${block} { val a=step(); val b=a; b }; assertNotNull(x) }`,
    ` @Test fun tail() { val x=${block} { val y=step(); y }; assertNotNull(x) }`,
    ` @Test fun inner() { val unused=${block} { val x=step(); assertNotNull(x) } }`,
    ` @Test fun fromOuter() { val x=step(); val u=${block} { assertNotNull(x) } }`);
  assert.equal(extract(await run()).ranges,'8-10');
});

test('B2: V3 receiver and zero-argument lambdas do not introduce an implicit it',async t=>{
  const {suite,put,api,run,extract}=b2Fixture(t);
  for (const wrapper of ['kotlinx.coroutines.runBlocking','kotlinx.coroutines.test.runTest']) {
    suite(` @Test fun read() { val it=step(); ${wrapper} { assertNotNull(it) } }`);
    assert.equal(extract(await run()).ranges,'5-5');
  }
  put(api,['package demo','fun it() = 1']);
  suite(' @Test fun shadow() { val it={4}; kotlinx.coroutines.runBlocking { assertNotNull(it()) } }',
    ' @Test fun explicit() = kotlinx.coroutines.runBlocking { it -> assertNotNull(it()) }',
    ' @Test fun rb() = kotlinx.coroutines.runBlocking { assertNotNull(it()) }',
    ' @Test fun rt() = kotlinx.coroutines.test.runTest { assertNotNull(it()) }',
    ' @Test fun ex() { assertThrows(E::class.java) { it() } }');
  assert.equal(extract(await run({targets:[api]})).ranges,'7-9');
});

test('B2: V3 assertThrows unwraps only a resolved JUnit ThrowingRunnable execution block',async t=>{
  const {put,header,rel,run,extract}=b2Fixture(t);
  const sam='org.junit.function.ThrowingRunnable';
  const use=arg=>`assertThrows(E::class.java, ${arg} { step(-1) })`;
  put(rel,[...header.slice(0,3),`import ${sam}`,`import ${sam} as R`,'class C {',
    ' @Test fun msg() { assertThrows(step().toString(), E::class.java) { other() } }',
    ` @Test fun local() { val R={}; ${use('R')} }`,
    ` @Test fun fake() { ${use('custom.ThrowingRunnable')} }`,
    ` @Test fun named() { ${use('ThrowingRunnable')} }`,
    ` @Test fun full() { ${use(sam)} }`,
    ' @Test fun alias() { assertThrows("bad", E::class.java, R({ step(-1) })) }','}']);
  assert.equal(extract(await run()).ranges,'10-12');
  for (const extra of ['', 'import custom.ThrowingRunnable','class ThrowingRunnable(val run: () -> Unit)']) {
    put(rel,[...header.slice(0,3),extra,'class C {',` @Test fun fake() { ${use('ThrowingRunnable')} }`,'}']);
    assert.equal((await run()).test_contract_stats.cases,0);
  }
});

test('B2: V3 the JUnit None sentinel is not an expected exception under an alias',async t=>{
  const {put,header,rel,run,extract}=b2Fixture(t);
  put(rel,[...header.slice(0,3),'import org.junit.Test.None as Never','import java.lang.IllegalStateException as Boom',
    'class C {',' @Test(expected = Never::class) fun no() { step() }',
    ' @Test(expected = Test.None::class) fun no2() { step() }',
    ' @Test(expected = Boom::class) fun yes() { step() }',
    ' @Test(expected = Never::class) fun direct() { assertNotNull(step()) }','}']);
  assert.equal(extract(await run()).ranges,'9-10');
});

test('B2: V3 custom annotations with disabled names cannot suppress real JUnit cases',async t=>{
  const {put,header,rel,run,extract}=b2Fixture(t);
  for (const extra of ['annotation class Ignore','import custom.Ignore','import custom.Tag as Ignore']) {
    put(rel,[...header.slice(0,3),'import org.junit.Ignore as Off','import custom.Disabled',extra,
      '@Ignore class C {',' @Test @Off fun skip() = assertNotNull(step())',
      ' @[Test Ignore] fun yes() = assertNotNull(step())',
      ' @Test @Disabled fun also() = assertNotNull(step())','}']);
    assert.equal(extract(await run()).ranges,'9-10',extra);
  }
});

test('B2: V3 companion names shadow calls and assertions without disabling unrelated members',async t=>{
  const {suite,run,extract}=b2Fixture(t);
  for (const decl of ['fun step() = 9','val step = { 9 }']) {
    suite(' companion object Named {',`  ${decl}`,'  fun assertTrue(b: Boolean) = Unit',' }',
      ' @Test fun local() = assertNotNull(step())',
      ' @Test fun fake() = assertTrue(demo.step()>0)',
      ' @Test fun ok() = assertNotNull(demo.step())');
    assert.equal(extract(await run()).ranges,'11-11');
  }
  suite(' companion object { fun distinct() = 2 }',' @Test fun good() = assertNotNull(step())');
  assert.equal(extract(await run()).ranges,'6-6');
});

test('B2: V3 explicit companion paths and owner shortcuts agree, arbitrary owner paths do not',async t=>{
  const {put,api,suite,run,extract}=b2Fixture(t);
  for (const name of ['Maker','']) {
    put(api,['package demo','class Store {',` companion object ${name} {`,'  fun make() = 1',' }','}']);
    suite(' @Test fun wrong() = assertNotNull(Store.Other.make())',
      ' @Test fun shortName() = assertNotNull(Store.make())',
      ` @Test fun explicit() = assertNotNull(Store.${name || 'Companion'}.make())`);
    assert.equal(extract(await run({targets:[api]})).ranges,'6-7');
  }
});

test('B2: V3 annotations and classes with only hidden constructors are not production constructors',async t=>{
  const {put,api,suite,run,extract}=b2Fixture(t);
  suite(' @Test fun make() = assertNotNull(Row(1))');
  for (const decl of ['annotation class Row(val n: Int)','class Row {\n private constructor(n: Int) {}\n}',
    'class Row private constructor(n: Int)']) {
    put(api,['package demo',decl]);
    assert.equal((await run({targets:[api]})).test_contract_stats.cases,0,decl);
  }
  put(api,['package demo','class Row {',' constructor(n:Int) {}','}']);
  assert.equal(extract(await run({targets:[api]})).ranges,'5-5');
});

test('B2: V3 one safe forwarding proof suffices regardless of the order of rejected branches',async t=>{
  const {suite,run,extract,xml}=b2Fixture(t);
  const marker=['[RED','ACTED_','AWS_KEY]'].join('');
  for (const checks of ['assertNotNull(a()); assertNotNull(b())','assertNotNull(b()); assertNotNull(a())',
    'assertEquals(a(),b())','val v = a()+b(); assertNotNull(v)']) {
    suite(` private fun a() = step() // ${marker}`,' private fun b() = step()',` @Test fun ok() { ${checks} }`);
    const p=await run();
    assert.equal(extract(p).ranges,'6-7');
    assert.equal(p.test_contract_stats.skipped_redacted,0);
    assert.ok(!xml(p).includes(marker));
  }
});

test('B2: V3 this selects only the current suite helper, never a different receiver or recursion',async t=>{
  const {suite,run,extract}=b2Fixture(t);
  suite(' private fun f() = step()',' private fun loop():Int = step(this.loop())',
    ' @Test fun bad() = assertNotNull(other.f())',
    ' @Test fun wrongThis() = kotlinx.coroutines.runBlocking { assertNotNull(this.f()) }',
    ' @Test fun recurse() = assertNotNull(this.loop())',
    ' @Test fun ok() = assertNotNull(this.f())');
  assert.equal(extract(await run()).ranges,'5-5,10-10');
});

test('B2: V3 same-module mirror affinity survives competing file names in another active module',async t=>{
  const {put,run,extract}=b2Fixture(t);
  const a='alpha/src/main/java/Small.kt',b='beta/src/main/java/Store.kt',rel='beta/src/test/java/StoreTest.kt';
  put(a,['package first','fun zero() = 0']);
  put(b,['package demo','fun step() = 1']);
  for (let i=0;i<32;i++) put(`alpha/src/test/kotlin/d${i}/StoreTest.kt`,[`package d${i}`,`class Noise${i}`]);
  put(rel,['package demo','import org.junit.*','class S {',' @Test fun ok() = Assert.assertNotNull(step())','}']);
  for (const targets of [[a,b],[b,a]]) {
    const p=await run({targets});
    assert.equal(p.test_contract_stats.scanned,32);
    assert.equal(extract(p,rel).ranges,'4-4');
  }
});

test('B2: V3 a visible same-package property still shadows a star import outside its focus',async t=>{
  const {put,rel,api,run,extract}=b2Fixture(t);
  put('Alt.kt',['package ui','val step = { 9 }','fun different() = 1']);
  put(rel,['package ui','import org.junit.*','import demo.*','class C {',
    ' @Test fun fake() = Assert.assertNotNull(step())',' @Test fun real() = Assert.assertNotNull(demo.step())','}']);
  assert.equal(extract(await run({targets:[api+':step','Alt.kt:different']})).ranges,'6-6');
});

test('B2: V3 a rejected second choice does not spend a language turn',async t=>{
  const {api,rel,suite,put,run,extract}=b2Fixture(t);
  put('main.js','export function plus(n) { return n+1; }\n');
  const js='main.test.js';
  put(js,["import {plus} from './main.js';",
    "test('one', () => assert.equal(plus(1),2));",
    `test('two', () => assert.equal(plus(1),2)); // ${'x'.repeat(2600)}`,
    "test('six', () => assert.equal(plus(1),2));"]);
  suite(...['one','two','six'].map(s=>`  @Test fun ${s}() = assertNotNull(step())`));
  const opts={targets:['main.js:plus',api+':step'],token_budget:4000,soft_warn_tokens:4000};
  const expected=await run({...opts,include_test_contracts:false,
    reference_slices:{[js]:[[2,2],[4,4]],[rel]:[[5,5]]}});
  const tight=await run({...opts,soft_warn_tokens:expected.token_count});
  assert.equal(extract(tight,js).ranges,'2-2,4-4');
  assert.equal(extract(tight).ranges,'5-5');
  assert.equal(tight.test_contract_stats.cases,3);
  assert.equal(tight.test_contract_stats.skipped_budget,3);
  assert.equal(tight.token_count,expected.token_count);
  assert.equal(tight.test_contract_stats.tokens,expected.reference_stats.tokens);
  const wide=await run(opts);
  assert.equal(wide.test_contract_stats.cases,5);
  assert.equal(extract(wide).ranges,'5-7');
});

test('B2: V4 conflicting disabled annotations are not evidence even under aliases',async t=>{
  const {rel,put,run,extract}=b2Fixture(t);
  for (const full of ['org.junit.Ignore','org.junit.jupiter.api.Disabled','org.junit.jupiter.api.TestFactory']) {
    const short=full.split('.').at(-1);
    for (const alias of [false,true]) {
      const suffix=alias?' as Off':'';
      const imports=[`import ${full}${suffix}`,`import custom.${short}${suffix}`];
      if (alias) imports.reverse();
      const mark=alias?'Off':short;
      put(rel,['package demo','import org.junit.Test','import org.junit.Assert.assertNotNull',...imports,
        'class C {',` @[Test ${mark}] fun no() = assertNotNull(step())`,
        ' @Test fun yes() = assertNotNull(step())','}',`@${mark} class Other {`,
        ' @Test fun disabled() = assertNotNull(step())','}']);
      assert.equal(extract(await run()).ranges,'8-8',full+suffix);
    }
  }
});

test('B2: V4 value and function shadows cannot hide JUnit annotation types or packages',async t=>{
  const {rel,put,run,extract}=b2Fixture(t);
  for (const member of ['val Ignore = false','fun Ignore() = false','val org = "acme"','val Test = false']) {
    put(rel,['package demo','import org.junit.*','import org.junit.Assert.assertNotNull','class C {',
      ` ${member}`,' @Ignore @Test fun disabled() = assertNotNull(step())',
      ' @org.junit.Ignore @org.junit.Test fun alsoOff() = assertNotNull(step())',
      ' @org.junit.Test fun qualified() = assertNotNull(step())',
      ' @Test fun normal() = assertNotNull(step())','}']);
    assert.equal(extract(await run()).ranges,'8-9',member);
  }
  put(rel,['package demo','import org.junit.*','annotation class Test','annotation class Ignore','class C {',
    ' @Test fun fake() = Assert.assertNotNull(step())',
    ' @Ignore @org.junit.Test fun real() = Assert.assertNotNull(step())','}']);
  assert.equal(extract(await run()).ranges,'7-7');
});

test('B2: V4 production values cannot impersonate the annotation namespace',async t=>{
  const {api,rel,put,run,extract}=b2Fixture(t);
  put(api,['package demo','fun step() = 1','val Ignore = true','val Test = 1']);
  put(rel,['package demo','import org.junit.*','class C {',
    ' @Test @Ignore fun disabled() = Assert.assertNotNull(step())',
    ' @Test fun good() = Assert.assertNotNull(step())','}']);
  assert.equal(extract(await run()).ranges,'5-5');
});

test('B2: V4 aliases cannot expose a lower priority star provider or erase a competing one',async t=>{
  const {api,rel,put,run,extract}=b2Fixture(t);
  for (const binding of ['fun step() = 9','val step = { 9 }']) {
    put('Alpha.kt',['package alpha',binding,'fun outside() = 3']);
    for (const [pkg,list] of [['alpha',['demo.*']],['ui',['alpha.*','demo.*']],['ui',['demo.*','alpha.*']]]) {
      const header=['package '+pkg,'import org.junit.*','import alpha.step as localStep',...list.map(x=>'import '+x)];
      const methods=['class C {',' @Test fun shadowed() = Assert.assertNotNull(step())',
        ' @Test fun local() = Assert.assertNotNull(localStep())',
        ' @Test fun ok() = Assert.assertNotNull(demo.step())','}'];
      const opts={targets:['Alpha.kt:outside',api+':step']};
      put(rel,[...header,...methods]);
      const line=header.length+4;
      assert.equal(extract(await run(opts)).ranges,`${line}-${line}`,pkg+binding);
      put(rel,[...header,'import demo.step',...methods]);
      assert.equal(extract(await run(opts)).ranges,`${line-1}-${line-1},${line+1}-${line+1}`);
    }
  }
});

test('B2: V4 renamed owners do not silently resolve to another star import',async t=>{
  const {api,rel,put,run,extract}=b2Fixture(t);
  for (const pkg of ['demo','alt']) put(pkg==='demo'?api:'Alt.kt',['package '+pkg,'object Repo {',' fun read()=1','}']);
  put(rel,['package ui','import org.junit.*','import demo.*','import alt.*','import alt.Repo as Other','class C {',
    ' @Test fun ambiguous() = Assert.assertNotNull(Repo.read())',
    ' @Test fun renamed() = Assert.assertNotNull(Other.read())',
    ' @Test fun direct() = Assert.assertNotNull(demo.Repo.read())','}']);
  assert.equal(extract(await run({targets:[api,'Alt.kt']})).ranges,'8-9');
});

test('B2: V4 damaged expression recovery stays inside one physical line',async t=>{
  const {rel,put,run,extract}=b2Fixture(t);
  const header=['package demo','import org.junit.*','class C {'];
  const good=' @Test fun good() = Assert.assertNotNull(step())';
  for (const broken of [[' @Test fun broken() = foo(',' @Ignore'],[' @Test fun broken() = (','  1 + )']]) {
    put(rel,[...header,...broken,good,'}']);
    assert.equal((await run()).test_contract_stats.cases,0);
  }
  put(rel,[...header,' @Test fun broken() = (1 + )',good,'}']);
  assert.equal(extract(await run()).ranges,'5-5');
});

test('B2: V4 a non-navigation callee may be a focused result, not an uncalled lambda',async t=>{
  const {api,put,suite,run,extract}=b2Fixture(t);
  put(api,['package demo','fun step(n:Int=0): () -> Int = { n }']);
  suite(' @Test fun fake() { val step={7}; assertEquals(7,step()) }',
    ' @Test fun closure() { val f={step()}; assertNotNull(f) }',
    ' @Test fun indirect() { val f=step(); val g=f; assertNotNull(g()) }',
    ' @Test fun call() = assertEquals(0,step()())',
    ' @Test(expected=E::class) fun ex() { step(-1)() }',
    ' @Test fun saved() { val f=step(); assertEquals(0,f()) }');
  assert.equal(extract(await run()).ranges,'8-10');
});

test('B2: V4 destructuring binds components, not a sibling or a mutable alias',async t=>{
  const {api,put,suite,run,extract}=b2Fixture(t);
  put(api,['package demo','data class Receipt(val code:Int, val text:String)','fun step(n:Int) = Receipt(n,"ok")']);
  suite(' @Test fun unused() { val (code)=step(1); assertEquals(1,1) }',
    ' @Test fun mutable() { var (code)=step(2); code=7; assertEquals(7,code) }',
    ' @Test fun shadow() { val (code)=step(3); if(true) { val code=4; assertEquals(4,code) } }',
    ' @Test fun first() { val (code)=step(4); assertEquals(4,code) }',
    ' @Test fun second() { val (_,text)=step(5); assertNotNull(text) }');
  assert.equal(extract(await run()).ranges,'8-9');
});

test('B2: V4 an enum with no body has no constructor witness',async t=>{
  const {put,api,suite,run}=b2Fixture(t);
  put(api,['package demo','enum class Empty']);
  suite(' @Test fun fake() = assertNotNull(Empty())');
  assert.equal((await run({targets:[api]})).test_contract_stats.cases,0);
});

test('B2: V4 a public secondary constructor remains callable behind a private primary',async t=>{
  const {put,api,suite,run,extract}=b2Fixture(t);
  suite(' @Test fun actual() = assertNotNull(Row())');
  for (const visibility of ['private ','']) {
    put(api,['package demo','class Row private constructor(val n:Int) {',` ${visibility}constructor() : this(0)`,'}']);
    const p=await run({targets:[api+':Row'],include_contracts:true});
    if (visibility) assert.equal(p.test_contract_stats.cases,0);
    else assert.equal(extract(p).ranges,'5-5');
  }
});

test('B2: V4 Jupiter assertThrows only consumes its executable, never the message supplier',async t=>{
  const {rel,put,run,extract}=b2Fixture(t);
  put(rel,['package demo','import org.junit.jupiter.api.*','class C {',
    ' @Test fun message() = Assertions.assertThrows(E::class.java, { other() }) { step().toString() }',
    ' @Test fun direct() = Assertions.assertThrows(E::class.java, { step() }, "failure")',
    ' @Test fun tail() = Assertions.assertThrows(E::class.java) { step() }','}']);
  assert.equal(extract(await run()).ranges,'5-6');
});

test('B2: V4 safe calls and references are not qualified declaration paths',async t=>{
  const {api,put,suite,run,extract}=b2Fixture(t);
  put(api,['package demo','object Catalog {',' fun load()=4','}']);
  suite(' @Test fun safe() = assertNotNull(Catalog?.load())',
    ' @Test(expected=a?.b::class) fun invalid() { Catalog.load() }',
    ' @Test fun ok() = assertNotNull(Catalog.load())');
  assert.equal(extract(await run({targets:[api]})).ranges,'7-7');
});

test('B2: V5 compact object bodies do not discard an independent assertion or supply one',async t=>{
  const {suite,run,extract}=b2Fixture(t);
  suite(' @Test fun nestedOnly() { val o = object { fun id() = step() }; assertNotNull(o) }',
    ' @Test fun direct() { val o = object { fun id() = 1 }; assertEquals(1, step()) } // keep',
    ' @Test fun shadow() { val step = object { operator fun invoke() = 1 }; assertEquals(1, step()) }');
  const p=await run();
  assert.equal(p.test_contract_stats.cases,1);
  assert.equal(extract(p).ranges,'6-6');
});

test('B2: V5 compact local classes keep outer evidence but not nested calls or real damage',async t=>{
  const {suite,run,extract}=b2Fixture(t);
  suite(' @Test fun nestedOnly() { class Inner { fun id() = assertNotNull(step()) }; assertTrue(true) }',
    ' @Test fun good() {',
    '   class Local { fun id() = 1 }',
    '   val n = step()',
    '   assertEquals(1, n)',
    ' }',
    ' @Test fun bad() { val n = (1 + ); assertNotNull(step()) }',
    ' @Test fun sibling() = assertNotNull(step())');
  const p=await run();
  assert.equal(p.test_contract_stats.cases,2);
  assert.equal(extract(p).ranges,'6-10,12-12');
});

test('B2: V5 compact bodies in multiline expression tests do not invalidate their suite',async t=>{
  const {suite,run,extract}=b2Fixture(t);
  suite(' @Test',' fun wrapped() = kotlinx.coroutines.runBlocking {',
    '   val o = object { fun id() = 1 }',
    '   assertNotNull(step())',' }',
    ' @Test fun unrelated() = assertTrue(true)',
    ' @Test fun independent() = assertNotNull(step())');
  const p=await run({include_contracts:true});
  assert.equal(p.test_contract_stats.cases,2);
  assert.equal(extract(p).ranges,'5-9,11-11');
});

test('B2: V5 file extension properties do not reserve a same-package or imported function',async t=>{
  const {rel,put,run,extract}=b2Fixture(t);
  for (const header of [['package demo'],['package ui','import demo.step']]) {
    put(rel,[...header,'import org.junit.*','val String.step: Int get() = 9','class Queue {',
      ' @Test fun real() = Assert.assertNotNull(step())',
      ' @Test fun wrongReceiver() = Assert.assertNotNull("x".step)','}']);
    const p=await run();
    const line=header.length+4;
    assert.equal(p.test_contract_stats.cases,1);
    assert.equal(extract(p).ranges,`${line}-${line}`);
  }
});

test('B2: V5 member and companion extension properties leave functions and helpers unqualified',async t=>{
  const {suite,run,extract}=b2Fixture(t);
  for (const rows of [[' val String?.step: Int get() = 9'],[' companion object {',
    '   val <T> List<T>.step: Int get() = 9',' }']]) {
    suite(...rows,' val String.forward: Int get() = 9',' private fun forward() = step()',
      ' @Test fun viaHelper() = assertEquals(1, forward())',
      ' @Test fun direct() = assertEquals(1, step())');
    const p=await run();
    assert.equal(p.test_contract_stats.cases,2);
    assert.equal(extract(p).ranges,`${rows.length+6}-${rows.length+8}`);
  }
});

test('B2: V5 dots inside a normal property type or initializer do not cancel shadowing',async t=>{
  const {suite,run,extract}=b2Fixture(t);
  for (const property of ['val step: () -> kotlin.Int = { 9 }','val step = Holder.fn']) {
    suite(' val String.step: Int get() = 9',` ${property}`,
      ' @Test fun local() = assertEquals(9, step())',
      ' @Test fun qualified() = assertEquals(1, demo.step())');
    const p=await run();
    assert.equal(p.test_contract_stats.cases,1);
    assert.equal(extract(p).ranges,'8-8');
  }
});

const a3Pack = {format:'selective_hashline', token_budget:12000, soft_warn_tokens:12000};
const a3Outlines = text => text.match(/<outline [\s\S]*?<\/outline>/g)?.join('\n') || '';

async function a3Navigation(t, files, slices) {
  const {root,pack,xml} = referenceFixture(t);
  for (const [file,lines] of Object.entries(files)) writeRel(root,file,lines.join('\n')+'\n');
  const args = {...a3Pack,targets:Object.keys(slices),slices};
  const base = await pack(args);
  return async (extra=1800, reverse=false) => {
    const limit = base.token_count + extra;
    const p = await pack({...args,targets:reverse ? [...args.targets].reverse() : args.targets,
      include_navigation:true,soft_warn_tokens:limit});
    const text = xml(p);
    assert.equal(p.token_count,estimateTokens(text));
    assert.equal(p.bundle_xml_sha256,sha256Text(text));
    assert.ok(p.token_count <= limit);
    assert.deepEqual(p.file_hashes,base.file_hashes);
    assert.equal(p.token_advisory.hashline_rows,base.token_advisory.hashline_rows);
    if (!reverse) assert.equal(text.match(/<files>[\s\S]*?<\/files>/)[0],xml(base).match(/<files>[\s\S]*?<\/files>/)[0]);
    assert.match(text,/<coverage readonly="true">/);
    return a3Outlines(text);
  };
}

test('A3: coverage, full hidden signature and first proven call get successive turns', async t => {
  const run = await a3Navigation(t,{'Queue.ts':[
    'export function idle(u: number): number { return u; }','',
    'export function send(n: number): number { return n; }','',
    'function tiny(flag: boolean) {','  return flag;','}','',
    'async function pump(queue: string[], take: number = secretLimit()) {',
    '  const current = queue[0];','  // hidden','  return current;','}','send(1); send(2);',
  ]},{'Queue.ts':[[1,1],[3,3],[6,6],[10,10],[12,12]]});
  assert.equal(await run(30),'');
  const header = /owner L9-13 async function pump\(queue: string\[\], take: number\)/;
  assert.match(await run(65),header);
  const pair = await run(90);
  assert.match(pair,header);
  assert.match(pair,/calls_outside L3 send count=2 lines=L14 \(same_file_static_direct_only\)/);
  assert.doesNotMatch(pair,/secretLimit|tiny|idle/);
  const wide = await run();
  assert.match(wide,/owner L5-7 function tiny/);
  assert.match(wide,/calls_outside L1 idle count=0/);
  assert.doesNotMatch(wide,/secretLimit/);
});

test('A3: independent gaps win, each file gets a first turn, XML order stays stable', async t => {
  const files = {'a.js':['function near(v) {','  return v;','}','','function wide(arg) {',
    '  use(arg);','  // gap','  return arg;','}'], 'z.kt':['fun show(id: Int = hidden()): Int {','  return id','}']};
  for (const near of [[[2,2]],[[2,2],[3,3],[2,2],[2,3]]]) {
    const run = await a3Navigation(t,files,{'z.kt':[[2,2]],'a.js':[...near,[6,6],[8,8]]});
    const first = await run(58);
    assert.equal(first,await run(58,true));
    assert.match(first,/function wide\(arg\)/);
    assert.doesNotMatch(first,/show/);
    const text = await run(80);
    assert.equal(text,await run(80,true));
    assert.match(text,/owner L5-9 function wide\(arg\)[\s\S]*owner L1-3 fun show\(id: Int\): Int/);
    assert.doesNotMatch(text,/hidden|near/);
  }
});

test('A3: at equal coverage prefer safe function parameters to a bare binding', async t => {
  const run = await a3Navigation(t,{'a.js':[
    'const list = [','  1,','];','function work(flag = fallback()) {','  return flag;','}',
  ]},{'a.js':[[2,2],[5,5]]});
  const tight = await run(56);
  assert.match(tight,/owner L4-6 function work\(flag\)/);
  assert.doesNotMatch(tight,/list|fallback/);
  assert.match(await run(),/owner L1-3 const list/);
});

test('A3: prefer the nearest tied enclosing function and the busiest proven call', async t => {
  const lines = ['function outer() {','  function inner() {','    return 42;','  }','}',
    'function x() {}','function y() {}','x();y();y();'];
  const run = await a3Navigation(t,{'f.js':lines},{'f.js':[[3,3],[6,7]]});
  const tight = await run(73);
  assert.match(tight,/owner L2-4 function inner\(\)/);
  assert.match(tight,/calls_outside L7 y count=2 lines=L8 /);
  assert.doesNotMatch(tight,/outer|calls_outside L6/);
  const wide = await run();
  assert.match(wide,/outer[\s\S]*inner[\s\S]*calls_outside L6 x count=1[\s\S]*calls_outside L7 y count=2/);
  const {sliceNavigation} = await import('../server/lib/treesitter.mjs');
  const rows = ranges => sliceNavigation(lines.join('\n'),'f.js',ranges);
  const raw = [[7,7],[3,3],[6,6],[3,3],[6,7]];
  assert.deepEqual(await rows(raw),await rows([[3,3],[6,7]]));
  assert.deepEqual(raw,[[7,7],[3,3],[6,6],[3,3],[6,7]]);
  assert.deepEqual(await rows(Array(128).fill([3,3])),await rows([[3,3]]));
  for (const bad of [[[5,1]], [[0,2]], [[3,3],null], [[1,1.5]], [[1,2**53]], [[3,3,4]], Array(129).fill([3,3])]) {
    assert.deepEqual(await rows(bad),[]);
  }
});

test('A3: turns restart per priority and alternate files beyond the first hidden header', async t => {
  const trio = key => [1,2,3].flatMap(i=>[`function ${key}${i}(v) {`,'  return v;','}']);
  const selected = [[2,2],[5,5],[8,8]];
  const run = await a3Navigation(t,{'a.js':trio('a'),'z.js':trio('z')},{'a.js':selected,'z.js':selected});
  const four = await run(91);
  assert.equal(four,await run(91,true));
  assert.match(four,/a1\(v\)[\s\S]*a2\(v\)[\s\S]*z1\(v\)[\s\S]*z2\(v\)/);
  assert.doesNotMatch(four,/[az]3\(v\)/);
  const mixed = await a3Navigation(t,{
    'a.js':[...trio('a').slice(0,3),'function a2(v) { return v; }'],
    'z.js':['function z2(v) { return v; }','// tail'],
  },{'a.js':[[2,2],[4,4]],'z.js':[[1,1]]});
  assert.match(await mixed(65,true),/a1\(v\)[\s\S]*a2\(v\)/);
});

test('A3: late owner displaces early visible headers within the existing caps', async t => {
  const run = await a3Navigation(t,{'Busy.js':[
    ...Array.from({length:26},(_,i)=>[`function f${i}() {}`,'']).flat(),
    'function late(value) {','  return value;','}',
  ]},{'Busy.js':[...Array.from({length:26},(_,i)=>[2*i+1,2*i+1]),[54,54]]});
  const rows = await run();
  assert.match(rows,/owner L53-55 function late\(value\)/);
  assert.ok(rows.match(/owner L/g).length <= 12);
  assert.ok(rows.match(/calls_outside L/g).length <= 8);
});

test('A3: declaration name line controls visibility, shadowed calls stay unknown', async t => {
  const run = await a3Navigation(t,{'Jobs.js':[
    'function','seen(x) {','  return x;','}', 'function run(n) { return n; }',
    'function','missed(task) {','  return task;','}', 'function local(seen) { seen(1); }','run(1);','missed(2);',
  ]},{'Jobs.js':[[2,2],[5,6]]});
  const tight = await run(75);
  assert.match(tight,/owner L6-9 function missed\(task\)/);
  assert.match(tight,/calls_outside L5 run count=1/);
  assert.doesNotMatch(tight,/seen|calls_outside L7/);
  assert.match(await run(),/calls_outside L2 seen count=unknown/);
});

test('A3: navigation does not reprice other evidence or change grants', async t => {
  const {root,pack,xml,reference_slices} = referenceFixture(t);
  const args = {...a3Pack,targets:['main.js'],slices:{'main.js':[[2,2]]},reference_slices,
    include_test_contracts:true,include_contracts:true};
  const base = await pack(args), off = await pack({...args,include_navigation:false});
  const on = await pack({...args,include_navigation:true});
  assert.equal(xml(base).replace(base.bundle_id,''),xml(off).replace(off.bundle_id,''));
  assert.equal(base.token_count,off.token_count);
  assert.deepEqual(readMainGrants(xml(on),root),readMainGrants(xml(base),root));
  for (const field of ['target_files','skeleton_files','file_hashes','test_contract_stats','contract_stats','reference_stats']) {
    assert.deepEqual(on[field],base[field]);
  }
  assert.equal(on.token_advisory.hashline_rows,1);
});

test('A3: advisory counts actual logical row occurrences, not CDATA, references or gaps', async t => {
  const {root,pack,xml,local} = referenceFixture(t);
  writeRel(root,'x.txt','\uFEFF7:ab|x\r\n\r\n]]>\r\nlast\r\n');
  writeRel(root,'read.txt','5:cd|fake\n8:ff|not an anchor\n');
  const args = {...a3Pack,targets:['x.txt'],slices:{'x.txt':[[1,2],[4,99]]},reference_slices:{'read.txt':[[1,2]]}};
  const p = await pack(args);
  const expected = p.token_count + 6;
  assert.deepEqual(p.token_advisory,{hashline_rows:3,estimated_tokens:expected,over_budget:false,over_soft_limit:false});
  assert.equal(estimateTokens(xml(p)),p.token_count);
  assert.doesNotMatch(xml(p),/token_advisory/);
  assert.ok(!('token_advisory' in loadBundleMeta(p.bundle_id,local.plugin_data_dir)));
  for (const [change,rows] of [[{slices:{'x.txt':[[1,3],[3,4]]}},5],[{slices:undefined},4],[{format:'search_replace'},0]]) {
    const r = await pack({...args,...change});
    assert.equal(r.token_advisory.hashline_rows,rows);
    assert.equal(r.token_advisory.estimated_tokens,r.token_count+2*rows);
  }
  for (const delta of [0,1]) {
    const r = await pack({...args,soft_warn_tokens:expected-delta});
    assert.equal(r.token_count,p.token_count);
    assert.deepEqual(r.warnings,p.warnings);
    assert.deepEqual(r.token_advisory,{...p.token_advisory,over_soft_limit:delta===1});
  }
  for (const request of [{mode:'discover',skip_repo_map:true},{mode:'resume',bundle_id:p.bundle_id},
      {mode:'append_delta',append_to_bundle_id:p.bundle_id,need_files:['main.js']}]) {
    assert.ok(!('token_advisory' in await packContext({...local,...request})));
  }
});

test('A3: per-file formats, demotion, merged symbols and redacted anchors', async t => {
  const {root,pack,xml} = referenceFixture(t);
  writeRel(root,'many.txt','x\n'.repeat(2001));
  writeRel(root,'small.txt','7:ab|a\n\n');
  writeRel(root,'spare.js','function drop() {\n'+'  touch(22);\n'.repeat(500)+'}\n');
  const mixed = await pack({targets:['many.txt','small.txt'],format:'auto'});
  assert.match(xml(mixed),/mixed_formats="true"/);
  assert.equal(mixed.token_advisory.hashline_rows,2);
  const trimmed = await pack({...a3Pack,targets:['small.txt','spare.js'],hard_cap_tokens:1500});
  assert.match(xml(trimmed),/path="spare.js" tier="skeleton"/);
  assert.equal(trimmed.token_advisory.hashline_rows,2);
  // Both symbols include context padding. Count the third line once, not once per symbol.
  writeRel(root,'lib.js','function first() {}\nfunction next() {}\n// '+ 'AKIA'+'0'.repeat(16)+'\n');
  const both = await pack({...a3Pack,targets:['lib.js:first','lib.js:next']});
  assert.match(xml(both),/ranges="1-3" redacted_lines="3"/);
  assert.equal(both.token_advisory.hashline_rows,3);
});

test('A3: redaction retains a Hashline anchor per physical line of a multiline block', async t => {
  const {root,pack,xml} = referenceFixture(t);
  const marker = kind => '-----'+kind+' PRIVATE '+'KEY-----';
  const lines = ['before',marker('BEGIN'),'synthetic','sample',marker('END'),'after'];
  writeRel(root,'doc.txt',lines.join('\r\n')+'\r\n');
  const p = await pack({...a3Pack,targets:['doc.txt']});
  const text = xml(p);
  assert.match(text,/redacted_lines="2,3,4,5"/);
  const body = text.match(/<file path="doc.txt"[^>]*><!\[CDATA\[([\s\S]*?)\]\]><\/file>/)[1];
  assert.doesNotMatch(body,/synthetic|sample/);
  assert.deepEqual(body.split('\n').map(s=>s.split(':')[0]),['1','2','3','4','5','6']);
  assert.equal(p.token_advisory.hashline_rows,lines.length);
});

test('A3: flags use clamped thresholds independently without changing the pack', async t => {
  const {root,pack,xml} = referenceFixture(t);
  writeRel(root,'lines.txt','x\n'.repeat(380));
  const args = {...a3Pack,targets:['lines.txt'],token_budget:5000};
  const p = await pack(args), total = p.token_advisory.estimated_tokens;
  const exact = await pack({...args,token_budget:total});
  const tight = await pack({...args,token_budget:total-1});
  const capped = await pack({...args,hard_cap_tokens:1500});
  for (const r of [exact,tight,capped]) {
    assert.equal(r.token_count,p.token_count);
    assert.deepEqual(r.warnings,p.warnings);
    assert.equal(r.token_count,estimateTokens(xml(r)));
  }
  assert.deepEqual(exact.token_advisory,p.token_advisory);
  assert.deepEqual(tight.token_advisory,{...p.token_advisory,over_budget:true});
  assert.deepEqual(capped.token_advisory,{...p.token_advisory,over_budget:true,over_soft_limit:true});
});
