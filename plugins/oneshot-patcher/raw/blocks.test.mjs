import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import {packContext} from '../server/lib/packer.mjs';
import {applyPatchBatch,rollbackPatch} from '../server/lib/applier.mjs';
import {lineHash2} from '../server/lib/hashline.mjs';
import {sha256Buffer as sha} from '../server/lib/paths.mjs';
import {preflight} from './raw.mjs';
import {verifyReplica} from './verify.mjs';
import {prepareRepair,mergeRepair} from './repair.mjs';

const rows = [
  '// prelude',
  'export function value(x) {',
  '  // }',
  '  const text = `${x} }`;',
  '  return text;',
  '}',
  '// private',
  'export const other = () => {',
  '  return 4;',
  '};',
];
const body = 'export function value(x) {\n  return x + 2;\n}';
const block = (key,text=body)=>`@@BLOCK ${key}\n${text}\n@@END`;

async function fixture(t,lines=rows,ranges,rel='main.mjs',eol='\n') {
  const root = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(),'block-')));
  t.after(()=>fs.rmSync(root,{recursive:true,force:true}));
  const workspace = path.join(root,'work'), data = path.join(root,'data');
  fs.mkdirSync(workspace);
  const file = path.join(workspace,rel), original = lines.join(eol)+eol;
  fs.writeFileSync(file,original);
  const config = {workspace_root:workspace,plugin_data_dir:data};
  const p = await packContext({...config,mode:'pack',targets:[rel],format:'selective_hashline',
    auto_deps:false,skip_repo_map:true,...(ranges && {slices:{[rel]:ranges}})});
  const source = {workspace,data,id:p.bundle_id,pin:p.bundle_xml_sha256};
  const wrap = cmd=>Buffer.from(`@@BEGIN ${source.id}\n@@FILE ${rel}\n${cmd}\n@@DONE\n`);
  const key = n=>`${n}:${lineHash2(lines[n-1])}`;
  return {key,source,wrap,file,original,config,run:cmd=>preflight(source,wrap(cmd))};
}

test('B01 one anchor resolves the entire exported function, not braces in strings or comments',async t=>{
  const f = await fixture(t,rows,[[2,6],[8,10]],'main.mjs','\r\n');
  const reply = block(f.key(2))+'\n'+block(f.key(8),'export const other = () => 6;');
  const req = await f.run(reply);
  assert.deepEqual(req.edits[0].hunks.map(h=>h.end_anchor),[f.key(6),f.key(10)]);
  assert.equal(req.edits[0].expected_sha256,sha(f.original));
  assert.equal(fs.readFileSync(f.file,'utf8'),f.original);
  const applied = await applyPatchBatch({...req,...f.config,dry_run:false});
  assert.equal(applied.status,'SUCCESS');
  assert.equal(fs.readFileSync(f.file,'utf8'),
    [rows[0],...body.split('\n'),rows[6],'export const other = () => 6;',''].join('\r\n'));
  assert.equal((await rollbackPatch({...f.config,batch_id:applied.batch_id})).status,'RESTORED');
  assert.equal(fs.readFileSync(f.file,'utf8'),f.original);
});

test('B02 gaps, unshown ends, hidden starts and even adjacent slices cannot be joined',async t=>{
  for (const spans of [[[2,3],[6,6]],[[2,5]],[[3,6]],[[2,4],[5,6]]]) {
    const f = await fixture(t,rows,spans);
    await assert.rejects(f.run(block(f.key(2))),/visible|slice boundary/);
  }
});

test('B03 ordinary edits and insertions conflict with the expanded interval in either order',async t=>{
  const f = await fixture(t), cmd = block(f.key(2));
  for (const extra of [`@@DELETE ${f.key(6)}`,`@@AFTER ${f.key(3)}\n// x\n@@END`,block(f.key(2))]) {
    for (const pair of [[cmd,extra],[extra,cmd]]) await assert.rejects(f.run(pair.join('\n')),/overlapping/);
  }
});

test('B04 never guess from an inner line, malformed header, wrong hash or whitespace body',async t=>{
  const f = await fixture(t);
  for (const key of [f.key(4),f.key(1),`${f.key(2)} ${f.key(6)}`,f.key(2)==='2:00'?'2:ff':'2:00','02:00']) {
    await assert.rejects(f.run(block(key)),/Line 3/);
  }
  await assert.rejects(f.run(block(f.key(2),' ')),/empty block/);
  await assert.rejects(f.run(block(f.key(2),'@@BLOCK '+f.key(8))),/control line/);
  const req = await f.run(block(f.key(2),'export const x = `\n@@@@BLOCK 5:aa\n`;'));
  assert.match(req.edits[0].hunks[0].replacement,/\n@@BLOCK 5:aa\n/);
});

test('B05 ambiguous siblings, partial lines, broken source, unsupported grammars and bodyless declarations fail closed',async t=>{
  for (const [text,rel] of [
    ['function a() {} function b() {}'], ['function a() { function b() {} }'],
    ['function a() {} // keep'], ['/* keep */ function a() {}'],
    ['function a() {}\nconst broken = ;'], ['function a() {}','file.txt'],
    ['declare function a(): void;','file.ts'], ['const a = () => 2, b = 1;'],
    ['int run();','a.h'], ['int run() { return 1; } // keep','a.cpp'],
    ['int run() { return 1; } int other;','a.c'],
  ]) {
    const f = await fixture(t,text.split('\n'),undefined,rel);
    await assert.rejects(f.run(block(f.key(1))),/expected one visible function/);
  }
});

test('B06 Kotlin annotation, Java method, TS class method and decorated Python use the real declaration start',async t=>{
  for (const [rel,text,first,last] of [
    ['A.kt','@Test\ninternal fun run() {\n    println(1)\n}',1,4],
    ['A.java','class A {\n  int run() {\n    return 1;\n  }\n}',2,4],
    ['A.cs','class A {\n  public int Run() {\n    return 1;\n  }\n}',2,4],
    ['A.cs','class A {\n  public A() { int x = 1; }\n}',2,2],
    ['a.c','int run(void) {\n  return 1;\n}',1,3],
    ['a.h','namespace A {\nint run() {\n  return 1;\n}\n}',2,4],
    ['a.cpp','int run() {\n  return 1;\n}',1,3],
    ['A.ts','class A {\n  run(): number {\n    return 1;\n  }\n}',2,4],
    ['a.py','@trace\ndef run():\n    return 1',1,3],
    ['a.mjs','export function f() { return "\u{1f340}1"; }',1,1],
  ]) {
    const lines = text.split('\n');
    const f = await fixture(t,lines,[[first,last]],rel);
    const replacement = lines.slice(first-1,last).join('\n').replace('1','2');
    const req = await f.run(block(f.key(first),replacement));
    assert.equal(req.edits[0].hunks[0].end_anchor,f.key(last));
    if (text.startsWith('@')) await assert.rejects(f.run(block(f.key(2),replacement)),/visible function/);
  }
});

const annotated = ['@Deprecated("old")','fun next(n: Int): Int =','    n + 1','fun sibling() = 4'];
const updated = annotated.slice(0,3).join('\n').replace('n + 1','n + 2');

test('Kotlin @@BLOCK starts at the argument annotation and stops before the sibling',async t=>{
  const f=await fixture(t,annotated,[[1,3]],'A.kt','\r\n');
  const req=await f.run(block(f.key(1),updated));
  const [h]=req.edits[0].hunks;
  assert.equal(h.start_anchor,f.key(1));
  assert.equal(h.end_anchor,f.key(3));
  const explicit=await f.run(`@@REPLACE ${f.key(1)} ${f.key(3)}\n${updated}\n@@END`);
  assert.deepEqual(req.edits,explicit.edits);
  await assert.rejects(f.run(block(f.key(2),updated)),/visible function/);
  const r=await applyPatchBatch({...f.config,...req,dry_run:false});
  assert.equal(r.status,'SUCCESS');
  assert.equal(fs.readFileSync(f.file,'utf8'),f.original.replace('n + 1','n + 2'));
  assert.equal((await rollbackPatch({...f.config,batch_id:r.batch_id})).status,'RESTORED');
  assert.equal(fs.readFileSync(f.file,'utf8'),f.original);
});

test('Kotlin @@BLOCK refuses hidden, split and ambiguous annotation boundaries',async t=>{
  for (const [lines,ranges,starts] of [
    [annotated,[[2,3]],[2]], [annotated,[[1,1],[2,3]],[1,2]],
    [[annotated[0],'// keep',...annotated.slice(1)],undefined,[1,3]],
    [['@Test',...annotated],undefined,[1,2,3]],
  ]) {
    const f=await fixture(t,lines,ranges,'A.kt');
    for (const n of starts) await assert.rejects(f.run(block(f.key(n),updated)),/visible function|slice boundary/);
    assert.equal(fs.readFileSync(f.file,'utf8'),f.original);
  }
});

test('B07 snapshot precedes asynchronous resume, stale hidden saves and symlinks are denied',async t=>{
  const f = await fixture(t,rows,[[2,6]]);
  const cmd = block(f.key(2)), reply = f.wrap(cmd);
  const pending = preflight(f.source,reply);
  reply.fill(0);
  assert.equal((await pending).edits[0].hunks[0].end_anchor,f.key(6));
  fs.appendFileSync(f.file,'// hidden\n');
  await assert.rejects(f.run(cmd),/STALE_CONFLICT/);
  fs.renameSync(f.file,f.file+'.old');
  fs.symlinkSync(f.file+'.old',f.file);
  await assert.rejects(f.run(cmd),/link/);
});

test('B08 repair maps the expanded slot and canonicalizes to the same explicit range without inherited approval',async t=>{
  const f = await fixture(t,rows,[[2,6]]);
  const reply = f.wrap(block(f.key(2),'export function value() { const n = ; }'));
  const plan = {source:f.source};
  const res = await prepareRepair(plan,reply);
  assert.equal(res.action,'REPAIR_SYNTAX');
  const xml = fs.readFileSync(path.join(f.source.data,`repair-${res.ticket_id}.xml`),'utf8');
  assert.match(xml,/original="2-6"/);
  assert.doesNotMatch(xml,/private|prelude/);
  const fix = Buffer.from(`@@REPAIR ${res.ticket_id}\n@@FIX 0:0\n${body}\n@@END\n@@DONE\n`);
  const merged = await mergeRepair(plan,reply,res.ticket_id,fix);
  assert.equal(merged.action,'REVIEW');
  const proposed = fs.readFileSync(path.join(f.source.data,`proposal-${merged.reply_sha256}.txt`));
  assert.deepEqual(proposed,f.wrap(`@@REPLACE ${f.key(2)} ${f.key(6)}\n${body}\n@@END`));
  const originalBlock = f.wrap(block(f.key(2)));
  assert.equal((await verifyReplica(plan,originalBlock)).status,'STAGED_ONLY');
  assert.notEqual(sha(proposed),sha(originalBlock));
  assert.equal(fs.readFileSync(f.file,'utf8'),f.original);
});
