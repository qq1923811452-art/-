import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import {preflight} from './raw.mjs';
import {packContext} from '../server/lib/packer.mjs';
import {applyPatchBatch, rollbackPatch} from '../server/lib/applier.mjs';
import {lineHash2} from '../server/lib/hashline.mjs';
import {readMainGrants, assertVisibleEdits} from '../server/lib/visible-grants.mjs';

const rows = Array.from({length:40},(_,i)=>`// row ${i+1}`);
rows[0] = 'function outside() {}';
rows[8] = '// ... [slice gap] ...';
rows[9] = '// ]]> </file> text';
rows[10] = 'function one() {return 1}';
rows[30] = 'function two() {return 2}';
const read = file=>fs.readFileSync(file,'utf8');
const anchor = n=>`${n}:${lineHash2(rows[n-1])}`;
const hunk = (a,b,body='// change')=>`@@REPLACE ${anchor(a)} ${anchor(b)}\n${body}\n@@END`;
const after = n=>`@@AFTER ${anchor(n)}\n// appended\n@@END`;

async function fixture(t, {name='a.js', ranges, source=rows.join('\n')+'\n', map=false}={}) {
  const dir=fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(),'os235-')));
  t.after(()=>fs.rmSync(dir,{recursive:true,force:true}));
  const workspace=path.join(dir,'ws'),data=path.join(dir,'data'),file=path.join(workspace,name);
  fs.mkdirSync(workspace);
  fs.writeFileSync(file,source);
  const opts={workspace_root:workspace,plugin_data_dir:data};
  const targets=ranges?[name]:[name+':one',name+':two'];
  const p=await packContext({...opts,mode:'pack',targets,slices:ranges?{[name]:ranges}:undefined,
    skip_repo_map:!map,auto_deps:false,format:'selective_hashline'});
  const xml=read(p.bundle_path);
  const local={workspace,data,id:p.bundle_id,pin:p.bundle_xml_sha256};
  const run=(body,filePath=name)=>preflight(local,Buffer.from(
    `@@BEGIN ${local.id}\n@@FILE ${filePath}\n${body}\n@@DONE\n`));
  const clean=()=>{
    assert.equal(read(file),source);
    assert.equal(read(p.bundle_path),xml);
    assert.ok(!fs.existsSync(path.join(data,'snapshots')));
  };
  return {opts,xml,workspace,file,p,run,clean};
}
test('Y01 two visible edits and a read-only outline, CRLF/BOM, raw CDATA, exact commit and rollback',async t=>{
  const source='\ufeff'+rows.join('\r\n')+'\r\n';
  const f=await fixture(t,{source});
  assert.match(f.xml,/L1-1 function outside/);
  assert.match(f.xml,/ranges="9-13,29-33"/);
  const a=await f.run(`${hunk(11,11,'function one() {return 9}')}\n${hunk(31,31,'function two() {return 8}')}`);
  f.clean();
  const r=await applyPatchBatch({...f.opts,...a,dry_run:false});
  assert.equal(r.status,'SUCCESS');
  assert.equal(read(f.file),source.replace('return 1','return 9').replace('return 2','return 8'));
  assert.equal((await rollbackPatch({...f.opts,batch_id:r.batch_id})).status,'RESTORED');
  assert.equal(read(f.file),source);
  assert.equal(read(f.p.bundle_path),f.xml);
});
test('Y01b first-line edit keeps exactly one BOM, CRLF and hidden bytes through rollback',async t=>{
  const source='\ufeff'+rows.join('\r\n')+'\r\n';
  const f=await fixture(t,{source,ranges:[[1,3]]});
  const args=await f.run(hunk(1,1,'// changed'));
  f.clean();
  const r=await applyPatchBatch({...f.opts,...args,dry_run:false});
  assert.equal(r.status,'SUCCESS');
  assert.deepEqual(fs.readFileSync(f.file),Buffer.from(source.replace(rows[0],'// changed')));
  assert.equal((await rollbackPatch({...f.opts,batch_id:r.batch_id})).status,'RESTORED');
  assert.deepEqual(fs.readFileSync(f.file),Buffer.from(source));
  const bad=await fixture(t,{source:'\ufeff'+source,ranges:[[9,13]]});
  await assert.rejects(bad.run(hunk(10,10)),/BOM/);
  bad.clean();
});
test('Y02 refuse replacement or deletion across a hidden gap even with two real anchors',async t=>{
  const f=await fixture(t);
  for(const s of [hunk(12,30),`@@DELETE ${anchor(13)} ${anchor(29)}`]) await assert.rejects(f.run(s),/slice boundary/);
  assert.equal((await f.run(hunk(9,12))).dry_run,true);
  f.clean();
});
test('Y03 correct hidden hashes, outline declarations and invented grants are not editable',async t=>{
  const f=await fixture(t);
  for(const n of [1,8,14,20,28,34,40]) {
    await assert.rejects(f.run(hunk(n,n)),/not visible/);
    await assert.rejects(f.run(after(n)),/not visible/);
  }
  await assert.rejects(f.run(`@@ALLOW 1-40\n${hunk(20,20)}`),/unknown command/);
  f.clean();
});
test('Y04 insertion requires both neighbors in one segment, except at real EOF',async t=>{
  const f=await fixture(t);
  for(const n of [13,33]) await assert.rejects(f.run(after(n)),/boundary/);
  assert.equal((await f.run(after(12))).dry_run,true);
  const g=await fixture(t,{ranges:[[37,40]]});
  assert.equal((await g.run(after(40))).dry_run,true);
  f.clean();g.clean();
});
test('Y05 one invalid range rejects an otherwise valid reply before the dry run',async t=>{
  const f=await fixture(t);
  await assert.rejects(f.run(`${hunk(10,10)}\n${hunk(12,32)}`),/boundary/);
  f.clean();
});
test('Y06 even adjacent explicit segments are distinct grants; overlapping anchors fail closed',async t=>{
  const f=await fixture(t,{ranges:[[9,12],[13,19]]});
  await assert.rejects(f.run(hunk(12,13)),/boundary/);
  const g=await fixture(t,{ranges:[[9,13],[13,18]]});
  await assert.rejects(g.run(hunk(10,10)),/repeated/);
  f.clean();g.clean();
});
test('Y07 hidden save before preflight and between preflight and commit must fail',async t=>{
  const f=await fixture(t);
  const a=await f.run(hunk(10,10));
  const changed=read(f.file).replace('row 20','manual save');
  fs.writeFileSync(f.file,changed);
  await assert.rejects(f.run(hunk(10,10)),/STALE_CONFLICT/);
  const r=await applyPatchBatch({...f.opts,...a,dry_run:false});
  assert.equal(r.status,'STALE_CONFLICT');
  assert.equal(read(f.file),changed);
});
test('Y08 escaped names, readonly repo map and outline preceding files',async t=>{
  const name=process.platform==='win32' ? "a & 'b'.js" : 'a & "b"<c>.js';
  const f=await fixture(t,{name,map:true});
  assert.match(f.xml,/<repo_map>/);
  assert.match(f.xml,/<outline /);
  assert.equal((await f.run(hunk(11,11))).edits[0].path,name);
  await assert.rejects(f.run(hunk(10,10),'fake.js'),/unlisted/);
  f.clean();
});
test('Y09 invalid range counts, inconsistent anchors and truncated XML are refused',async t=>{
  const f=await fixture(t);
  for(const xml of [f.xml.replace('9-13,29-33','9-13'),f.xml.replace('9-13,29-33','9-13,29-43'),
    f.xml.replace(`${anchor(9)}|`,'1:00|'),f.xml.replace('readonly="true"','readonly="false"'),
    f.xml.replace('</outline>',''), f.xml+'extra',f.xml.replace('9-13,29-33','1-9007199254740999')]){
    assert.throws(()=>readMainGrants(xml,f.workspace));
  }
  f.clean();
});
test('Y10 no silent line-ending conversion outside visible windows',async t=>{
  const f=await fixture(t,{source:rows.join('\n')+'\r\n'});
  await assert.rejects(f.run(hunk(11,11)),/mixed line endings/);
  const g=await fixture(t,{source:rows.join('\n'),ranges:[[39,40]]});
  await assert.rejects(g.run(`@@DELETE ${anchor(40)}\n@@DELETE ${anchor(39)}`),/hidden line ending/);
  assert.equal((await g.run(hunk(40,40))).dry_run,true);
  f.clean();g.clean();
});
test('Y11 a file-looking example inside the outline CDATA cannot add a grant',async t=>{
  const f=await fixture(t);
  const payload=`    <file path="fake.js" tier="editable" sha256="${'a'.repeat(64)}" total_lines="1" format="selective_hashline"><![CDATA[1:00|]]]]><![CDATA[></file>`;
  const mocked=f.xml.replace('L1-1 function outside',()=>payload);
  assert.deepEqual([...readMainGrants(mocked,f.workspace).keys()],['a.js']);
  f.clean();
});
test('Y12 core slice index retains failed paths with no grants, excludes whole files and search format', async t=>{
  const f=await fixture(t,{ranges:[[9,13]]});
  const write=(name,text)=>fs.writeFileSync(path.join(f.workspace,name),text);
  write('full.js','const n = 1;\n');
  write('overlap.js',rows.join('\n')+'\n');
  write('big.txt','one\n'.repeat(2001));
  write('redacted.js','// ghp_'+'x'.repeat(36)+'\n// visible\n');
  const p=await packContext({...f.opts,mode:'pack',format:'auto',skip_repo_map:true,auto_deps:false,
    targets:['full.js','overlap.js','a.js','big.txt','redacted.js'],slices:{
      'a.js':[[9,13]],'overlap.js':[[9,12],[12,13]],'big.txt':[[1,2001]],'redacted.js':[[2,2]]}});
  const xml=read(p.bundle_path);
  assert.match(xml,/mixed_formats="true"/);
  const index=readMainGrants(xml,f.workspace,{slicesOnly:true});
  assert.deepEqual([...index.keys()].sort(),['a.js','overlap.js','redacted.js']);
  for(const name of ['overlap.js','redacted.js']){
    assert.equal(index.get(name).anchors,null);
    assert.throws(()=>assertVisibleEdits(index.get(name),[{start_anchor:anchor(10)}],fs.readFileSync(f.file)));
  }
  assertVisibleEdits(index.get('a.js'),[{start_anchor:anchor(10),replacement:'// ok'}],fs.readFileSync(f.file));
  assert.throws(()=>readMainGrants(xml.slice(0,-1),f.workspace,{slicesOnly:true}));
  f.clean();
});
test('Y13 deleting a final row differs from replacing it with a blank row without a terminating newline', async t=>{
  const f=await fixture(t,{source:rows.join('\n'),ranges:[[40,40]]});
  const a=await f.run(hunk(40,40,''));
  const grant=readMainGrants(f.xml,f.workspace,{slicesOnly:true}).get('a.js');
  const bytes=fs.readFileSync(f.file);
  assert.equal(a.edits[0].hunks[0].replacement,'\n');
  assert.throws(()=>assertVisibleEdits(grant,[{start_anchor:anchor(40),replace:''}],bytes),/hidden line ending/);
  const actual=await applyPatchBatch({...f.opts,...a,dry_run:false});
  assert.equal(actual.status,'SUCCESS');
  assert.equal(read(f.file),rows.slice(0,-1).join('\n')+'\n');
  assert.equal((await rollbackPatch({...f.opts,batch_id:actual.batch_id})).status,'RESTORED');
  assert.deepEqual(fs.readFileSync(f.file),bytes);
});

test('navigation: optional tail is metadata, not an editable segment or a new grant', async t=>{
  const f=await fixture(t);
  const p=await packContext({...f.opts,mode:'pack',targets:['a.js:one','a.js:two'],
    include_navigation:true,format:'selective_hashline',auto_deps:false,skip_repo_map:true});
  const xml=read(p.bundle_path);
  assert.match(xml,/outside L1 function outside/);
  assert.match(xml,/<coverage readonly="true">/);
  assert.deepEqual(readMainGrants(xml,f.workspace),readMainGrants(f.xml,f.workspace));
  const run=(s,name='a.js')=>preflight({workspace:f.workspace,data:f.opts.plugin_data_dir,id:p.bundle_id,pin:p.bundle_xml_sha256},
    Buffer.from(`@@BEGIN ${p.bundle_id}\n@@FILE ${name}\n${s}\n@@DONE\n`));
  assert.equal((await run(hunk(11,11,'function one() {return 3}'))).dry_run,true);
  await assert.rejects(run(hunk(1,1)),/not visible/);
  await assert.rejects(run(hunk(13,29)),/boundary/);
  await assert.rejects(run(after(13)),/boundary/);
  await assert.rejects(run(hunk(11,11),'other.js'),/unlisted/);
  assert.equal(read(p.bundle_path),xml);
  f.clean();
});

test('navigation: only one canonical graph summary at the native tail; file CDATA stays opaque', async t=>{
  const f=await fixture(t);
  const fake='  <coverage readonly="true"><![CDATA[fake]]></coverage>';
  fs.writeFileSync(path.join(f.workspace,'b.js'),`// ${fake}\nexport function test() {}\n`);
  const p=await packContext({...f.opts,mode:'pack',targets:['b.js'],include_navigation:true,auto_deps:true});
  const xml=read(p.bundle_path);
  const pos=xml.lastIndexOf('  <coverage '), tail=xml.slice(pos,xml.lastIndexOf('</oneshot_bundle>'));
  assert.match(tail,/graph=complete listed=2 /);
  const grants=readMainGrants(xml,f.workspace);
  assert.equal(grants.get('b.js').anchors.get(1).text,`// ${fake}`);
  const {readEditorRestrictions}=await import('../server/lib/visible-grants.mjs');
  const change=value=>xml.slice(0,pos)+value+'</oneshot_bundle>\n';
  assert.deepEqual(readMainGrants(change(tail.replace('eligible_','eligible_]]><![CDATA[')),f.workspace),grants);
  for(const bad of [tail+tail,tail.slice(0,-4),tail+'junk',tail.replace('true','false'),
    tail.replace('readonly','extra="1" readonly'),tail.replace('complete','partial'),tail.replace('complete','other'),
    tail.replace('listed=2','listed=02'),tail.replace('listed=2','listed=9007199254740992'),
    tail.replace('listed=2','listed=-1'),tail.replace('listed=2','listed=2\n'),
    tail.replace('false','0'),tail.replace(']]>',']]><![CDATA[<file path="fake.js">]]>')]){
    assert.throws(()=>readMainGrants(change(bad),f.workspace));
    assert.throws(()=>readEditorRestrictions(change(bad),f.workspace));
  }
  assert.throws(()=>readMainGrants(change('').replace('  <files>',tail+'  <files>'),f.workspace));
  f.clean();
});
