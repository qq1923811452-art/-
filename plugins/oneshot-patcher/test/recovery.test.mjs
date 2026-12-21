import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import {spawnSync} from 'node:child_process';
import {createHash} from 'node:crypto';
import {withLocks} from '../server/lib/locks.mjs';
import {scanRecovery,rollbackPatch,applyPatchBatch} from '../server/lib/applier.mjs';

function setup(t){
  const root=fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(),'interrupted-')));
  t.after(()=>fs.rmSync(root,{recursive:true,force:true}));
  const workspace_root=path.join(root,'app'),plugin_data_dir=path.join(root,'data');
  fs.mkdirSync(workspace_root);
  const edits=['a.js','b.js'].map(file=>{
    fs.writeFileSync(path.join(workspace_root,file),'const x=1;\n');
    return {path:file,format:'search_replace',search:'const x=1;',replace:'const x=2;'};
  });
  return {workspace_root,plugin_data_dir,edits};
}

test('EXDEV on the second replace never copies over the target or leaves a false rollback receipt',async t=>{
  const args=setup(t);
  const dst=path.join(args.workspace_root,'b.js');
  const rename=fs.renameSync, copy=fs.copyFileSync;
  let attempts=0, copies=0;
  t.mock.method(fs,'renameSync',function(a,b){
    if (b===dst) {
      attempts++;
      throw Object.assign(new Error('injected EXDEV'),{code:'EXDEV'});
    }
    return rename(a,b);
  });
  t.mock.method(fs,'copyFileSync',function(a,b,...rest){
    if (b===dst) copies++;
    return copy(a,b,...rest);
  });
  await assert.rejects(applyPatchBatch({...args,atomic_all:true}),/injected EXDEV/);
  assert.equal(attempts,1);
  assert.equal(copies,0);
  assert.deepEqual(fs.readdirSync(args.workspace_root).sort(),['a.js','b.js']);
  for (const {path:rel} of args.edits) {
    assert.deepEqual(fs.readFileSync(path.join(args.workspace_root,rel)),Buffer.from('const x=1;\n'));
  }
  const dir=path.join(args.plugin_data_dir,'snapshots');
  const [id]=fs.readdirSync(dir).filter(name=>name.startsWith('bat_'));
  const m=JSON.parse(fs.readFileSync(path.join(dir,id,'manifest.json')));
  assert.equal(m.status,'ROLLED_BACK');
  assert.equal(m.rolled_back,true);
  assert.deepEqual(m.committed_files,['a.js']);
  assert.deepEqual(m.reverted_files,['a.js']);
  assert.deepEqual(scanRecovery(args.plugin_data_dir,args.workspace_root).pending,[]);
  assert.equal((await rollbackPatch({...args,batch_id:id,recovery:'inspect'})).status,'ALREADY_ROLLED_BACK');
});

test('busy rename rechecks the target before retry and preserves a concurrent save',async t=>{
  const args=setup(t), dst=path.join(args.workspace_root,'b.js');
  const rename=fs.renameSync;
  let attempts=0;
  t.mock.method(fs,'renameSync',function(a,b){
    if (b===dst && ++attempts===1) {
      fs.writeFileSync(dst,'manual save\n');
      throw Object.assign(new Error('busy'),{code:'EBUSY'});
    }
    return rename(a,b);
  });
  const result=await applyPatchBatch({...args,atomic_all:true});
  assert.equal(attempts,1);
  assert.equal(result.status,'STALE_CONFLICT');
  assert.deepEqual(result.reverted_files,['a.js']);
  assert.equal(fs.readFileSync(dst,'utf8'),'manual save\n');
  assert.equal(fs.readFileSync(path.join(args.workspace_root,'a.js'),'utf8'),'const x=1;\n');
});

test('only abandoned zero-byte locks get short grace; fresh, partial and live owners survive',async t=>{
  const {plugin_data_dir:pluginDataDir}=setup(t);
  const dir=path.join(pluginDataDir,'locks');
  fs.mkdirSync(dir,{recursive:true});
  const lock=path.join(dir,createHash('sha256').update('test').digest('hex').slice(0,32)+'.lock');
  const run=()=>withLocks(['test'],()=>true,{pluginDataDir,timeoutMs:80});
  const age=seconds=>{const d=new Date(Date.now()-seconds*1000);fs.utimesSync(lock,d,d);};
  fs.writeFileSync(lock,'');
  await assert.rejects(run(),/Timed out/);
  age(5);
  assert.equal(await run(),true);
  fs.writeFileSync(lock,'{"pid":');
  age(5);
  await assert.rejects(run(),/Timed out/);
  fs.writeFileSync(lock,JSON.stringify({pid:process.pid,token:'live'}));
  age(120);
  await assert.rejects(run(),/Timed out/);
  assert.equal(JSON.parse(fs.readFileSync(lock)).token,'live');
});

test('a resumed creator never runs or unlinks the winner after losing its lock name',async t=>{
  const {plugin_data_dir:pluginDataDir}=setup(t);
  const write=fs.writeFileSync;
  let ran=false, file;
  const open=fs.openSync;
  t.mock.method(fs,'openSync',function(p,...rest){
    const fd=open(p,...rest);
    if (!file && typeof p==='string' && p.endsWith('.lock')) {
      file=p;
      fs.unlinkSync(p);
      write(p,JSON.stringify({pid:process.pid,token:'winner'}));
    }
    return fd;
  });
  await assert.rejects(withLocks(['paused'],()=>{ ran=true; },{pluginDataDir}),/ownership changed/);
  assert.equal(ran,false);
  assert.equal(JSON.parse(fs.readFileSync(file)).token,'winner');
});
function crash(t,when){
  const args=setup(t);
  const code=`import fs from 'node:fs';import {applyPatchBatch} from './server/lib/applier.mjs';
    const rename=fs.renameSync;
    fs.renameSync=(a,b)=>{rename(a,b);if(${when})process.kill(process.pid,'SIGKILL')};
    console.log(await applyPatchBatch(${JSON.stringify(args)}));`;
  const android=process.platform==='android';
  const child=spawnSync(android?'/system/bin/linker64':process.execPath,[...(android?[process.execPath]:[]),'--input-type=module','-e',code],
    {cwd:path.resolve(import.meta.dirname,'..'),timeout:10000,encoding:'utf8'});
  assert.ok(child.signal==='SIGKILL' || (process.platform==='win32' && child.status!==0),child.stderr+child.stdout);
  const scan=()=>scanRecovery(args.plugin_data_dir,args.workspace_root);
  assert.equal(scan().pending.length,1);
  const invoke=recovery=>rollbackPatch({...args,batch_id:id,recovery});
  const id=scan().pending[0].batch_id;
  return {args,scan,invoke};
}
test('SIGKILL after first rename: inspect is read-only, recheck rejects manual changes, recovery is idempotent',async t=>{
  const {args,invoke,scan}=crash(t,"b.endsWith('a.js')");
  const file=path.join(args.workspace_root,'a.js');
  const read=()=>fs.readFileSync(file,'utf8');
  assert.equal(scan().pending[0].status,'COMMITTING');
  assert.equal((await invoke('inspect')).restore_count,1); assert.match(read(),/2/);
  fs.writeFileSync(file,'manual');
  const inspect=spawnSync(process.execPath,[path.resolve(import.meta.dirname,'../server/recover.mjs'),'inspect',
    args.workspace_root,args.plugin_data_dir,scan().pending[0].batch_id],{encoding:'utf8'});
  assert.equal(inspect.status,2,inspect.stderr);
  assert.deepEqual(JSON.parse(inspect.stdout).details,[{path:'a.js',category:'UNEXPECTED_STATE'}]);
  assert.ok(!inspect.stdout.includes(args.workspace_root) && !inspect.stdout.includes('manual'));
  assert.equal((await invoke('recover')).status,'MODIFIED_SINCE_BATCH');assert.equal(read(),'manual');
  fs.writeFileSync(file,'const x=2;\n');
  assert.equal((await invoke('recover')).status,'RESTORED');assert.equal(read(),'const x=1;\n');
  assert.equal((await invoke('recover')).status,'ALREADY_ROLLED_BACK');assert.deepEqual(scan().pending,[]);
});
test('SIGKILL before first commit: discard only an untouched PREPARED manifest',async t=>{
  const {invoke,scan}=crash(t,"b.endsWith('manifest.json')");
  assert.equal((await invoke('inspect')).status,'NO_WRITES');
  assert.equal((await invoke('recover')).status,'RESTORED');assert.deepEqual(scan().pending,[]);
});
test('recovery never rolls back a completed transaction, even with force',async t=>{
  const args=setup(t), result=await applyPatchBatch(args);
  assert.equal(result.status,'SUCCESS');
  assert.deepEqual(scanRecovery(args.plugin_data_dir,args.workspace_root).pending,[]);
  for(const force of [false,true]) await assert.rejects(rollbackPatch({...args,batch_id:result.batch_id,recovery:'recover',force}));
});
test('post-rename mode change and missing preimage hash both prevent recovery',async t=>{
  const {args,invoke,scan}=crash(t,"b.endsWith('a.js')");
  const file=path.join(args.workspace_root,'a.js');
  const mode=fs.statSync(file).mode & 0o777;
  if(process.platform!=='win32'){
    fs.chmodSync(file,mode ^ 0o100);
    assert.equal((await invoke('recover')).status,'MODIFIED_SINCE_BATCH');
    assert.equal(fs.statSync(file).mode & 0o777,mode ^ 0o100);
    fs.chmodSync(file,mode);
  }
  const manifest=path.join(args.plugin_data_dir,'snapshots',scan().pending[0].batch_id,'manifest.json');
  const info=JSON.parse(fs.readFileSync(manifest));
  delete info.files[0].before_sha256;
  fs.writeFileSync(manifest,JSON.stringify(info));
  await assert.rejects(invoke('recover'),/Incomplete interrupted/);
  assert.equal(fs.readFileSync(file,'utf8'),'const x=2;\n');
});
