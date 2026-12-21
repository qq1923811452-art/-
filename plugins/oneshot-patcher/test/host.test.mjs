import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import vm from 'node:vm';
import {Client} from '@modelcontextprotocol/sdk/client/index.js';
import {StdioClientTransport} from '@modelcontextprotocol/sdk/client/stdio.js';
import {applyPatchBatch} from '../server/lib/applier.mjs';
import {packContext} from '../server/lib/packer.mjs';
import {lineHash2} from '../server/lib/hashline.mjs';

function fixture(t) {
  const root = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(),'host-')));
  t.after(()=>fs.rmSync(root,{recursive:true,force:true}));
  const [a,b,data] = ['a','b','data'].map(p=>path.join(root,p));
  for (const ws of [a,b]) {
    fs.mkdirSync(ws);
    for (const n of ['a','b','c']) fs.writeFileSync(path.join(ws,`${n}.js`),`export const ${n}=0;\n`);
  }
  return {root,a,b,data};
}
async function connect(t, f, ui='disabled', policy='fixed') {
  const client = new Client({name:'editor-probe',version:'1'});
  const android = process.platform==='android';
  await client.connect(new StdioClientTransport({command:android?'/system/bin/linker64':process.execPath,
    args:[...(android?[process.execPath]:[]),path.join(import.meta.dirname,'../server/index.mjs')],
    env:{TMPDIR:os.tmpdir(),PLUGIN_DATA_DIR:f.data,ONESHOT_WORKSPACE_ROOT:f.a,
      ONESHOT_WORKSPACE_POLICY:policy,ONESHOT_UI_MODE:ui}}));
  t.after(()=>client.close());
  return client;
}
const pack = {mode:'pack',targets:['a.js'],auto_deps:false,skip_repo_map:true};
const call = (client,args,name='pack_context')=>client.callTool({name,arguments:args});

test('fixed editor: main skeletons stay read-only across actions, SHA overrides and deltas',async t=>{
  const f=fixture(t), client=await connect(t,f);
  const p=(await call(client,{...pack,skeletons:['b.js']})).structuredContent;
  assert.deepEqual(p.skeleton_files,['b.js']);
  const {bundle_id}=p;
  const {delta_id}=(await call(client,{mode:'append_delta',append_to_bundle_id:bundle_id,
    need_files:['b.js','c.js']})).structuredContent;
  assert.ok(delta_id);
  const edit=name=>({path:`${name}.js`,format:'search_replace',
    search:`export const ${name}=0;`,replace:`export const ${name}=1;`});
  const b=edit('b'), del={action:'delete',path:b.path};
  const overwrite={path:b.path,action:'create',overwrite:true,content:b.replace};
  const apply=async (edits,opts={})=>(await call(client,
    {bundle_id,atomic_all:true,edits,...opts},'apply_patch_batch')).structuredContent;
  const cases=[
    [[b],{dry_run:true}], [[b]], [[del]], [[overwrite]], [[del,overwrite]],
    [[{path:'./b.js',start_anchor:`1:${lineHash2(b.search)}`,replacement:b.replace}]],
    [[{...b,delta_id,expected_sha256:p.file_hashes[b.path]}],{bundle_id:undefined}],
    [[b],{delta_id}], [[edit('a'),b]],
  ];
  if (process.platform==='win32') cases.push([[{...b,path:'B.JS'}]]);
  for (const [edits,opts] of cases) {
    const r=await apply(edits,opts);
    assert.equal(r.status,'PARTIAL_FAIL');
    assert.deepEqual(r.applied_files,[]);
    assert.equal(r.batch_id,null);
    assert.equal(r.failed_hunks.length,1);
    const [failure]=r.failed_hunks;
    assert.match(failure.reason,/skeleton is read-only/);
    assert.equal(failure.file_discarded,true);
    assert.deepEqual(failure.affected_entry_indices,edits.flatMap((e,i)=>e.path==='a.js'?[]:[i]));
    assert.ok(!('local_window' in failure));
    for (const name of ['a','b']) assert.equal(fs.readFileSync(path.join(f.a,`${name}.js`),'utf8'),edit(name).search+'\n');
  }
  assert.equal((await apply([edit('c')],{dry_run:true,delta_id})).status,'DRY_RUN_OK');
  const fresh=(await call(client,{...pack,targets:['b.js']})).structuredContent;
  assert.equal((await apply([b],{bundle_id:fresh.bundle_id,dry_run:true})).status,'DRY_RUN_OK');
});

test('editor restrictions use decoded XML paths, not metadata lists or CDATA examples',async t=>{
  const f=fixture(t), name='a&b.js', opts={workspace_root:f.a,plugin_data_dir:f.data};
  fs.writeFileSync(path.join(f.a,name),'const n=1;\n');
  fs.writeFileSync(path.join(f.a,'a.js'),'// <file path="a.js" tier="skeleton">]]>\nexport const a=0;\n');
  const {bundle_id}=await packContext({...opts,...pack,skeletons:[name]});
  const file=path.join(f.data,'bundles',bundle_id+'.meta.json');
  const meta=JSON.parse(fs.readFileSync(file));
  meta.skeleton_files=['a.js'];
  fs.writeFileSync(file,JSON.stringify(meta));
  const r=await applyPatchBatch({...opts,bundle_id,dry_run:true,edits:[
    {action:'delete',path:'a.js'}, {action:'delete',path:name},
  ]});
  assert.equal(r.status,'PARTIAL_FAIL');
  assert.deepEqual(r.applied_files,['a.js']);
  assert.deepEqual(r.failed_hunks.map(h=>h.path),[name]);
});

test('write tools reject misspellings before touching the workspace',async t=>{
  const f=fixture(t), client=await connect(t,f,'enabled');
  const edit={path:'new.js',action:'create',content:'const n=1;'};
  const apply=args=>call(client,args,'apply_patch_batch');
  const file=path.join(f.a,edit.path);
  for (const params of [{dryRun:true},{atomicAll:true},{workspaceRoot:f.b},{workspace_root:'  '},
    {edits:[{...edit,expectedSha256:'wrong'}]},{edits:[{...edit,delete_file:true}]},
    {edits:[{...edit,hunks:[{endAnchor:'1:00'}]}]}]) {
    const r=await apply({edits:[edit],...params});
    assert.equal(fs.existsSync(file),false,`unexpected write: ${JSON.stringify(params)}`);
    assert.ok(r.isError);
  }
  assert.equal((await apply({edits:[edit],dry_run:true})).structuredContent.status,'DRY_RUN_OK');
  assert.equal(fs.existsSync(file),false);
  const {batch_id}= (await apply({edits:[edit]})).structuredContent;
  for (const tool of ['rollback_patch','app_rollback_batch']) {
    for (const extra of [{workspaceRoot:f.b},{workspace_root:f.b},{workspace_root:' '}]) {
      assert.ok((await call(client,{batch_id,...extra},tool)).isError);
      assert.ok(fs.existsSync(file));
    }
  }
});

test('dynamic rollback checks an explicit root; legacy create/delete flags are unambiguous',async t=>{
  const f=fixture(t), client=await connect(t,f,'disabled','dynamic');
  const apply=edit=>call(client,{workspace_root:f.a,edits:[{path:'new.js',...edit}]},'apply_patch_batch');
  const file=path.join(f.a,'new.js');
  const created=(await apply({create_file:true,content:'const a=1;'})).structuredContent;
  assert.equal(created.status,'SUCCESS');
  assert.ok((await apply({create_file:true,delete_file:true})).isError);
  assert.ok(fs.existsSync(file));
  const {status,batch_id}=(await apply({delete_file:true})).structuredContent;
  assert.equal(status,'SUCCESS');
  assert.ok((await call(client,{batch_id,workspace_root:f.b,force:true},'rollback_patch')).isError);
  assert.equal(fs.existsSync(file),false);
  assert.equal((await call(client,{batch_id,workspace_root:f.a},'rollback_patch')).structuredContent.status,'RESTORED');
  assert.equal(fs.readFileSync(file,'utf8'),'const a=1;');
  assert.equal((await call(client,{batch_id:created.batch_id},'rollback_patch')).structuredContent.status,'RESTORED');
  assert.equal(fs.existsSync(file),false);
});

test('fixed headless editor: exactly three tools; strict resume, ordered chain and implicit binding',async t=>{
  const f=fixture(t), client=await connect(t,f);
  assert.deepEqual((await client.listTools()).tools.map(r=>r.name).sort(),['apply_patch_batch','pack_context','rollback_patch']);
  assert.equal(client.getServerCapabilities().resources,undefined);
  const {bundle_id}= (await call(client,pack)).structuredContent;
  const resume={mode:'resume',bundle_id};
  for (const file of ['b.js','c.js']) assert.ok((await call(client,{mode:'append_delta',append_to_bundle_id:bundle_id,need_files:[file]})).structuredContent.delta_id);
  const {structuredContent:r}=await call(client,resume);
  assert.equal(r.integrity_status,'verified');assert.equal(r.deltas.length,2);
  for(const extra of [{typo_option:true},{plugin_data_dir:f.b},{targets:[]},{workspace_root:f.b}]) {
    assert.ok((await call(client,{...resume,...extra})).isError);
  }
  for(const req of [{...pack,workspace_root:f.b},{mode:'discover',workspace_root:f.b}]) assert.ok((await call(client,req)).isError);
  const args={workspace_root:f.b,plugin_data_dir:f.data};
  const foreign=await packContext({...args,...pack});
  assert.ok((await call(client,{mode:'append_delta',append_to_bundle_id:foreign.bundle_id,need_files:['c.js']})).isError);
  const edits=[{path:'new.js',action:'create',content:'const b=1;'}];
  assert.ok((await call(client,{bundle_id:foreign.bundle_id,edits},'apply_patch_batch')).isError);
  const batch=await applyPatchBatch({...args,edits});
  assert.equal(batch.status,'SUCCESS');
  assert.ok((await call(client,{batch_id:batch.batch_id,force:true},'rollback_patch')).isError);
  assert.ok(fs.existsSync(path.join(f.b,'new.js')));
});

test('fixed UI cannot select another project or follow a replaced physical root',async t=>{
  const f=fixture(t), client=await connect(t,f,'enabled');
  const ui=await pane();
  const open=await call(client,{},'open_packer_ui');
  assert.equal(open.structuredContent.workspace_policy,'fixed');
  ui.app.ontoolresult(open);
  assert.equal(ui.state.fixedWorkspace,true);
  assert.match(ui.root.innerHTML,/id="inp-root"[^>]*readonly/);
  for(const tool of ['open_packer_ui','app_list_history','app_scan_workspace','app_build_bundle']) {
    assert.ok((await call(client,{workspace_root:f.b,targets:['a.js']},tool)).isError);
  }
  assert.ok((await call(client,pack)).structuredContent.bundle_id);
  fs.renameSync(f.a,f.a+'-old'); fs.renameSync(f.b,f.a);
  assert.ok((await call(client,pack)).isError);
  assert.ok((await call(client,{edits:[{path:'new.js',action:'create',content:'bad'}]},'apply_patch_batch')).isError);
});

async function pane() {
  const src=fs.readFileSync(new URL('../ui/packer-client.mjs',import.meta.url),'utf8').replace(/^import[^;]+;/,'');
  const root={querySelector:()=>null,querySelectorAll:()=>[]};
  class App {async connect(){} getHostCapabilities(){return {}} getHostContext(){return {}}}
  const u=vm.runInNewContext(src+'\n;({state,app,attachPointerContext,sendOneShotPrompt,resetForWorkspaceSwitch})',
    {App,document:{getElementById:id=>id==='app'?root:null}});
  await new Promise(r=>setImmediate(r));
  return {...u,root};
}
test('dynamic editor refuses recorded physical roots redirected to another project',async t=>{
  const f=fixture(t), opts={workspace_root:f.a,plugin_data_dir:f.data};
  const {bundle_id}=await packContext({...opts,...pack});
  fs.renameSync(f.a,f.a+'-old');
  fs.symlinkSync(f.b,f.a,process.platform==='win32'?'junction':'dir');
  await assert.rejects(packContext({...opts,mode:'resume',bundle_id}),/redirected/);
  await assert.rejects(applyPatchBatch({...opts,bundle_id,edits:[{path:'new.js',action:'create',content:'test'}]}),/redirected/);
  assert.equal(fs.existsSync(path.join(f.b,'new.js')),false);
});
test('UI sends verified main and ordered deltas, never trusts stale history fields or falls back on corruption',async t=>{
  const f=fixture(t), client=await connect(t,f,'enabled'), u=await pane();
  const {bundle_id}= (await call(client,pack)).structuredContent;
  const delta=(await call(client,{mode:'append_delta',append_to_bundle_id:bundle_id,need_files:['b.js']})).structuredContent;
  u.state.workspaceRoot=f.a;
  const sent=[];
  u.app.sendMessage=u.app.updateModelContext=async r=>sent.push(r.content[0].text);
  u.app.callServerTool=r=>client.callTool(JSON.parse(JSON.stringify(r)));
  const old={bundle_id,bundle_path:'BOGUS'};
  await u.attachPointerContext(old); await u.sendOneShotPrompt(old);
  assert.equal(sent.length,2);
  for(const text of sent) {assert.ok(text.includes(delta.delta_id));assert.ok(!text.includes('BOGUS'));}
  fs.appendFileSync(path.join(f.data,'bundles',delta.delta_id+'.xml'),'tamper');
  await u.attachPointerContext(old); assert.equal(sent.length,2);
  assert.match(u.state.statusText,/Resume failed/);
});

test('UI drops late resume on superseding click, workspace switch, repack or changed goal',async()=>{
  const u=await pane(), sent=[];
  u.state.workspaceRoot='A';
  u.app.sendMessage=u.app.updateModelContext=async r=>sent.push(r.content[0].text);
  const reply=id=>({structuredContent:{mode:'resume',bundle_id:id,integrity_status:'verified',bundle:{path:'main'},deltas:[]}});
  const p=Promise.withResolvers();
  u.app.callServerTool=({arguments:a})=>a.bundle_id==='old'?p.promise:reply('new');
  const old=u.attachPointerContext({bundle_id:'old'});
  await u.attachPointerContext({bundle_id:'new'});p.resolve(reply('old'));await old;
  for (const change of [()=>u.state.packSeq++,()=>u.state.taskPrompt='changed',()=>u.resetForWorkspaceSwitch('B')]) {
    const pending=u.sendOneShotPrompt({bundle_id:'new'}); change(); await pending;
  }
  assert.equal(sent.length,1);assert.match(sent[0],/"new"/);
});
