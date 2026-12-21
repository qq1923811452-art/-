import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import {fileURLToPath} from 'node:url';
import {prepareRepair,mergeRepair} from './repair.mjs';
import {buildDelta,classifyFailure,locateHunks} from './repair-context.mjs';
import {lineHash2} from '../server/lib/hashline.mjs';
import {packContext} from '../server/lib/packer.mjs';
import {sha256Buffer as sha} from '../server/lib/paths.mjs';

const live = ['--permission','--allow-net','--disable-sigusr1','--no-addons']
  .every(f => process.allowedNodeEnvironmentFlags.has(f)) ? test : test.skip;
const src = ['export const side = 1;', '// early', '// HIDDEN_3', '// ]]> visible',
  'export const n = 1;', '// end', '// HIDDEN_7', '// final'];
const anchor = n => `${n}:${lineHash2(src[n-1])}`;
const correct = 'export const n = 2;';
const broken = 'export const n = ;';
const testCode = `import test from 'node:test';
import assert from 'node:assert/strict';
import {n} from './private.mjs';
test('PRIVATE_TEST_NAME',()=>{console.log('PRIVATE_LOG');assert.equal(n,2);});`;
const replace = text => `@@REPLACE ${anchor(5)}\n${text}\n@@END`;
const insert = `@@AFTER ${anchor(1)}\n// extra 1\n// extra 2\n@@END`;
const fix = (id,slot='0:0',body=correct) => Buffer.from(`@@REPAIR ${id}\n@@FIX ${slot}\n${body}\n@@END\n@@DONE\n`);
const read = p => fs.readFileSync(p,'utf8');

async function setup(t, testBody=testCode) {
  const root = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(),'repair-test-')));
  t.after(()=>fs.rmSync(root,{recursive:true,force:true}));
  const workspace = path.join(root,'app'), data = path.join(root,'data');
  fs.mkdirSync(workspace);
  const write = (name,text) => fs.writeFileSync(path.join(workspace,name),text);
  write('private.mjs',src.join('\r\n')+'\r\n');
  write('extra.mjs',src[0]+'\n');
  write('helper.mjs','// local fixture\n');
  write('private.test.mjs',testBody);
  const p = await packContext({
    mode:'pack',workspace_root:workspace,plugin_data_dir:data,auto_deps:false,skip_repo_map:true,
    targets:['private.mjs','extra.mjs'],format:'selective_hashline',
    slices:{'private.mjs':[[1,2],[4,6],[8,8]]},
  });
  const source = {workspace,data,id:p.bundle_id,pin:p.bundle_xml_sha256};
  const plan = {source, tests:[{path:'private.test.mjs',sha256:sha(testBody)}],
    support:[{path:'helper.mjs',sha256:sha('// local fixture\n')}]};
  const input = (block=replace(broken),prefix='') =>
    Buffer.from(`@@BEGIN ${source.id}\n${prefix}@@FILE private.mjs\n${block}\n@@DONE\n`);
  const file = name => path.join(data,name);
  const xml = id => read(file(`repair-${id}.xml`));
  const proposal = out => fs.readFileSync(file(`proposal-${out.reply_sha256}.txt`));
  const snapshot = () => [workspace,file('bundles')].map(dir=>fs.readdirSync(dir).sort()
    .map(name=>[name,sha(fs.readFileSync(path.join(dir,name)))]));
  const disk = snapshot();
  const clean = () => {
    assert.deepEqual(snapshot(),disk);
    assert.equal(fs.existsSync(file('snapshots')),false);
  };
  return {root,plan,write,file,input,xml,proposal,clean};
}

test('D01 failure routing does not escalate infrastructure problems or approvals', () => {
  for (const status of ['TEST_TIMEOUT','TEST_CRASH','TEST_OUTPUT_LIMIT','TEST_INCOMPLETE','TEST_UNAVAILABLE','TEST_FAILED']) {
    assert.equal(classifyFailure({stage:'TEST',status}),'CHECK_LOCAL');
  }
  assert.equal(classifyFailure({stage:'TEST',status:'TEST_FAILED',failed:1,line:1,test_index:0,cancelled:1}),'CHECK_LOCAL');
  assert.equal(classifyFailure({stage:'PREFLIGHT',status:'SYNTAX_ERROR',entry:0}),'CHECK_REPLY');
  assert.equal(classifyFailure({stage:'TEST',status:'SYNTAX_ERROR',entry:1,line:1}),'CHECK_LOCAL');
  assert.equal(classifyFailure({stage:'RECHECK',status:'SOURCE_CHANGED'}),'REPACK');
  assert.equal(classifyFailure({stage:'TEST',status:'PASS'}),'DONE');
});

test('D02 out-of-order replacements, deletion seams and inserted blank lines map to original slots',()=>{
  const spans = locateHunks({hunks:[
    {start_anchor:'10:aa',end_anchor:'12:bb',replacement:'x\n'},
    {after_anchor:'2:00',replacement:'a\n\n'},
    {start_anchor:'6:ee',end_anchor:'7:ff',replacement:''},
    {after_anchor:'14:ca',replacement:'b\n'},
  ]},3);
  assert.deepEqual(spans.map(s=>[s.entry,s.hunk,s.start,s.stop,s.added]),
    [[3,1,3,4,2],[3,2,8,8,0],[3,0,10,10,1],[3,3,13,13,1]]);
});

test('D03 only visible context near the proposed error appears, never names, gaps or previous bodies',async t=>{
  const f = await setup(t);
  const first = `@@FILE extra.mjs\n@@REPLACE ${anchor(1)}\nexport const side = 3;\n@@END\n`;
  const bytes = f.input(insert+'\n'+replace(broken+' // PRIVATE_BODY'),first);
  const out = await prepareRepair(f.plan,bytes);
  assert.equal(out.action,'REPAIR_SYNTAX');
  assert.equal(out.receipt.line,7);
  assert.equal(out.receipt.entry,1);
  const xml = f.xml(out.ticket_id);
  assert.equal(sha(xml),out.xml_sha256);
  assert.match(xml,/id="1:1" op="REPLACE" original="5-5" proposed="7-7"/);
  assert.match(xml,/\]\]\]\]><!\[CDATA\[>/);
  assert.doesNotMatch(xml,/HIDDEN|PRIVATE_|private\.mjs|extra\.mjs|extra 1|early|final/);
  assert.equal(out.slots,1);
  assert.ok(out.estimated_tokens < 3500);
  const merged = await mergeRepair(f.plan,bytes,out.ticket_id,fix(out.ticket_id,'1:1'));
  assert.equal(merged.action,'REVIEW');
  assert.equal(f.proposal(merged).toString(),f.input(insert+'\n'+replace(correct),first).toString());
  f.clean();
});

test('D04 deterministic sidecars, XML and ticket digests verified, parent remains usable',async t=>{
  const f = await setup(t), bytes = f.input();
  const a = await prepareRepair(f.plan,bytes);
  assert.deepEqual(await prepareRepair(f.plan,bytes),a);
  const ticket = f.file(`repair-${a.ticket_id}.json`);
  assert.equal(sha(read(ticket)),a.ticket_id);
  assert.doesNotMatch(read(ticket),/private|HIDDEN|export|PRIVATE_/);
  fs.appendFileSync(f.file(`repair-${a.ticket_id}.xml`),'tampered');
  assert.equal((await prepareRepair(f.plan,bytes)).receipt.stage,'PUBLISH');
  const result = await mergeRepair(f.plan,bytes,a.ticket_id,fix(a.ticket_id));
  assert.equal(result.receipt.stage,'TICKET');
  assert.ok(f.xml(a.ticket_id).endsWith('tampered'));
  f.clean();
});

test('D05 a ticket cannot cross replies, plans, approvals or edited metadata',async t=>{
  const f = await setup(t), bytes = f.input();
  const {ticket_id:id} = await prepareRepair(f.plan,bytes);
  for (const [plan,reply,candidate] of [
    [f.plan,Buffer.from(bytes.toString().trimEnd()),id],
    [{...f.plan,tests:[]},bytes,id], [{...f.plan,timeoutMs:500},bytes,id],
    [f.plan,bytes,'../not-an-id'],[f.plan,bytes,'1'.repeat(64)],
  ]) {
    assert.equal((await mergeRepair(plan,reply,candidate,fix(id))).receipt.stage,'TICKET');
  }
  fs.appendFileSync(f.file(`repair-${id}.json`),' ');
  assert.equal((await mergeRepair(f.plan,bytes,id,fix(id))).receipt.stage,'TICKET');
  assert.equal((await prepareRepair(f.plan,bytes,'0'.repeat(64))).receipt.stage,'PLAN');
  f.clean();
});

test('D06 no retarget, duplicate slot, new file, hidden edit, echoed anchor, truncation or unchanged fix',async t=>{
  const f = await setup(t), bytes = f.input(insert+'\n'+replace(broken));
  const {ticket_id:id} = await prepareRepair(f.plan,bytes);
  const good = fix(id,'0:1').toString();
  for (const bad of [fix(id),fix(id,'0:2'),fix(id,'0:01'),fix('0'.repeat(64),'0:1'),
    fix(id,'0:1',broken),fix(id,'0:1','@@FILE other'),fix(id,'0:1','3:00|echo'),
    Buffer.from(good.replace('@@DONE','@@FIX 0:1\nx\n@@END\n@@DONE')),
    Buffer.from(good.replace('@@DONE','')),Buffer.from(good+'tail'),Buffer.from([255]),
    Buffer.from(good.replace(correct+'\n','')),Buffer.alloc(2*1024*1024+1)]) {
    const out = await mergeRepair(f.plan,bytes,id,bad);
    assert.equal(out.receipt.status,'REJECTED');
    assert.equal(out.reply_sha256,undefined);
  }
  assert.ok(!fs.readdirSync(f.plan.source.data).some(s=>s.startsWith('proposal-')));
  f.clean();
});

test('D07 newly invalid syntax is not published, repaired bytes go through both preflights',async t=>{
  const f = await setup(t), bytes = f.input();
  const {ticket_id:id} = await prepareRepair(f.plan,bytes);
  const out = await mergeRepair(f.plan,bytes,id,fix(id,'0:0','export const n = ( ;'));
  assert.equal(out.receipt.status,'SYNTAX_ERROR');
  assert.equal(out.action,'CHECK_REPLY');
  assert.equal(out.reply_sha256,undefined);
  const valid = Buffer.from('\ufeff'+fix(id).toString().replaceAll('\n','\r\n'));
  const next = await mergeRepair(f.plan,bytes,id,valid);
  assert.equal(next.receipt.status,'STAGED_ONLY');
  assert.deepEqual(f.proposal(next),f.input(replace(correct)));
  assert.equal(sha(f.proposal(next)),next.reply_sha256);
  f.clean();
});

test('D08 stale hidden content, unedited source, tests or support invalidate a pending fix',async t=>{
  const f = await setup(t), bytes = f.input();
  const {ticket_id:id} = await prepareRepair(f.plan,bytes);
  for (const file of ['private.mjs','extra.mjs','private.test.mjs','helper.mjs']) {
    const old = read(path.join(f.plan.source.workspace,file));
    f.write(file,old+'// external\n');
    assert.equal((await mergeRepair(f.plan,bytes,id,fix(id))).action,'REPACK');
    assert.equal((await prepareRepair(f.plan,bytes)).action,'REPACK');
    assert.ok(read(path.join(f.plan.source.workspace,file)).endsWith('// external\n'));
    f.write(file,old);
  }
  f.clean();
});

test('D09 appending a native delta invalidates the sidecar rather than widening its grants',async t=>{
  const f = await setup(t), bytes = f.input(), {workspace,data,id} = f.plan.source;
  const {ticket_id} = await prepareRepair(f.plan,bytes);
  await packContext({workspace_root:workspace,plugin_data_dir:data,append_to_bundle_id:id,
    need_files:['helper.mjs'],format:'selective_hashline',skip_repo_map:true,auto_deps:false});
  assert.equal((await mergeRepair(f.plan,bytes,ticket_id,fix(ticket_id))).action,'REPACK');
  assert.equal((await prepareRepair(f.plan,bytes)).action,'REPACK');
});

live('D10 reviewed test failure uses explicit public context only and needs fresh approval after merge',async t=>{
  const f = await setup(t), bytes = f.input(replace('export const n = 3;')+'\n'+insert);
  f.plan.tests[0].public_hint = 'n must be 2 ]]> here';
  assert.equal((await prepareRepair(f.plan,bytes)).action,'REVIEW');
  const out = await prepareRepair(f.plan,bytes,sha(bytes));
  assert.equal(out.action,'REPAIR_TEST');
  assert.equal(out.receipt.line,4);
  assert.equal(out.slots,2);
  const xml = f.xml(out.ticket_id);
  assert.match(xml,/coordinates="test_declaration"/);
  assert.match(xml,/n must be 2/);
  assert.doesNotMatch(xml,/PRIVATE_|HIDDEN|private\.test|helper\.mjs|extra 1/);
  const merged = await mergeRepair(f.plan,bytes,out.ticket_id,fix(out.ticket_id));
  assert.equal(merged.receipt.status,'STAGED_ONLY');
  const next = f.proposal(merged);
  assert.deepEqual(next,f.input(replace(correct)+'\n'+insert));
  assert.equal((await prepareRepair(f.plan,next,sha(bytes))).receipt.stage,'PLAN');
  const success = await prepareRepair(f.plan,next,sha(next));
  assert.equal(success.action,'DONE');
  assert.equal(success.ticket_id,undefined);
  f.clean();
});

live('D11 a test module that cannot load is not evidence of a faulty hunk',async t=>{
  const f = await setup(t,`import './missing.mjs';`), bytes = f.input(replace(correct));
  const out = await prepareRepair(f.plan,bytes,sha(bytes));
  assert.equal(out.action,'CHECK_LOCAL');
  assert.equal(out.ticket_id,undefined);
  f.clean();
});

test('D12 malformed input and unsafe hints stay local',async t=>{
  const f = await setup(t);
  assert.equal((await prepareRepair(f.plan,f.input('@@AFTER 3:00\n// illegal\n@@END'))).action,'CHECK_REPLY');
  for (const hint of ['bad\nhint','ghp_'+'A'.repeat(36),'x'.repeat(257),null]) {
    f.plan.tests[0].public_hint = hint;
    assert.equal((await prepareRepair(f.plan,f.input())).receipt.stage,'PLAN');
  }
  assert.ok(!fs.readdirSync(f.plan.source.data).some(s=>s.startsWith('repair-')));
  f.clean();
});

test('D13 CLI completion, review and refusal use separate outcomes and no local path output',async t=>{
  const f = await setup(t);
  const cli = fileURLToPath(new URL('./repair.mjs',import.meta.url));
  const write = (file,bytes) => fs.writeFileSync(path.join(f.root,file),bytes);
  write('plan.json',JSON.stringify(f.plan));
  write('initial',f.input());
  const command = (status,...args) => {
    const p = spawnSync(process.execPath,[cli,...args],{encoding:'utf8',cwd:f.root});
    assert.equal(p.status,status,p.stderr || p.stdout);
    assert.equal(p.stderr,'');
    assert.ok(!p.stdout.includes(f.root));
    return JSON.parse(p.stdout);
  };
  const out = command(3,'prepare','plan.json','initial');
  write('fix',fix(out.ticket_id));
  const next = command(2,'merge','plan.json','initial',out.ticket_id,'fix');
  assert.deepEqual(f.proposal(next),f.input(replace(correct)));
  command(1,'prepare','plan.json','initial','--command','bad');
  command(1,'merge','plan.json','initial',out.ticket_id,'initial');
  f.clean();
});

test('D14 oversized contexts are refused, not truncated into misleading source', async t=>{
  const f = await setup(t);
  const g = new Map([['private.mjs',{anchors:new Map([[5,{last:5,key:anchor(5),text:'x'.repeat(15000)}]])}]]);
  const edit = {path:'private.mjs',hunks:[{start_anchor:anchor(5),end_anchor:anchor(5),replacement:'x\n'}]};
  const err = {stage:'PREFLIGHT',status:'SYNTAX_ERROR',line:5,entry:0};
  assert.equal(buildDelta(f.plan,f.input(),err,[edit],g),null);
  const fail = {stage:'TEST',status:'TEST_FAILED',test_index:0,line:1000,failed:1,cancelled:0};
  assert.equal(buildDelta(f.plan,f.input(),fail,Array(13).fill(edit),g),null);
});

live('D15 two slots may be fixed together, preserving an insertion and escaped literal controls',async t=>{
  const f = await setup(t);
  const reply = f.input(insert+'\n'+replace('export const n = 4;'));
  const {ticket_id:id} = await prepareRepair(f.plan,reply,sha(reply));
  const extra = 'const text = `\n@@@@DONE\n`;\n';
  const correction = Buffer.from(`@@REPAIR ${id}\n@@FIX 0:1\n${correct}\n@@END\n@@FIX 0:0\n${extra}@@END\n@@DONE\n`);
  const result = await mergeRepair(f.plan,reply,id,correction);
  assert.equal(result.action,'REVIEW');
  const expected = f.input(`@@AFTER ${anchor(1)}\n${extra}@@END\n`+replace(correct));
  assert.deepEqual(f.proposal(result),expected);
  f.clean();
});

test('D16 immutable publication rejects symlinks even with matching target bytes',async t=>{
  const f = await setup(t), bytes = f.input();
  const out = await prepareRepair(f.plan,bytes);
  const dest = f.file(`repair-${out.ticket_id}.xml`), outside = path.join(f.root,'outside');
  fs.renameSync(dest,outside);
  fs.symlinkSync(outside,dest);
  assert.equal((await prepareRepair(f.plan,bytes)).receipt.stage,'PUBLISH');
  assert.equal((await mergeRepair(f.plan,bytes,out.ticket_id,fix(out.ticket_id))).receipt.stage,'TICKET');
  assert.equal(sha(read(outside)),out.xml_sha256);
  f.clean();
});

test('D17 a save during syntax preflight invalidates the planned sidecar',async t=>{
  const f = await setup(t), bytes = f.input();
  const write = fs.writeFileSync, target = path.join(f.plan.source.workspace,'helper.mjs');
  let saved = false;
  t.mock.method(fs,'writeFileSync',function(file,...args) {
    const result = write(file,...args);
    if (!saved && String(file).endsWith('helper.mjs') && file !== target) {
      saved = true;
      write(target,'// external');
    }
    return result;
  });
  const out = await prepareRepair(f.plan,bytes);
  assert.equal(out.action,'REPACK');
  assert.equal(out.receipt.status,'SOURCE_CHANGED');
  assert.equal(read(target),'// external');
  assert.equal(out.ticket_id,undefined);
});
