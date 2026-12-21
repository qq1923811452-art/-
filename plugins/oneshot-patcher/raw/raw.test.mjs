import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import {spawnSync} from 'node:child_process';
import test from 'node:test';
import {packContext} from '../server/lib/packer.mjs';
import {applyPatchBatch,preflightRawBatch,rollbackPatch} from '../server/lib/applier.mjs';
import {lineHash2} from '../server/lib/hashline.mjs';
import {preflight} from './raw.mjs';
import {readFile as readBoundFile} from './bound-file.mjs';

const source=['export const n = 1;', '// text ]]> here', '// last'];
const [a,b,c]=source.map((s,i)=>`${i+1}:${lineHash2(s)}`);
const before='\ufeff'+source.join('\r\n')+'\r\n';
const read=p=>fs.readFileSync(p,'utf8');
async function fixture(t,settings={},text=before){
  const root=fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(),'raw205-')));
  t.after(()=>fs.rmSync(root,{recursive:true,force:true}));
  const workspace=path.join(root,'ws'), data=path.join(root,'data');
  fs.mkdirSync(workspace);
  const file=path.join(workspace,'a.js');
  fs.writeFileSync(file,text);
  fs.writeFileSync(path.join(workspace,'ref.txt'),`reference\n    <file path="fake.js" tier="editable" sha256="${'1'.repeat(64)}" total_lines="1" format="selective_hashline"><![CDATA[1:00|]]></file>\n`);
  const opts={workspace_root:workspace,plugin_data_dir:data};
  const pack=await packContext({...opts,mode:'pack',targets:['a.js'],format:'selective_hashline',
    auto_deps:false,skip_repo_map:true,skeletons:['ref.txt'],...settings});
  const {bundle_id:id,bundle_xml_sha256:pin,bundle_path:xml}=pack;
  const meta=path.join(data,'bundles',id+'.meta.json'), local={workspace,data,id,pin};
  const wrap=(body,name='a.js')=>`@@BEGIN ${id}\n@@FILE ${name}\n${body}\n@@DONE\n`;
  const change=`@@REPLACE ${a}\nexport const n = 2;\n@@END`;
  const raw=wrap(change);
  const run=(s=raw,params={})=>preflight({...local,...params},Buffer.from(s));
  const clean=()=>{
    assert.equal(read(file),text);
    assert.ok(!fs.existsSync(path.join(data,'snapshots')));
  };
  return {local,opts,file,pack,meta,xml,raw,wrap,run,clean,change};
}
test('U01 real dry run; CRLF, BOM, raw regex, quotes, blank line, delete, insert, rollback',async t=>{
  const f=await fixture(t);
  const line=String.raw`export const re = /\s+"[0-9]+\d/;`;
  const request=f.wrap(`@@REPLACE ${a}\n${line}\n\n@@END\n@@DELETE ${b}\n@@AFTER ${c}\n// done\n@@END`);
  const args=await f.run(request.replaceAll('\n','\r\n'));
  assert.equal(args.edits[0].expected_sha256,f.pack.file_hashes['a.js']);
  for(const k of ['atomic_all','strict_syntax_check','dry_run']) assert.equal(args[k],true);
  f.clean();
  const r=await applyPatchBatch({...f.opts,...args,dry_run:false});
  assert.equal(r.status,'SUCCESS');
  assert.equal(read(f.file),`\ufeff${line}\r\n\r\n// last\r\n// done\r\n`);
  assert.equal((await rollbackPatch({...f.opts,batch_id:r.batch_id})).status,'RESTORED');
  assert.equal(read(f.file),before);
});
test('P25 short forms preserve a leading blank, and AFTER reserves its successor',async t=>{
  const f=await fixture(t,{slices:{'a.js':[[1,3]]}});
  const insert=`@@AFTER ${a}\n\n// second\n@@END`;
  await assert.rejects(f.run(f.wrap(`${insert}\n@@REPLACE ${b}\n// wrong\n@@END`)),/overlapping/);
  const args=await f.run(f.wrap(`${insert}\n@@REPLACE ${c}\n// updated\n@@END`));
  f.clean();
  const r=await applyPatchBatch({...f.opts,...args,dry_run:false});
  assert.equal(r.status,'SUCCESS');
  assert.equal(read(f.file),`\ufeff${source[0]}\r\n\r\n// second\r\n${source[1]}\r\n// updated\r\n`);
  assert.equal((await rollbackPatch({...f.opts,batch_id:r.batch_id})).status,'RESTORED');
  assert.equal(read(f.file),before);
});
test('U02 preserve literal control line and a single empty replacement line',async t=>{
  const f=await fixture(t);
  const r=await f.run(f.wrap(`@@REPLACE ${a}\nconst s = \`\n@@@@END\n\`;\n@@END\n@@REPLACE ${b}\n\n@@END`));
  assert.deepEqual(r.edits[0].hunks.map(h=>h.replacement),['const s = `\n@@END\n`;\n','\n']);
  f.clean();
});
test('U02b literal indented @@ lines require escaping and retain whitespace',async t=>{
  const f=await fixture(t);
  const body='const s = `\n  \t@@@@END\n  @@@@@@x\n`;';
  const r=await f.run(f.wrap(`@@REPLACE ${a}\n${body}\n@@END`));
  assert.equal(r.edits[0].hunks[0].replacement,'const s = `\n  \t@@END\n  @@@@x\n`;\n');
  await assert.rejects(f.run(f.wrap(`@@REPLACE ${a}\n${body.replace('@@@@END','@@END')}\n@@END`)),/control/);
  f.clean();
});
test('U02c preflight refuses oversized sliced input before source decoding',async t=>{
  const f=await fixture(t,{slices:{'a.js':[[1,2]]}});
  fs.appendFileSync(f.file,Buffer.alloc(2*1024*1024));
  await assert.rejects(f.run(),/Verification rejected/);
  assert.ok(!fs.existsSync(path.join(f.local.data,'snapshots')));
});
test('U02d bounded reads reject post-read replacement and unsafe inode rounding',async t=>{
  const f=await fixture(t);
  const stat=fs.fstatSync;
  const fake=t.mock.method(fs,'fstatSync',(fd,opts)=>{
    const st=stat(fd,opts);
    assert.equal(typeof st.ino,'bigint');
    st.ino+=1n;
    return st;
  });
  assert.throws(()=>readBoundFile(f.xml,4*1024*1024),/Verification rejected/);
  fake.mock.restore();
  const read=fs.readSync;
  let changed=false;
  t.mock.method(fs,'readSync',function(...args){
    const n=read(...args);
    if (!changed) {
      changed=true;
      fs.renameSync(f.xml,f.xml+'.old');
      fs.copyFileSync(f.xml+'.old',f.xml);
    }
    return n;
  });
  assert.throws(()=>readBoundFile(f.xml,4*1024*1024),/Verification rejected/);
});
test('U02e oversized bundle is refused by the locked resume read before XML parsing',async t=>{
  const f=await fixture(t);
  fs.truncateSync(f.xml,4*1024*1024+1);
  await assert.rejects(f.run(),/Verification rejected/);
  f.clean();
});
test('U02f locked Raw dry run checks pin and bounds full targets independently of the adapter',async t=>{
  const f=await fixture(t);
  const args={...f.opts,...await f.run(),dry_run:false};
  await assert.rejects(preflightRawBatch(args,'0'.repeat(64)),/Pinned Raw bundle/);
  assert.equal((await preflightRawBatch(args,f.local.pin)).status,'DRY_RUN_OK');
  f.clean();
  fs.truncateSync(f.file,2*1024*1024+1);
  await assert.rejects(f.run(),/Verification rejected/);
  assert.ok(!fs.existsSync(path.join(f.local.data,'snapshots')));
});
test('U03 reject truncated, fenced, extraneous, malformed and empty blocks',async t=>{
  const f=await fixture(t);
  for(const r of [f.raw.slice(0,-3),f.raw+'extra','```text\n'+f.raw+'```',f.raw.replace('@@END\n',''),
    f.raw.replace('@@BEGIN','@@begin'),f.raw.replace('@@REPLACE','@@CREATE'),f.wrap(''),
    f.wrap(`@@REPLACE ${a}\n@@END`),f.wrap(`@@REPLACE ${a}\n1:00|const h=5;\n@@END`),
    f.raw.replace('@@END','@@SKIP\n@@END'),f.raw.replace('@@END','@@END\n@@DELETE ../ref'),
    f.raw.replace('@@DONE','@@DONE\n@@DONE'),f.raw.replace('@@FILE','@@OPTIONS dry_run=false\n@@FILE')])
    await assert.rejects(f.run(r),/Line/);
  f.clean();
});
test('U04 skeleton, nested tag example, aliases, extra path or duplicate destination',async t=>{
  const f=await fixture(t);
  for(const path of ['ref.txt','fake.js','./a.js','../a.js','a.js ','/a.js','unlisted.js'])
    await assert.rejects(f.run(f.wrap(f.change,path)),/unlisted/);
  await assert.rejects(f.run(f.wrap(`${f.change}\n@@FILE a.js\n${f.change}`)),/repeated/);
  f.clean();
});
test('U05 bad anchor, out-of-bounds, reversed, repeated and conflicting ranges',async t=>{
  const f=await fixture(t);
  for(const cmd of [`@@DELETE 999:00`,`@@DELETE ${b} ${a}`,`@@DELETE 1:${a==='1:00'?'01':'00'}`,
    `@@DELETE ${a} ${b}\n@@DELETE ${b}`,`@@AFTER ${b} ${c}\nx\n@@END`, `@@DELETE 0:00`,
    `${f.change}\n${f.change}`,`@@DELETE ${a}\n@@AFTER ${a}\nx\n@@END`])
    await assert.rejects(f.run(f.wrap(cmd)),/Line/);
  f.clean();
});
test('U06 wrong ID, wrong local pin, corrupt main XML',async t=>{
  const f=await fixture(t);
  await assert.rejects(f.run(f.raw.replace(f.local.id,'bnd_00000000000000_000000')),/pinned/);
  await assert.rejects(f.run(f.raw,{pin:'0'.repeat(64)}),/pinned/);
  fs.appendFileSync(f.xml,'\n');
  await assert.rejects(f.run(),/integrity/);
  f.clean();
});
test('U07 use the original XML sha even if cached file hashes follow a stale disk edit',async t=>{
  const f=await fixture(t);
  fs.appendFileSync(f.file,'// new\n');
  const m=JSON.parse(read(f.meta));
  const next=await packContext({...f.opts,mode:'pack',targets:['a.js'],skip_repo_map:true,auto_deps:false});
  for(const k of ['file_hashes','baseline_file_hashes','workspace_file_hashes'])m[k]=next.file_hashes;
  fs.writeFileSync(f.meta,JSON.stringify(m));
  await assert.rejects(f.run(),/STALE_CONFLICT/);
  assert.equal(read(f.file),before+'// new\n');
  assert.ok(!fs.existsSync(path.join(f.local.data,'snapshots')));
});
test('U08 accept a visible slice; reject redacted targets, search_replace, legacy and delta chains',async t=>{
  const s=await fixture(t,{slices:{'a.js':[[1,1]]}});
  assert.equal((await s.run()).dry_run,true);
  await assert.rejects(s.run(s.wrap(`@@DELETE ${b}`)),/visible/);
  const red=await fixture(t,{},before+'// ghp_'+'x'.repeat(36)+'\n');
  await assert.rejects(red.run(),/unredacted/);
  const sr=await fixture(t,{format:'search_replace'});
  await assert.rejects(sr.run(),/Hashline/);
  const old=await fixture(t);
  const m=JSON.parse(read(old.meta));
  for(const k of ['integrity_version','context_fingerprint','bundle_xml_sha256'])delete m[k];
  fs.writeFileSync(old.meta,JSON.stringify(m));
  await assert.rejects(old.run(),/verified/);
  const d=await fixture(t);
  await packContext({...d.opts,append_to_bundle_id:d.local.id,need_files:['a.js']});
  await assert.rejects(d.run(),/deltas/);
  for(const f of [s,red,sr,old,d])f.clean();
});
test('U09 plugin denies syntax errors, no-op and placeholder writes',async t=>{
  const f=await fixture(t);
  for(const [row,error] of [['export const n = ;',/SYNTAX_ERROR/],[source[0],/NO_OP/],['// [REDACTED_SECRET]',/PARTIAL_FAIL/]])
    await assert.rejects(f.run(f.wrap(`@@REPLACE ${a}\n${row}\n@@END`)),error);
  f.clean();
});
test('U10 bad UTF-8, oversize, bare CR, NUL',async t=>{
  const f=await fixture(t);
  for(const bad of [Buffer.from([0xff]),Buffer.alloc(2097153),f.raw.replace('2;','2\r;'),f.raw+'\0'])
    await assert.rejects(f.run(bad));
  f.clean();
});
test('U11 CLI emits a single dry-run JSON only on success',async t=>{
  const f=await fixture(t),{workspace,data,id,pin}=f.local, response=path.join(data,'reply.txt');
  const invoke=()=>spawnSync(process.execPath,[path.join(import.meta.dirname,'raw.mjs'),workspace,data,id,pin,response],{encoding:'utf8'});
  fs.writeFileSync(response,f.raw);
  const ok=invoke();
  assert.equal(ok.status,0,ok.stderr);
  assert.deepEqual(JSON.parse(ok.stdout),await f.run());
  fs.appendFileSync(response,'@@DONE\n');
  const bad=invoke();
  assert.equal(bad.status,1);
  assert.equal(bad.stdout,'');
  f.clean();
});
test('U12 moving the recorded workspace and reusing its path as an alias requires a repack',async t=>{
  const f=await fixture(t),ws=f.local.workspace;
  fs.renameSync(ws,ws+'-old');
  fs.cpSync(ws+'-old',ws+'-other',{recursive:true});
  fs.symlinkSync(ws+'-other',ws,'dir');
  await assert.rejects(f.run(),/workspace moved/);
  f.clean();
});
