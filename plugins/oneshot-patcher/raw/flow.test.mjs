import test from 'node:test';
import assert from 'node:assert/strict';
import path from 'node:path';
import os from 'node:os';
import fs from 'node:fs';
import {spawnSync} from 'node:child_process';
import {bind} from './bind.mjs';
import {planWithTests} from './verify.mjs';
import {runFlow} from './flow.mjs';
import {runnerSkipReason} from './replica-runner.mjs';
import {mergeRepair} from './repair.mjs';
import {editorConfig} from './host-config.mjs';
import {packContext} from '../server/lib/packer.mjs';
import {applyReviewedBatch,rollbackPatch} from '../server/lib/applier.mjs';
import {preflight} from './raw.mjs';
import {lineHash2} from '../server/lib/hashline.mjs';
import {sha256Buffer as sha} from '../server/lib/paths.mjs';

async function setup(t){
  const root=fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(),'flow-')));
  t.after(()=>fs.rmSync(root,{recursive:true,force:true}));
  const workspace=path.join(root,'app'), file=path.join(workspace,'x.mjs');
  fs.mkdirSync(workspace);
  const base='export const x=1;';
  fs.writeFileSync(file,base+'\n');
  fs.writeFileSync(path.join(workspace,'x.test.mjs'),`import test from 'node:test';import assert from 'node:assert/strict';import {x} from './x.mjs';test('x',()=>assert.equal(x,2));`);
  const output=await bind(workspace,root,'x.mjs');
  const {source}=JSON.parse(fs.readFileSync(output.plan));
  const plan=await planWithTests(source,['x.test.mjs']);
  const reply=v=>Buffer.from(`@@BEGIN ${source.id}\n@@FILE x.mjs\n@@REPLACE 1:${lineHash2(base)}\nexport const x=${v};\n@@END\n@@DONE\n`);
  const opts={plugin_data_dir:source.data,workspace_root:workspace};
  const resume=()=>packContext({...opts,mode:'resume',bundle_id:source.id});
  return {file,base,plan,reply,resume,opts,source,workspace};
}

test('local plan CLI validates public hints and timeout before pinning',async t=>{
  const {source}=await setup(t);
  const run=(...args)=>spawnSync(process.execPath,[path.join(import.meta.dirname,'flow.mjs'),'plan',
    path.join(source.data,'plan.json'),'x.test.mjs',...args],{encoding:'utf8'});
  const r=run('--hint','expected result is two','--timeout','3500');
  assert.equal(r.status,0,r.stderr);
  const {file}=JSON.parse(r.stdout);
  const bytes=fs.readFileSync(file);
  assert.equal(path.basename(file),`tests-${sha(bytes)}.json`);
  const out=JSON.parse(bytes);
  assert.equal(out.timeoutMs,3500);
  assert.equal(out.tests[0].public_hint,'expected result is two');
  for (const args of [['--timeout','99'],['--hint','a\nb'],['--hint','a','--hint','b'],['--other']]) {
    assert.equal(run(...args).status,1);
  }
  assert.deepEqual(fs.readFileSync(file),bytes);
});

test('editor previews are fixed, headless by default, distinct from strict and never mutate profiles',async t=>{
  const {workspace,source}=await setup(t);
  const make=(host,...flags)=>editorConfig(host,workspace,source.data,...flags);
  assert.equal(make('stdio').env.ONESHOT_UI_MODE,'disabled');
  assert.equal(make('antigravity','--ui').mcpServers.oneshot_editor.env.ONESHOT_UI_MODE,'enabled');
  assert.equal(make('dsh')[0].config.env.ONESHOT_WORKSPACE_POLICY,'fixed');
  assert.match(make('codnexture'),/mcp_servers.oneshot_editor/);
  assert.throws(()=>editorConfig('stdio',workspace,workspace));
});
test('syntax repair delta is read-only, idempotent, integrity tracked; a file delta still invalidates raw',async t=>{
  const f=await setup(t);
  const bad=f.reply('');
  const [a,b]=await Promise.all([runFlow(f.plan,bad),runFlow(f.plan,bad)]);
  assert.equal(a.action,'REPAIR_SYNTAX');assert.ok(a.delta_id);assert.equal(a.delta_id,b.delta_id);
  const chain=await f.resume();assert.equal(chain.deltas.length,1);
  assert.equal(chain.integrity_status,'verified');assert.equal(chain.deltas[0].repair_ticket,a.ticket_id);
  const fix=Buffer.from(`@@REPAIR ${a.ticket_id}\n@@FIX 0:0\nexport const x=2;\n@@END\n@@DONE\n`);
  const repaired=await mergeRepair(f.plan,bad,a.ticket_id,fix);
  assert.equal(repaired.action,'REVIEW');assert.equal(repaired.reply_sha256,sha(f.reply(2)));
  await assert.rejects(runFlow(f.plan,f.reply(2),{apply:true}));
  await assert.rejects(runFlow(f.plan,f.reply(2),{apply:true,reviewed:sha(bad)}));
  await packContext({...f.opts,mode:'append_delta',append_to_bundle_id:f.source.id,need_files:['x.mjs']});
  assert.equal((await runFlow(f.plan,f.reply(2))).action,'REPACK');
  assert.equal(fs.readFileSync(f.file,'utf8'),f.base+'\n');
  const meta=path.join(f.source.data,'bundles',f.source.id+'.meta.json');
  const original=fs.readFileSync(meta), changed=JSON.parse(original);
  changed.deltas[0].repair_sha256='0'.repeat(64);
  fs.writeFileSync(meta,JSON.stringify(changed));
  await assert.rejects(f.resume(),/Invalid read-only repair/);
  fs.writeFileSync(meta,original);
  fs.appendFileSync(chain.deltas[0].path,'tamper');await assert.rejects(f.resume());
});
test('test failure -> native delta -> revised approval -> pass -> explicit local apply and rollback',{
  skip:runnerSkipReason},async t=>{
  const f=await setup(t);
  const run=n=>runFlow(f.plan,f.reply(n),{apply:true,reviewed:sha(f.reply(n))});
  const bad=await run(3);assert.equal(bad.action,'REPAIR_TEST');assert.ok(bad.delta_id);
  assert.equal(fs.readFileSync(f.file,'utf8'),f.base+'\n');
  const good=await run(2);assert.equal(good.action,'APPLIED');assert.equal(good.receipt.status,'PASS');
  assert.equal(fs.readFileSync(f.file,'utf8'),'export const x=2;\n');
  assert.equal((await rollbackPatch({...f.opts,batch_id:good.batch_id})).status,'RESTORED');
  assert.equal(fs.readFileSync(f.file,'utf8'),f.base+'\n');
});
test('commit gate rejects stale pins, changed fixtures and a file delta appended after preflight',async t=>{
  const f=await setup(t);
  const request={...await preflight(f.source,f.reply(2)),...f.opts};
  await assert.rejects(applyReviewedBatch(request,'0'.repeat(64),()=>{}),/Reviewed inputs/);
  await assert.rejects(applyReviewedBatch(request,f.source.pin,()=>{throw new Error('fixture drift');}),/fixture drift/);
  await packContext({...f.opts,mode:'append_delta',append_to_bundle_id:f.source.id,need_files:['x.mjs']});
  await assert.rejects(applyReviewedBatch(request,f.source.pin,()=>{}),/Reviewed inputs/);
  assert.equal(fs.readFileSync(f.file,'utf8'),f.base+'\n');
});
