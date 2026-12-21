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
