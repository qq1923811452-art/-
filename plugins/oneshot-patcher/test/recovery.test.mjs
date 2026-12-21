import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import {spawnSync} from 'node:child_process';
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
