import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import {execFileSync} from 'node:child_process';
import {buildDependencyGraphAndRepoMap as build,clearAstCache} from '../server/lib/treesitter.mjs';
import {isPrivateStoragePath} from '../server/lib/paths.mjs';

function setup(t){
  const root=fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(),'graph-')));
  t.after(()=>fs.rmSync(root,{recursive:true,force:true}));
  const ws=path.join(root,'app'),cacheDir=path.join(root,'private');
  fs.mkdirSync(ws);fs.mkdirSync(cacheDir);
  const files=['a.js','b.js','c.js'];
  const write=(name,code)=>fs.writeFileSync(path.join(ws,name),code);
  write('a.js',"import {x} from './b.js';\n// NEVER_STORE_BODY\n");
  for (const f of files.slice(1)) write(f,'export function x(){}');
  const run=(options={})=>build(ws,files,{cacheDir,...options});
  return {run,ws,files,write,cacheDir,cache:path.join(cacheDir,'repo-cache')};
}
test('persist index, edges and ranks; same-size preserved-mtime edits rebuild only affected edges',async t=>{
  const f=setup(t);const initial=await f.run();assert.equal(initial.stats.parsed,3);
  assert.ok(initial.adjOut.get('a.js').has('b.js'));
  clearAstCache();const warm=await f.run();assert.equal(warm.stats.disk_hits,3);
  assert.equal(warm.stats.ranks_reused,true);assert.deepEqual(warm.formatRepoMap(),initial.formatRepoMap());
  const file=path.join(f.ws,'a.js'), before=fs.statSync(file);
  f.write('a.js',"import {x} from './c.js';\n// NEVER_STORE_BODY\n");
  fs.utimesSync(file,before.atime,before.mtime);
  const changed=await f.run();assert.equal(changed.stats.parsed,1);assert.equal(changed.stats.edges_reused,2);
  assert.deepEqual([...changed.adjOut.get('a.js')],['c.js']);
  assert.deepEqual(changed.ranks,(await build(f.ws,f.files)).ranks);
  const index=path.join(f.cache,fs.readdirSync(f.cache)[0]);
  assert.ok(!fs.readFileSync(index,'utf8').includes('NEVER_STORE_BODY'));
  fs.writeFileSync(index,'broken');clearAstCache();assert.equal((await f.run()).stats.parsed,3);
  f.files.pop();assert.equal((await f.run()).stats.edges_reused,0);
});
test('Git dirty transitions are optional hints, not a source of authority',async t=>{
  const f=setup(t);
  const git=(...args)=>execFileSync('git',args,{cwd:f.ws,stdio:'ignore',env:{...process.env,GIT_CONFIG_GLOBAL:os.devNull,GIT_CONFIG_NOSYSTEM:'1'}});
  try {git('init','-q');}catch{return t.skip('Git unavailable');}
  const run=()=>f.run({gitHints:true});
  assert.equal((await run()).stats.git_changes,3);
  git('add','a.js','b.js','c.js');
  git('-c','user.name=local','-c','user.email=local@example.invalid','commit','-qm','fixture');
  const clean=await run();
  assert.equal(clean.stats.git_changes,0);
  assert.equal(clean.stats.edges_reused,3);
  assert.equal(clean.stats.ranks_reused,true);
  f.write('b.js','export function renamed(){}');
  const graph=await run();assert.equal(graph.stats.git_changes,1);assert.equal(graph.stats.edges_reused,2);
  assert.match(graph.formatRepoMap().text,/renamed/);
});
test('cache roots are disjoint, missing private stores work and pruning spares unrelated files',async t=>{
  const f=setup(t);
  for (const cacheDir of [path.dirname(f.ws),path.join(f.ws,'nested')]) {
    await f.run({cacheDir});
    assert.equal(fs.existsSync(path.join(cacheDir,'repo-cache')),false);
  }
  assert.equal(fs.existsSync(path.join(f.ws,'nested')),false);
  assert.equal(isPrivateStoragePath('/mnt/runtime/default'),false);
  assert.equal(isPrivateStoragePath('/storage/emulated/0'),false);
  assert.equal(isPrivateStoragePath('/mnt/c/private'),process.platform!=='android');
  fs.rmdirSync(f.cacheDir);
  await f.run();
  for (let i=0;i<22;i++) fs.writeFileSync(path.join(f.cache,String(i).padStart(64,'0')+'.json'),'{}');
  fs.writeFileSync(path.join(f.cache,'keep.json'),'other');
  await f.run({maxAnalyzeFiles:2});
  assert.equal(fs.readdirSync(f.cache).length,21);
  assert.equal(fs.readFileSync(path.join(f.cache,'keep.json'),'utf8'),'other');
});
test('a cache does not change the candidate order or budget, or trust a redirected store',async t=>{
  const f=setup(t);
  f.files.reverse();
  const full=await build(f.ws,f.files,{maxAnalyzeFiles:2});
  const cached=await f.run({maxAnalyzeFiles:2});
  assert.deepEqual(cached.formatRepoMap(),full.formatRepoMap());
  assert.deepEqual([...cached.analyses.keys()],['c.js','b.js']);
  fs.renameSync(f.cache,f.cache+'-old');
  fs.symlinkSync(f.ws,f.cache,process.platform==='win32'?'junction':'dir');
  clearAstCache();
  assert.equal((await f.run()).stats.disk_hits,0);
  assert.deepEqual(fs.readdirSync(f.ws).sort(),[...f.files].sort());
});

test('graph: seed attempts share the cap, even for failed or repeated seeds', async t => {
  const {ws, files} = setup(t);
  const all = ['missing.js', ...files];
  const seedFiles = ['outside.js', 'missing.js', 'b.js', 'b.js', 'a.js', 'c.js'];
  const g = await build(ws, all, {seedFiles, maxAnalyzeFiles:2});
  assert.deepEqual([...g.analyses.keys()], ['b.js']);
  assert.equal(g.coverage.indexed_seeds, 1);
  assert.equal((await build(ws, all, {seedFiles, maxAnalyzeFiles:0})).analyses.size, 0);
});

test('graph: resolved imports and actual reverse edges survive sibling and basename noise', async t => {
  const {ws, write} = setup(t);
  const files = [];
  function add(rel, code = '') {
    fs.mkdirSync(path.dirname(path.join(ws,rel)), {recursive:true});
    write(rel,code);
    files.push(rel);
  }
  for (let i=0; i<24; i++) {
    add(`src/item${i}.ts`);
    add(`other${i}/adapter.ts`);
  }
  const seed = 'src/receiver.ts';
  write('tsconfig.json', JSON.stringify({compilerOptions:{paths:{'@lib/*':['lib/*']}}}));
  add(seed, "import '../impl/adapter';\nimport '@lib/box';\nexport function consume() {}");
  add('impl/adapter.ts');
  add('lib/box/index.ts');
  add('use/start.ts', "import {consume} from '../src/receiver';\nconsume();");
  write('dropped.ts', "import './src/receiver';");
  const g = await build(ws, files, {seedFiles:[seed], maxAnalyzeFiles:4});
  assert.deepEqual([...g.adjOut.get(seed)].sort(), ['impl/adapter.ts','lib/box/index.ts']);
  assert.deepEqual([...g.adjIn.get(seed)], ['use/start.ts']);
  assert.equal(g.analyses.size, 4);
  assert.ok(g.ranks.get('use/start.ts') > 0);
});

test('graph: directory priority stops at twelve before input-order backfill', async t => {
  const {ws, write} = setup(t);
  fs.mkdirSync(path.join(ws,'src'));
  const peers = Array.from({length:18}, (_,i)=>`src/x${i}.js`);
  for (const rel of peers) write(rel,'');
  const g = await build(ws, ['b.js',...peers], {seedFiles:[peers.at(-1)],maxAnalyzeFiles:14});
  assert.ok(g.analyses.has('b.js'));
  assert.equal(g.analyses.size, 14);
});

test('graph: task-specific ranks damp hubs and only one-hop neighbors are returned', async t => {
  const {files, write, run} = setup(t);
  write('a.js', "import './b.js'; import './c.js';");
  files.push('entry.js');
  write('entry.js', "import './a.js';");
  for (let i=0; i<20; i++) {
    files.push(`child${i}.js`);
    write(files.at(-1), "import './b.js';");
  }
  const g = await run({seedFiles:['a.js']});
  assert.deepEqual(g.getNeighbors(['a.js','a.js']), ['c.js','entry.js','b.js']);
  assert.deepEqual(g.getNeighbors(['a.js'],0), []);
  assert.deepEqual(g.getNeighbors(['a.js'],1), ['c.js']);
  assert.ok(g.ranks.get('c.js') > g.ranks.get('entry.js'));
  assert.ok(g.ranks.get('entry.js') > g.ranks.get('b.js'));
  assert.ok(g.ranks.get('child0.js') > 0);
  const ranks = [...g.ranks.values()];
  assert.ok(ranks.every(n => Number.isFinite(n) && n >= 0));
  assert.ok(Math.abs(ranks.reduce((a,b)=>a+b,0) - 1) < 1e-10);
});

test('graph: changing a JS seed reuses edges, never stale personalization', async t => {
  const {ws, files, run} = setup(t);
  const first = await run({seedFiles:['a.js']});
  const options = {seedFiles:['c.js']};
  clearAstCache();
  const changed = await run(options);
  assert.equal(changed.stats.disk_hits, 3);
  assert.equal(changed.stats.edges_reused, 3);
  assert.equal(changed.stats.ranks_reused, false);
  assert.notDeepEqual(changed.ranks, first.ranks);
  assert.deepEqual(changed.ranks, (await build(ws,files,options)).ranks);
  clearAstCache();
  const warm = await run(options);
  assert.equal(warm.stats.ranks_reused, true);
  assert.deepEqual(warm.formatRepoMap(), changed.formatRepoMap());
});

test('graph: changing a JVM seed drops obsolete package-inferred edges', async t => {
  const {ws, write, cacheDir} = setup(t);
  write('Alpha.kt', 'package sample\nclass Alpha(val value: Beta)\n');
  write('Beta.kt', 'package sample\nclass Beta\n');
  const run = seedFiles => build(ws, ['Alpha.kt','Beta.kt'], {cacheDir,seedFiles});
  assert.ok((await run(['Alpha.kt'])).adjOut.get('Alpha.kt').has('Beta.kt'));
  clearAstCache();
  assert.equal((await run([])).adjOut.get('Alpha.kt').size, 0);
});

test('graph: TS output suffixes, script indexes and explicit directory imports share one resolver', async t => {
  const {ws, write, files} = setup(t);
  const deps = ['box/index.ts','esm.ts','lib.mts','jsx.tsx','pkg/index.ts','index.ts'];
  for (const dir of ['box','pkg']) fs.mkdirSync(path.join(ws,dir));
  for (const f of ['box.py','pkg.ts',...deps]) write(f,'');
  write('main.ts', "import './box'; import './esm.js'; import './lib.mjs'; import './jsx.jsx'; import './pkg/'; import './';");
  const graph = await build(ws,[...files,'box.py','pkg.ts',...deps,'main.ts'], {
    maxAnalyzeFiles:7, seedFiles:['./main.ts','main.ts'], allowReverseSearch:false,
  });
  assert.equal(graph.coverage.seeds,1);
  assert.deepEqual(graph.adjOut.get('main.ts'),new Set(deps));
});

test('graph: a later seed still gets a reverse lookup; spare slots can index a second hop', async t => {
  const {ws, files, write} = setup(t);
  const seeds = ['apple.js','orange.js','plum.js'];
  for (const f of seeds) write(f,Array.from({length:5},(_,i)=>`export function part${f[0]}${i}(){}`).join('\n'));
  fs.mkdirSync(path.join(ws,'service'));
  const caller = 'service/entry.js';
  write(caller,"import '../plum.js'; import './leaf.js';");
  write('service/leaf.js','');
  const rels = [...files,...seeds,caller,'service/leaf.js'];
  const opts = {maxAnalyzeFiles:5,seedFiles:seeds};
  const g = await build(ws,rels,opts);
  assert.deepEqual(g.getNeighbors(seeds),[caller]);
  assert.ok(g.analyses.has('service/leaf.js'));
  const closed = await build(ws,rels,{...opts,allowReverseSearch:false});
  assert.ok(!closed.analyses.has(caller));
});
