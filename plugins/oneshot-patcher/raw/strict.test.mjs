import assert from 'node:assert/strict';
import {createRequire} from 'node:module';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import {packContext} from '../server/lib/packer.mjs';
import {sha256Buffer as sha} from '../server/lib/paths.mjs';
import {lineHash2} from '../server/lib/hashline.mjs';
import {hostConfig} from './host-config.mjs';
import {strictServer} from './strict.mjs';
import {bind} from './bind.mjs';

const sdk = createRequire(new URL('../package.json',import.meta.url));
const {Client} = sdk('@modelcontextprotocol/sdk/client/index.js');
const {StdioClientTransport} = sdk('@modelcontextprotocol/sdk/client/stdio.js');
const lines = ['// HIDDEN','export function n() {','  return 1;','}','// HIDDEN','// tail'];
const key = n=>`${n}:${lineHash2(lines[n-1])}`;

async function setup(t) {
  const root = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(),'strict mcp-')));
  t.after(()=>fs.rmSync(root,{force:true,recursive:true}));
  const workspace = path.join(root,'app'), data = path.join(root,'data');
  fs.mkdirSync(workspace);
  const file = path.join(workspace,'value.js'), plan = path.join(root,'trusted plan.json');
  fs.writeFileSync(file,lines.join('\n')+'\n');
  const args = {workspace_root:workspace,plugin_data_dir:data};
  const pack = await packContext({...args,mode:'pack',format:'selective_hashline',
    targets:['value.js'],slices:{'value.js':[[2,4],[6,6]]},skip_repo_map:true,auto_deps:false});
  const source = {workspace,data,id:pack.bundle_id,pin:pack.bundle_xml_sha256};
  const contents = JSON.stringify({source,tests:[{path:'not-loaded.test.mjs',sha256:'a'.repeat(64)}]});
  fs.writeFileSync(plan,contents,{mode:0o600});
  const reply = `@@BEGIN ${source.id}\n@@FILE value.js\n@@BLOCK ${key(2)}\nexport function n() { return 2; }\n@@END\n@@DONE\n`;
  async function start(...flags) {
    const options = await hostConfig('stdio',plan,...flags);
    const client = new Client({name:'strict-local-test',version:'1'},{capabilities:{}});
    t.after(()=>client.close());
    await client.connect(new StdioClientTransport(options));
    return {client,call:async(name,args={})=>{
      const res = await client.callTool({name,arguments:args});
      assert.deepEqual(JSON.parse(res.content[0].text),res.structuredContent);
      const json = res.content[0].text;
      for (const hidden of [root,'HIDDEN','not-loaded.test.mjs','INJECT']) assert.ok(!json.includes(hidden));
      return res;
    }};
  }
  return {file,start,source,plan,contents,reply,args};
}

test('S01 stdio default has only a staging tool, not an editor, UI or test runner',async t=>{
  const f = await setup(t);
  const {client,call} = await f.start();
  const {tools} = await client.listTools();
  assert.deepEqual(tools.map(tool=>tool.name),['verify_reply']);
  assert.equal(tools[0].inputSchema.additionalProperties,false);
  assert.equal(client.getServerCapabilities().resources,undefined);
  const out = await call('verify_reply',{reply:f.reply});
  assert.equal(out.isError,false);
  assert.deepEqual(out.structuredContent,{status:'STAGED_ONLY',stage:'APPLY',changed:1,reply_sha256:sha(f.reply)});
  for (const name of ['read_context','pack_context','app_scan_workspace','app_rollback_batch',
    'app_build_bundle','apply_patch_batch','open_packer_ui','rollback_patch','app_list_history']) {
    assert.equal((await call(name)).isError,true);
  }
  assert.equal(fs.readFileSync(f.file,'utf8'),lines.join('\n')+'\n');
  assert.equal(fs.existsSync(path.join(f.source.data,'snapshots')),false);
});

test('S02 reject extra args, approvals, invisible anchors and syntax errors without echoing input',async t=>{
  const f = await setup(t);
  const {call} = await f.start();
  for (const field of ['dry_run','workspace_root','id','pin','command','tests','approvedReplySha256','share']) {
    const r = await call('verify_reply',{reply:f.reply,[field]:'INJECT'});
    assert.equal(r.isError,true);
    assert.deepEqual(r.structuredContent,{status:'REJECTED'});
  }
  for (const reply of [20,'\ud800',f.reply.replace(key(2),key(1)),f.reply.replace(f.source.id,'OTHER')]) {
    assert.equal((await call('verify_reply',{reply})).isError,true);
  }
  const broken = await call('verify_reply',{reply:f.reply.replace('return 2;','const INJECT = ;')});
  assert.equal(broken.isError,true);
  assert.equal(broken.structuredContent.status,'SYNTAX_ERROR');
});

test('S03 opt-in context is limited to separate editable segments, revoked by stale source',async t=>{
  const f = await setup(t);
  const {client,call} = await f.start('--share-context');
  assert.deepEqual((await client.listTools()).tools.map(t=>t.name),['verify_reply','read_context']);
  assert.equal((await call('read_context',{path:'INJECT'})).isError,true);
  const view = await call('read_context');
  assert.deepEqual(view.structuredContent,{bundle_id:f.source.id,targets:[{path:'value.js',segments:[
    {start:2,end:4,lines:[2,3,4].map(n=>`${key(n)}|${lines[n-1]}`)},
    {start:6,end:6,lines:[`${key(6)}|${lines[5]}`]},
  ]}]});
  fs.appendFileSync(f.file,'// saved\n');
  assert.equal((await call('read_context')).isError,true);
  assert.equal((await call('verify_reply',{reply:f.reply})).structuredContent.status,'STALE_CONFLICT');
});

test('S04 reject absent/wrong pins, unsafe plans, unknown flags and changed plan bytes',async t=>{
  const f = await setup(t), pin = sha(f.contents);
  await assert.rejects(strictServer(f.plan));
  await assert.rejects(strictServer(f.plan,'0'.repeat(64)));
  await assert.rejects(strictServer(f.plan,pin,'--write'));
  const inside = path.join(f.source.workspace,'plan.json');
  fs.writeFileSync(inside,f.contents);
  await assert.rejects(strictServer(inside,pin));
  const {call} = await f.start('--share-context');
  fs.appendFileSync(f.plan,'\n');
  assert.equal((await call('verify_reply',{reply:f.reply})).isError,true);
  assert.equal((await call('read_context')).isError,true);
  await assert.rejects(strictServer(f.plan,pin));
});

test('S05 config previews use the same pinned launch, no profile writes or environment secrets',async t=>{
  const f = await setup(t), files = fs.readdirSync(path.dirname(f.plan));
  const config = host=>hostConfig(host,f.plan,'--share-context');
  const launch = await config('stdio');
  assert.ok(path.isAbsolute(launch.command));
  assert.deepEqual(launch.args.slice(-3),[f.plan,sha(f.contents),'--share-context']);
  assert.deepEqual((await config('antigravity')).mcpServers.oneshot_strict,launch);
  const [dsh] = await config('dsh');
  assert.equal(dsh.name,'@deepseek-ai/dsh-mcp-client');
  assert.equal(dsh.config.transport,'stdio');
  assert.deepEqual(dsh.config.args,launch.args);
  const toml = await config('codnexture');
  assert.ok(toml.includes(`args = ${JSON.stringify(launch.args)}`));
  assert.ok(Object.keys(launch.env).every(k=>k==='TMPDIR'));
  assert.deepEqual(fs.readdirSync(path.dirname(f.plan)),files);
  await assert.rejects(config('untrusted'));
  await assert.rejects(hostConfig('stdio',f.plan,'--unsafe'));
});

test('S06 a later delta cannot expand context or verification',async t=>{
  const f = await setup(t);
  const {call} = await f.start('--share-context');
  await packContext({...f.args,append_to_bundle_id:f.source.id,need_files:['value.js']});
  assert.equal((await call('read_context')).isError,true);
  assert.equal((await call('verify_reply',{reply:f.reply})).isError,true);
});

test('S07 local setup produces a fresh usable plan and refuses partial/ambiguous target selections',async t=>{
  const f = await setup(t);
  const {workspace} = f.source, parent = path.dirname(f.plan);
  const out = await bind(workspace,parent,'value.js:n');
  assert.match(fs.readFileSync(out.bundle,'utf8'),/ranges="/);
  const budgeted=await bind(workspace,parent,'--token-budget','12000','value.js:n');
  assert.match(fs.readFileSync(budgeted.bundle,'utf8'),/token_budget="12000"/);
  const preview = await hostConfig('stdio',out.plan);
  assert.equal(preview.args.at(-1),sha(fs.readFileSync(out.plan)));
  if (process.platform !== 'win32') assert.equal(fs.statSync(out.plan).mode & 0o777,0o600);
  const before = fs.readdirSync(parent);
  for (const specs of [['value.js','missing.js'],['value.js:n','value.js'],['value.js:none_here'],
    ['value.js:11-24'],['../value.js'],['value.js','value.js:no_such'],
    ['--token-budget','invalid','value.js'],['--token-budget','10','value.js']]) {
    await assert.rejects(bind(workspace,parent,...specs));
  }
  await assert.rejects(bind(workspace,workspace,'value.js'));
  assert.deepEqual(fs.readdirSync(parent),before);
});
