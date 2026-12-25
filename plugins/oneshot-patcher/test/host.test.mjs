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

function a3Workspace(t) {
  const f=fixture(t);
  fs.mkdirSync(path.join(f.a,'tests'));
  for (const [rel,lines] of Object.entries({
    'Api.kt':['package demo','fun step(n: Int) = n + 1','fun spare() = 0'],
    'tests/ApiTest.kt':['package demo','import org.junit.Test','import org.junit.Assert.assertEquals',
      'class ApiTest {','  @Test fun retry() = assertEquals(2, step(1))','}'],
    'Types.kt':['package demo','data class Receipt(val code: Int)'],
    'notes.txt':['ignored','keep me','ignored'],
  })) fs.writeFileSync(path.join(f.a,rel),lines.join('\n')+'\n');
  const options={slices:{'Api.kt':[[2,2]]},reference_slices:{'notes.txt':[[2,2]]},
    test_hint:'retry',mentioned_refs:['Types.kt:Receipt']};
  const args={targets:['Api.kt'],auto_deps:false,token_budget:12000,format:'selective_hashline',
    include_test_contracts:true,include_contracts:true,include_navigation:true,...options};
  return {f,options,args};
}

function a3Bundle(p) {
  assert.ok(p?.bundle_id,p?.error);
  assert.deepEqual(p.target_files,['Api.kt']);
  assert.equal(p.test_contract_stats.cases,1);
  assert.equal(p.contract_stats.mentions,1);
  assert.equal(p.token_advisory.hashline_rows,1);
  const text=fs.readFileSync(p.bundle_path,'utf8').replace(p.bundle_id,'');
  assert.match(text,/<coverage readonly="true">/);
  assert.match(text,/owner L2 fun step\(n: Int\)/);
  const files=[...text.matchAll(/<file path="([^"]+)" tier="(\w+)" [^>]*ranges="([\d,-]+)"/g)];
  assert.deepEqual(Object.fromEntries(files.map(([,rel,tier,ranges])=>[rel,[tier,ranges]])),{
    'Api.kt':['editable','2-2'],'notes.txt':['skeleton','2-2'],
    'tests/ApiTest.kt':['skeleton','5-5'],'Types.kt':['skeleton','2-2'],
  });
  return text;
}

test('A3: app-only, model and direct pack agree; references and both contracts reject edits',async t=>{
  const {f,args}=a3Workspace(t), client=await connect(t,f,'enabled');
  const tool=(await client.listTools()).tools.find(r=>r.name==='app_build_bundle');
  assert.deepEqual(tool._meta.ui.visibility,['app']);
  for (const key of Object.keys(args)) assert.ok(Object.hasOwn(tool.inputSchema.properties,key),key);
  for (const key of ['slices','reference_slices']) {
    const schema=tool.inputSchema.properties[key];
    assert.equal(schema.type,'object');
    assert.doesNotMatch(JSON.stringify(schema),/"prefixItems"|"items":\[/);
  }
  const p=(await call(client,args,tool.name)).structuredContent;
  const model=(await call(client,{mode:'pack',...args})).structuredContent;
  const direct=await packContext({workspace_root:f.a,plugin_data_dir:f.data,...args});
  for (const other of [model,direct]) {
    assert.equal(a3Bundle(p),a3Bundle(other));
    assert.deepEqual(p.token_advisory,other.token_advisory);
  }
  for (const rel of ['notes.txt','tests/ApiTest.kt','Types.kt']) {
    const r=await call(client,{bundle_id:p.bundle_id,dry_run:true,edits:[{path:rel,action:'delete'}]},'apply_patch_batch');
    assert.equal(r.structuredContent.status,'PARTIAL_FAIL');
    assert.match(r.structuredContent.failed_hunks[0].reason,/skeleton is read-only/);
  }
});

test('A3: strict app inputs cannot silently revert to whole files or change the fixed workspace',async t=>{
  const {f,args}=a3Workspace(t), client=await connect(t,f,'enabled');
  const base={targets:args.targets,auto_deps:false};
  const build=extra=>call(client,{...base,...extra},'app_build_bundle');
  const bad=[{workspace_root:f.b},{plugin_data_dir:f.b},{mode:'pack'},{skip_repo_map:true},
    {test_hint:'retry'},{mentioned_refs:args.mentioned_refs},{include_navigation:1},
    {include_contracts:'true'},{include_test_contracts:'false'},{include_test_contracts:true,test_hint:9},
    {reference_slices:args.slices},{reference_slices:args.reference_slices,skeletons:['notes.txt']},
    {reference_slices:{'notes.txt':[[1,0]]}},{reference_slices:{'notes.txt':Array(129).fill([1,1])}},
    {slices:{}},{slices:{'a.js':[[1,1]]}},{slices:{'./Api.kt':[[1,1]]}},
    ...[[],[[1]],[[1,2,3]],[[1,'2']],[[0,1]],[[1,1.5]],[[2,1]],[[1,2**53]],[[99,100]]].map(r=>({slices:{'Api.kt':r}}))];
  for (const key of ['__proto__','prototype','constructor']) {
    bad.push({slices:{...args.slices,[key]:[[1,1]]}},{reference_slices:{...args.reference_slices,[key]:[[1,1]]}});
  }
  for (const extra of bad) {
    const result=await build(extra).catch(err=>{
      if (err.code===-32602) return {isError:true};
      throw err;
    });
    assert.ok(result.isError,JSON.stringify(extra));
  }
  const clipped=(await build({slices:{'Api.kt':[[2,99]]}})).structuredContent;
  assert.equal(clipped.token_advisory.hashline_rows,2);
  const safe=(await build({slices:{'Api.kt':[[3,Number.MAX_SAFE_INTEGER]]}})).structuredContent;
  assert.equal(safe.token_advisory.hashline_rows,1);
  const legacy=(await call(client,{...base,slices:{'Api.kt':[[0,1]]}})).structuredContent;
  assert.equal(legacy.token_advisory.hashline_rows,1);
  const plain=(await build({})).structuredContent;
  const off=(await build({include_navigation:false,include_contracts:false,include_test_contracts:false})).structuredContent;
  assert.equal(plain.token_count,off.token_count);
  assert.equal(plain.token_advisory.hashline_rows,3);
  for (const r of [plain,off]) assert.doesNotMatch(fs.readFileSync(r.bundle_path,'utf8'),/<coverage |<outline /);
});

// Recreate controls on each render, so events exercise actual DOM bindings.
async function a3Pane() {
  const src=fs.readFileSync(new URL('../ui/packer-client.mjs',import.meta.url),'utf8').replace(/^import[^;]+;/,'');
  const controls=new Map(), get=id=>controls.get(id);
  const entities={'&amp;':'&','&lt;':'<','&gt;':'>','&quot;':'"','&#39;':"'"};
  let tiers=[];
  const root={querySelector:()=>null,querySelectorAll:selector=>selector==='.tbtn'?tiers:[],
    set innerHTML(html) {
      this.html=html;
      for (const control of controls.values()) control.isConnected=false;
      controls.clear();
      for (const [,id] of html.matchAll(/ id="([^"]+)"/g)) controls.set(id,{isConnected:true});
      tiers=[];
      for (const [tag] of html.matchAll(/<button\b[^>]*>/g)) {
        const path=tag.match(/\bdata-path="([^"]+)"/)?.[1], tier=tag.match(/\bdata-tier="(\d)"/)?.[1];
        if (path && tier) tiers.push({dataset:{path:path.replace(/&(?:amp|lt|gt|quot|#39);/g,s=>entities[s]),tier}});
      }
    }};
  class App {
    async connect() {}
    getHostCapabilities() { return {updateModelContext:{},message:{}}; }
    getHostContext() { return {}; }
  }
  const u=vm.runInNewContext(src+'\n;({state,app,parse:JSON.parse})',{App,document:{getElementById:id=>id==='app'?root:get(id)}});
  await new Promise(r=>setImmediate(r));
  const change=(id,value)=>{
    const control=get(id);
    if (typeof value==='boolean') control.checked=value;
    else control.value=value;
    return (control.oninput || control.onchange)();
  };
  const select=rel=>tiers.find(b=>b.dataset.path===rel && b.dataset.tier==='1').onclick();
  // Compare unmodified requests with expected objects from the same realm.
  const expected=value=>u.parse(JSON.stringify(value));
  return {...u,get,root,change,select,expected,click:id=>get(id).onclick()};
}

test('A3: sidebar selections reach real stdio; verified resume contains no build parameters',async t=>{
  const {f,options,args}=a3Workspace(t), client=await connect(t,f,'enabled');
  const {app,root,get,state,change,select,click,expected}=await a3Pane(), requests=[], sent=[];
  app.callServerTool=req=>{
    requests.push(req);
    return client.callTool(req);
  };
  app.updateModelContext=app.sendMessage=async r=>sent.push(r.content[0].text);
  app.ontoolresult(await call(client,{},'open_packer_ui'));
  assert.match(root.html,/id="inp-query"[^>]*Hybrid search/);
  assert.doesNotMatch(root.html,/id="inp-query"[^>]*ripgrep/i);
  select('Api.kt');
  change('chk-autodeps',false);
  change('sel-format',args.format);
  for (const key of ['tests','contracts','navigation']) change('chk-'+key,true);
  get('advanced').open=true; get('advanced').ontoggle();
  change('inp-evidence',JSON.stringify(options));
  change('inp-budget',String(args.token_budget));
  await click('btn-scan');
  assert.match(root.html,/id="advanced" open/);
  assert.match(root.html,/&quot;retry&quot;/);
  await click('btn-pack');
  const built=requests.filter(r=>r.name==='app_build_bundle');
  assert.equal(built.length,1);
  assert.deepEqual(built[0].arguments,expected({workspace_root:f.a,skeletons:[],...args}));
  const p=state.lastBundle;
  a3Bundle(p);
  assert.ok(root.html.includes(`~${p.token_count.toLocaleString()} tok`));
  assert.ok(root.html.includes(`Advisory ~${p.token_advisory.estimated_tokens.toLocaleString()} tok (1 Hashline rows)`));
  await click('btn-attach'); await click('btn-launch');
  assert.equal(sent.length,2);
  for (const r of requests.slice(-2)) assert.deepEqual(r,expected({name:'pack_context',arguments:{
    mode:'resume',bundle_id:p.bundle_id,workspace_root:f.a}}));
  for (const s of sent) assert.doesNotMatch(s,/test_hint|retry|mentioned_refs|reference_slices|assertEquals/);
});

test('A3: sidebar slices just one of two selected targets over stdio',async t=>{
  const {f}=a3Workspace(t), rel='A&B.kt';
  fs.renameSync(path.join(f.a,'Api.kt'),path.join(f.a,rel));
  const client=await connect(t,f,'enabled');
  const {app,root,state,change,select,click}=await a3Pane();
  app.callServerTool=req=>client.callTool(req);
  app.ontoolresult(await call(client,{},'open_packer_ui'));
  select(rel); select('Types.kt');
  change('chk-autodeps',false); change('sel-format','selective_hashline');
  change('inp-evidence',JSON.stringify({slices:{[rel]:[[2,2]]}}));
  await click('btn-pack');
  const p=state.lastBundle;
  assert.ok(p,state.statusText);
  assert.deepEqual(p.target_files,[rel,'Types.kt']);
  assert.equal(p.token_advisory.hashline_rows,3);
  assert.match(root.html,/A&amp;B\.kt: 1\/3 lines \(sliced\)/);
  assert.match(root.html,/Types\.kt: 2\/2 lines \(whole\)/);
  const xml=fs.readFileSync(p.bundle_path,'utf8');
  assert.match(xml,/<file path="A&amp;B.kt" tier="editable" [^>]*ranges="2-2"/);
  const full=xml.match(/<file path="Types\.kt" tier="editable" [^>]*>[\s\S]*?<\/file>/)?.[0];
  assert.doesNotMatch(full,/ranges=/);
  assert.match(full,/1:\w\w\|package demo[\s\S]*2:\w\w\|data class Receipt/);
});

test('A3: invalid advanced inputs stop locally, clear restores defaults and old replies still render',async()=>{
  const {app,root,state,change,select,click}=await a3Pane(), requests=[];
  app.ontoolresult({structuredContent:{workspace_root:'one',candidates:[{path:'lib.js'}]}});
  select('lib.js');
  let info;
  app.callServerTool=async req=>{
    if (req.name!=='app_build_bundle') return {structuredContent:{}};
    requests.push(req.arguments);
    return {structuredContent:{bundle_id:'previous',token_count:17,token_advisory:info}};
  };
  for (const json of ['{','[]','{"mode":"discover"}','{"targets":[]}','{"__proto__":{}}',
    '{"slices":{}}','{"slices":{"lib.js":[]}}','{"slices":{"lib.js":[[2,1]]}}',
    '{"slices":{"other.js":[[1,2]]}}','{"test_hint":"</textarea><em>bad</em>"}',
    '{"reference_slices":{"lib.js":[[1,2]]}}','{"mentioned_refs":["lib.js:go"]}']) {
    change('inp-evidence',json);
    await click('btn-pack');
    assert.match(root.html,/Pack error:/);
    assert.doesNotMatch(root.html,/<em>bad/);
  }
  change('chk-contracts',true); change('chk-tests',true); change('chk-navigation',true);
  const fileMap=Object.fromEntries(Array.from({length:33},(_,i)=>[i+'.txt',[[1,1]]]));
  for (const opts of [
    {reference_slices:fileMap}, {reference_slices:{'r.txt':Array(128).fill([1,1]),'s.txt':[[1,1]]}},
    {reference_slices:{['a'.repeat(513)]:[[1,1]]}}, {reference_slices:{'bad\ud800':[[1,1]]}},
    {slices:{'lib.js':[[1,2**53]]}}, {test_hint:'bad\ud800'}, {mentioned_refs:['a'.repeat(638)+'.js:x']},
  ]) {
    change('inp-evidence',JSON.stringify(opts));
    await click('btn-pack');
    assert.match(root.html,/Pack error:/);
  }
  assert.equal(requests.length,0);
  await click('btn-clear'); select('lib.js'); await click('btn-pack');
  assert.equal(requests.length,1);
  assert.deepEqual(Object.keys(requests[0]).sort(),['auto_deps','format','skeletons','targets','token_budget','workspace_root']);
  assert.match(root.html,/~17 tok/);
  assert.doesNotMatch(root.html,/Advisory ~/);
  for (const over_budget of [true,false]) for (const over_soft_limit of [true,false]) {
    info={hashline_rows:2,estimated_tokens:21,over_budget,over_soft_limit};
    await click('btn-pack');
    assert.match(root.html,/Advisory ~21 tok/);
    assert.equal(root.html.includes('Over budget'),over_budget);
    assert.equal(root.html.includes('Over soft limit'),over_soft_limit);
  }
  const valid=info;
  for (const bad of [{hashline_rows:-1},{estimated_tokens:-1},{over_budget:'false'},{over_soft_limit:undefined}]) {
    info={...valid,...bad};
    await click('btn-pack');
    assert.match(root.html,/~17 tok/);
    assert.doesNotMatch(root.html,/Advisory ~|Over budget|Over soft limit/);
  }
  assert.equal(state.busy,false);
});

test('A3: invalid JSON does not invalidate a verified pointer; a real repack does',async()=>{
  const {app,root,state,change,select,click}=await a3Pane();
  app.ontoolresult({structuredContent:{workspace_root:'one',candidates:[{path:'lib.js'}]}});
  select('lib.js');
  const sent=[];
  let resume,builds=0;
  app.updateModelContext=async req=>sent.push(req);
  app.callServerTool=async req=>{
    if (req.name==='pack_context') return resume.promise;
    if (req.name==='app_list_history') return {structuredContent:{}};
    assert.equal(req.name,'app_build_bundle');
    if (++builds===3) return {isError:true,content:[{type:'text',text:'Schema rejected <tag>'}]};
    return {structuredContent:{bundle_id:'id'+builds,token_count:5}};
  };
  await click('btn-pack');
  for (const invalid of [true,false]) {
    resume=Promise.withResolvers();
    const seq=state.packSeq, pending=click('btn-attach');
    change('inp-evidence',invalid?'{':'');
    await click('btn-pack');
    assert.equal(state.packSeq,invalid?seq:seq+1);
    if (invalid) assert.match(root.html,/Pack error: Invalid JSON/);
    resume.resolve({structuredContent:{mode:'resume',bundle_id:'id1',integrity_status:'verified',
      bundle:{path:'main.xml'},deltas:[]}});
    await pending;
    assert.equal(sent.length,1);
  }
  assert.equal(builds,2);
  await click('btn-pack');
  assert.match(root.html,/Pack error: Schema rejected &lt;tag&gt;/);
  assert.equal(state.lastBundle.bundle_id,'id2');
});

test('A3: echoed root resolution keeps incoming history without restoring old selections or late replies',async()=>{
  const {app,state,change,select,click}=await a3Pane();
  const candidates=[{path:'lib.js'}];
  app.ontoolresult({structuredContent:{workspace_root:'alias',candidates}});
  select('lib.js'); change('chk-tests',true); change('inp-evidence','{"test_hint":"old"}');
  const pending=Promise.withResolvers();
  app.callServerTool=()=>pending.promise;
  const old=click('btn-pack');
  app.ontoolinput({arguments:{workspace_root:'alias'}});
  const received={workspace_root:'canonical',requested_workspace_root:'alias',candidates,
    recent_bundles:[{bundle_id:'incoming'}],recent_batches:[{batch_id:'batch'}]};
  app.ontoolresult({structuredContent:received});
  pending.resolve({structuredContent:{bundle_id:'old'}}); await old;
  assert.equal(state.activeWorkspaceKey,'canonical');
  assert.equal(state.appliedHistorySeq,state.historySeq);
  assert.equal(state.recentBundles[0]?.bundle_id,'incoming');
  assert.equal(state.recentBatches[0]?.batch_id,'batch');
  assert.equal(state.tier1.size,0); assert.equal(state.lastBundle,null);
  assert.equal(state.evidence.json,''); assert.equal(state.evidence.tests,false);
  app.ontoolinput({arguments:{workspace_root:'canonical'}});
  select('lib.js');
  app.callServerTool=async req=>({structuredContent:req.name==='app_list_history'?
    {recent_bundles:[{bundle_id:'newer'}]}:{bundle_id:'newer'}});
  await click('btn-pack');
  app.ontoolresult({structuredContent:{...received,requested_workspace_root:'canonical'}});
  assert.equal(state.recentBundles[0]?.bundle_id,'newer');
  assert.equal(state.tier1.size,1);
});

test('A3: a history refresh for the requested root cannot suppress the resolved root snapshot',async()=>{
  const history=id=>({recent_bundles:[{bundle_id:id}],recent_batches:[{batch_id:id}]});
  for (const late of [false,true]) {
    const {app,state,select,click}=await a3Pane();
    app.ontoolresult({structuredContent:{workspace_root:'alias',candidates:[{path:'a.js'}]}});
    select('a.js');
    app.ontoolinput({arguments:{workspace_root:'alias'}});
    const pending=Promise.withResolvers();
    app.callServerTool=req=>req.name==='app_list_history'?pending.promise:{structuredContent:{bundle_id:'old'}};
    const packing=click('btn-pack');
    await new Promise(r=>setImmediate(r));
    assert.ok(state.historySeq>state.pendingHostInput.historySeq);
    const finish=async()=>{ pending.resolve({structuredContent:history('refresh')}); await packing; };
    if (!late) {
      await finish();
      assert.equal(state.recentBundles[0]?.bundle_id,'refresh');
    }
    const host=requested_workspace_root=>({structuredContent:{requested_workspace_root,
      workspace_root:'resolved',...history('incoming')}});
    app.ontoolresult(host('stale'));
    assert.equal(state.workspaceRoot,'alias');
    app.ontoolresult(host('alias'));
    if (late) await finish();
    assert.equal(state.workspaceRoot,'resolved');
    assert.equal(state.recentBundles[0]?.bundle_id,'incoming');
    assert.equal(state.recentBatches[0]?.batch_id,'incoming');
    assert.equal(state.appliedHistorySeq,state.historySeq);
    assert.equal(state.lastBundle,null);
    assert.equal(state.busy,false);
  }
});

test('A3: scan failures end the busy state and clear only the superseded notice',async()=>{
  const {app,root,state,select,change,click}=await a3Pane();
  const ok={structuredContent:{workspace_root:'root',candidates:[{path:'a.js'}],search_stats:{low_confidence:true}}};
  app.ontoolresult(ok);
  select('a.js'); change('chk-navigation',true);
  for (const [failure,reason] of [
    [{isError:true,content:[{type:'text',text:'Invalid params <tag>'}]},'Invalid params &lt;tag&gt;'],
    [{structuredContent:{error:'bad glob'}},'bad glob'],
    [new Error('offline'),'offline'],[{},'Invalid scan response.'],
  ]) {
    app.callServerTool=()=>ok;
    await click('btn-scan');
    assert.match(root.html,/Low confidence/);
    app.callServerTool=()=>{ if (failure instanceof Error) throw failure; return failure; };
    await click('btn-scan');
    assert.ok(root.html.includes('Scan error: '+reason));
    assert.doesNotMatch(root.html,/Low confidence|Scanning workspace|<tag>/);
    assert.equal(state.busy,false);
    assert.ok(state.tier1.has('a.js') && state.evidence.navigation);
  }
  const slow=Promise.withResolvers();
  app.callServerTool=()=>slow.promise;
  const stale=click('btn-scan');
  app.ontoolinput({arguments:{workspace_root:'root'}});
  app.ontoolresult(ok);
  slow.reject(new Error('old')); await stale;
  assert.match(root.html,/Low confidence/);
  assert.doesNotMatch(root.html,/Scan error:/);
});

test('A3: discovery notes persist across status changes, not across new results',async()=>{
  const {app,root,select,click,change}=await a3Pane();
  const candidates=[{path:'lib.js'}];
  app.ontoolresult({structuredContent:{workspace_root:'root',candidates}});
  select('lib.js'); change('inp-evidence','{');
  let search_stats;
  app.callServerTool=async()=>({structuredContent:{workspace_root:'root',candidates,search_stats}});
  for (const key of ['list_truncated','search_truncated','result_truncated','truncated','low_confidence']) {
    search_stats={[key]:true};
    await click('btn-scan');
    await click('btn-pack');
    assert.match(root.html,/Pack error:/);
    assert.match(root.html,key==='low_confidence'?/Low confidence/:/Truncated/);
  }
  search_stats=undefined;
  await click('btn-scan');
  assert.doesNotMatch(root.html,/Low confidence|Truncated/);
});

test('A3: scan notices, default or resolved workspace changes and stale results',async()=>{
  const {app,root,state,change,select,click}=await a3Pane();
  const ready=workspace_root=>({structuredContent:{workspace_root,candidates:[{path:'lib.js'}],
    search_stats:{low_confidence:true,result_truncated:true}}});
  app.ontoolresult(ready('one'));
  const configure=()=>{ select('lib.js'); change('chk-tests',true); change('inp-evidence','{"test_hint":"old"}'); };
  const cleared=()=>{
    assert.equal(state.tier1.size,0); assert.equal(state.evidence.tests,false);
    assert.equal(state.evidence.json,''); assert.equal(state.lastBundle,null);
  };
  configure();
  const packPending=Promise.withResolvers();
  app.callServerTool=r=>r.name==='app_scan_workspace'?ready('two'):packPending.promise;
  const late=click('btn-pack');
  await click('btn-scan');
  packPending.resolve({structuredContent:{bundle_id:'stale',token_count:12}});
  await late;
  assert.equal(state.workspaceRoot,'two'); cleared();
  assert.match(root.html,/Low confidence \/ Truncated/);
  configure();
  const scanPending=Promise.withResolvers();
  app.callServerTool=()=>scanPending.promise;
  const scan=click('btn-scan');
  change('inp-root','three');
  scanPending.resolve(ready('two'));
  await scan;
  assert.equal(state.workspaceRoot,'three'); cleared();
  app.ontoolinput({arguments:{workspace_root:'three'}}); app.ontoolresult(ready('three'));
  configure();
  app.ontoolinput({arguments:{}});
  cleared();
  assert.equal(state.busy,false);
});

test('48B: editor and sidebar agree on auto pack; initial search supplies low-confidence stats', async t => {
  const {f} = a3Workspace(t);
  const client = await connect(t,f,'enabled');
  for (const tool of (await client.listTools()).tools) {
    const auto = ['pack_context','app_build_bundle'].includes(tool.name);
    assert.equal(!!tool.inputSchema.properties?.strategy,auto);
    assert.equal(!!tool.inputSchema.properties?.task,auto);
  }
  const {app,root,state,change,select,click,expected} = await a3Pane();
  const requests = [];
  app.callServerTool = req => { requests.push(req); return client.callTool(req); };
  app.ontoolresult(await call(client,{query:'zzNothingToSee8819'},'open_packer_ui'));
  assert.match(root.html,/Low confidence/);
  change('inp-query','step');
  await click('btn-scan');
  select('Api.kt');
  change('chk-auto',true);
  assert.doesNotMatch(root.html,/id="chk-autodeps"/);
  const task = 'fix a bug in sorting';
  change('inp-goal',task);
  change('inp-symbol','step');
  await click('btn-pack');
  const built = requests.find(r=>r.name==='app_build_bundle');
  assert.deepEqual(built.arguments,expected({workspace_root:f.a,targets:['Api.kt:step'],skeletons:[],
    strategy:'auto',task,token_budget:35000,format:'auto'}));
  const p = state.lastBundle;
  assert.ok(p,state.statusText);
  assert.equal(p.test_contract_stats.cases,1);
  assert.match(root.html,/Auto: bug.*1 sliced.*1 test cases/);
  assert.match(root.html,/Api\.kt: 1\/3 lines \(sliced\)/);
  const args = {mode:'pack',targets:['Api.kt:step'],strategy:'auto',task};
  const model = (await call(client,args)).structuredContent;
  const direct = await packContext({...args,workspace_root:f.a,plugin_data_dir:f.data});
  const normalized = r => fs.readFileSync(r.bundle_path,'utf8').replace(r.bundle_id,'ID');
  for (const r of [model,direct]) {
    assert.deepEqual(r.selection_plan,p.selection_plan);
    assert.deepEqual(r.target_stats,p.target_stats);
    assert.equal(normalized(r),normalized(p));
  }
  app.updateModelContext = async msg => assert.doesNotMatch(msg.content[0].text,/sorting|selection_plan/);
  await click('btn-attach');
  assert.deepEqual(requests.at(-1).arguments,expected({workspace_root:f.a,mode:'resume',bundle_id:p.bundle_id}));
});

test('48B: sidebar guards stale scope, forwards explicit evidence and forgets hints on clear or switch', async () => {
  const {app,root,state,change,select,click,expected} = await a3Pane();
  const requests = [];
  app.callServerTool = async r => { requests.push(r); return {isError:true}; };
  app.ontoolresult({structuredContent:{workspace_root:'one',candidates:[{path:'A.kt'},{path:'B.kt'}]}});
  select('A.kt');
  change('chk-auto',true);
  change('inp-goal','<i>marker</i>');
  change('inp-symbol','step');
  change('chk-auto',false);
  assert.equal(state.evidence.auto,true);
  assert.match(root.html,/Clear the symbol/);
  select('A.kt'); select('B.kt');
  await click('btn-pack');
  assert.match(root.html,/re-enter the symbol/);
  assert.doesNotMatch(root.html,/<i>marker/);
  change('inp-symbol','other');
  const json = {slices:{'B.kt':[[1,1]]},test_hint:'retry',mentioned_refs:['Types.kt:Receipt']};
  change('inp-evidence',JSON.stringify(json));
  await click('btn-pack');
  assert.equal(requests.length,0);
  change('inp-symbol','');
  change('chk-navigation',true);
  await click('btn-pack');
  assert.deepEqual(requests[0].arguments,expected({workspace_root:'one',targets:['B.kt'],skeletons:[],
    format:'auto',token_budget:35000,strategy:'auto',task:'<i>marker</i>',include_navigation:true,...json}));
  click('btn-clear');
  assert.equal(state.evidence.auto,false);
  assert.equal(state.evidence.task,'');
  select('A.kt'); change('chk-auto',true); change('inp-goal','private');
  change('inp-symbol','step');
  app.ontoolinput({arguments:{workspace_root:'two'}});
  assert.equal(state.evidence.symbol,'');
  assert.equal(state.evidence.task,'');
  assert.equal(state.evidence.auto,false);
});

test('48B: headless editor still exposes exactly three tools; rejects invalid strategy calls', async t => {
  const {f} = a3Workspace(t), client = await connect(t,f,'disabled');
  assert.deepEqual((await client.listTools()).tools.map(x=>x.name).sort(),
    ['apply_patch_batch','pack_context','rollback_patch']);
  for (const args of [{strategy:'auto',mode:'pack'}, {strategy:'auto',mode:'discover',task:'fix'},
    {strategy:'auto',targets:['Api.kt'],slices:{['__proto__']:[[1,1]],'Api.kt':[[2,2]]}},
    {task:'fix',targets:['Api.kt']}, {strategy:'legacy'}, {strategy:'auto',targets:['Api.kt'],task:'x'.repeat(241)}]) {
    const r = await call(client,args).catch(err=>{
      if (err.code === -32602) return {isError:true};
      throw err;
    });
    assert.ok(r.isError, JSON.stringify(args));
  }
});

test('48C: stdio refuses wrong or empty keys and packs only the requested half of 2430 lines', async t => {
  const f = fixture(t), client = await connect(t,f);
  const rel = 'src/feature/chat/ChatScreen.kt';
  fs.mkdirSync(path.dirname(path.join(f.a,rel)),{recursive:true});
  fs.writeFileSync(path.join(f.a,rel),Array.from({length:2430},(_,i)=>i < 1220 ? '// BEFORE' : '// AFTER').join('\r\n')+'\r\n');
  const args = {...pack,targets:[rel]};
  const dir = path.join(f.data,'bundles');
  const published = () => fs.existsSync(dir) ? fs.readdirSync(dir).sort() : [];
  for (const [lo,hi,want,omit] of [[1,1220,/BEFORE/,/AFTER/],[1221,2430,/AFTER/,/BEFORE/]]) {
    for (const opts of [{strategy:'auto'},{}]) {
      for (const slices of [{},{'ChatScreen.kt':[[lo,hi]]}]) {
        const before = published();
        const res = await call(client,{...args,...opts,slices});
        assert.ok(res.isError);
        assert.match(res.structuredContent.error,/slices.*full project-relative/);
        assert.deepEqual(published(),before);
      }
      const format = opts.strategy ? 'selective_hashline' : 'search_replace';
      const r = await call(client,{...args,...opts,format:opts.strategy?'auto':format,slices:{[rel]:[[lo,hi]]}});
      const p = r.structuredContent;
      assert.deepEqual(p.target_stats,[{path:rel,total_lines:2430,shown_lines:hi-lo+1,sliced:true,format}]);
      assert.equal(p.token_advisory.hashline_rows,opts.strategy ? hi-lo+1 : 0);
      assert.doesNotMatch(p.warnings.join(),/kept whole/);
      const resumed = (await call(client,{mode:'resume',bundle_id:p.bundle_id})).structuredContent;
      assert.equal(resumed.integrity_status,'verified');
      assert.equal(resumed.context_fingerprint,p.context_fingerprint);
      const xml = fs.readFileSync(resumed.bundle.path,'utf8');
      assert.ok(xml.includes(`ranges="${lo}-${hi}"`));
      assert.match(xml,want);
      assert.doesNotMatch(xml,omit);
    }
  }
});
