import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { preflight, preflightReplica } from './raw.mjs';
import { packContext } from '../server/lib/packer.mjs';
import { lineHash2 } from '../server/lib/hashline.mjs';

const first = 'const n = 1;';
const anchor = `1:${lineHash2(first)}`;
const block = (name, n) => `@@FILE ${name}\n@@REPLACE ${anchor}\nconst n = ${n};\n@@END`;
const body = block('a.js', 2);
const reply = (id, edit = body) => Buffer.from(`@@BEGIN ${id}\n${edit}\n@@DONE\n`);

function temp(t) {
  const root = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'replica-')));
  t.after(() => fs.rmSync(root, {recursive:true, force:true}));
  return root;
}

async function pack(root, name, hidden = 1, ranges = [[1,1]]) {
  const workspace = path.join(root, name), data = path.join(root, `${name}-data`);
  fs.mkdirSync(workspace);
  fs.writeFileSync(path.join(workspace, 'a.js'), `${first}\nconst limit = ${hidden};\n`);
  fs.writeFileSync(path.join(workspace, 'b.js'), `${first}\n// tail\n`);
  const result = await packContext({
    mode:'pack', workspace_root:workspace, plugin_data_dir:data, targets:['a.js','b.js'],
    slices:{'a.js':ranges}, format:'selective_hashline', auto_deps:false, skip_repo_map:true,
  });
  return {workspace,data,id:result.bundle_id,pin:result.bundle_xml_sha256};
}

function disk({workspace, data}) {
  const files = [workspace, path.join(data, 'bundles')];
  assert.ok(!fs.existsSync(path.join(data,'snapshots')));
  return files.map(dir => fs.readdirSync(dir).sort().map(name => {
    const p = path.join(dir, name);
    return [name,fs.statSync(p).mode,fs.readFileSync(p)];
  }));
}

async function pair(t) {
  const root = temp(t);
  const a = await pack(root, 'app'), b = await pack(root, 'app-copy');
  const original = [disk(a),disk(b)];
  return {root,a,b,clean:()=>assert.deepEqual([disk(a),disk(b)],original)};
}

test('R01 sibling roots: return exactly the replica dry request, preserving order and policy', async t => {
  const {a,b,clean} = await pair(t);
  const edits = block('b.js',3)+'\n'+body;
  const expected = await preflight(b,reply(b.id,edits));
  const result = await preflightReplica(a,b,reply(a.id,edits));
  assert.deepEqual(result,expected);
  assert.deepEqual(result.edits.map(e=>e.path),['b.js','a.js']);
  assert.equal(result.bundle_id,b.id);
  assert.equal(result.workspace_root,b.workspace);
  for (const k of ['dry_run','atomic_all','strict_syntax_check']) assert.equal(result[k],true);
  clean();
});

test('R02 two independent passes with unequal hidden bytes are not a match', async t => {
  const root = temp(t), a = await pack(root,'app'), b = await pack(root,'copy',2);
  const before = [disk(a),disk(b)];
  const x = await preflight(a,reply(a.id)), y = await preflight(b,reply(b.id));
  assert.deepEqual(x.edits[0].hunks,y.edits[0].hunks);
  assert.notEqual(x.edits[0].expected_sha256,y.edits[0].expected_sha256);
  await assert.rejects(preflightReplica(a,b,reply(a.id)),{message:'Replica preflight request did not match source'});
  assert.deepEqual([disk(a),disk(b)],before);
});

test('R03 compare raw bytes before decoding: BOM, CRLF, offsets, repeated ID and UTF-8', async t => {
  const {a,b,clean} = await pair(t);
  const edit = body.replace('2;',`2; // \u96ea @@BEGIN ${a.id} ${a.id}`);
  const seen = [];
  // The parser normalizes CRLF and drops a BOM, so returned hunks cannot prove byte preservation.
  const decode = TextDecoder.prototype.decode;
  t.mock.method(TextDecoder.prototype,'decode',function (buf,...rest) {
    if (Buffer.isBuffer(buf) && [0,3].includes(buf.indexOf('@@BEGIN '))) seen.push(Buffer.from(buf));
    return decode.call(this,buf,...rest);
  });
  for (const bom of ['', '\ufeff']) for (const eol of ['\n','\r\n']) {
    const bytes = id => Buffer.from(bom+reply(id,edit).toString().trimEnd().replaceAll('\n',eol));
    const original = bytes(a.id);
    const backing = Buffer.concat([Buffer.alloc(7,0x42),original,Buffer.alloc(3,0x43)]);
    const copy = Buffer.from(backing);
    seen.length = 0;
    const result = await preflightReplica(a,b,backing.subarray(7,-3));
    assert.deepEqual(seen,[original,bytes(b.id)]);
    assert.deepEqual(backing,copy);
    assert.ok(result.edits[0].hunks[0].replacement.includes(`@@BEGIN ${a.id} ${a.id}`));
  }
  clean();
});

test('R04 mutating caller bytes immediately after invocation cannot change either pass', async t => {
  const {a,b,clean} = await pair(t);
  const bytes = reply(a.id);
  const pending = preflightReplica(a,b,bytes);
  bytes.fill(0);
  assert.deepEqual(await pending,await preflight(b,reply(b.id)));
  assert.ok(bytes.every(n=>n===0));
  clean();
});

test('R05 all six directory pairs: equal and nested in either direction, including ..named', async t => {
  const {root,a,b,clean} = await pair(t);
  const dirs = [a.workspace,a.data,b.workspace,b.data];
  const run = ([workspace,data,w,d]) => preflightReplica({...a,workspace,data},{...b,workspace:w,data:d},reply(a.id));
  const parent = path.join(root,'other'), child = path.join(parent,'..named');
  fs.mkdirSync(child,{recursive:true});
  for (let i=0; i<4; i++) for (let j=i+1; j<4; j++) {
    for (const [x,y] of [[parent,parent],[parent,child],[child,parent]]) {
      const d = [...dirs];
      d[i]=x; d[j]=y;
      await assert.rejects(run(d),/disjoint canonical directories/);
    }
  }
  clean();
});

test('R06 canonical symlink aliases, regular files and duplicate bundle IDs are refused', async t => {
  const {root,a,b,clean} = await pair(t);
  const link = path.join(root,'alias');
  fs.symlinkSync(a.workspace,link,'dir');
  await assert.rejects(preflightReplica(a,{...b,workspace:link},reply(a.id)),/disjoint/);
  await assert.rejects(preflightReplica(a,{...b,data:path.join(root,'app','a.js')},reply(a.id)),/canonical directories/);
  await assert.rejects(preflightReplica(a,{...b,id:a.id},reply(a.id)),/distinct/);
  assert.deepEqual(await preflightReplica({...a,workspace:link},b,reply(a.id)),await preflight(b,reply(b.id)));
  clean();
});

test('R07 invalid bytes fail first; the 2 MiB boundary is inclusive', async t => {
  const {a,b,clean} = await pair(t);
  const limit = 2*1024*1024;
  for (const input of [null, 'text', new Uint8Array(1), Buffer.alloc(limit+1)]) {
    await assert.rejects(preflightReplica(null,null,input), /Expected a UTF-8 reply/);
  }
  await assert.rejects(preflightReplica(a,b,Buffer.alloc(limit,0x61)), /Line 1: expected the pinned bundle ID/);
  clean();
});

test('R08 source failure wins before reading a replica bundle; each pin is checked independently', async t => {
  const {a,b,clean} = await pair(t);
  const bad = f => ({...f,pin:'0'.repeat(64)});
  // The verified bundle reader passes an fd, not a path, to readFileSync.
  const open = fs.openSync;
  let reads = 0;
  t.mock.method(fs,'openSync',function (file,...args) {
    if (typeof file==='string' && file.startsWith(path.join(b.data,'bundles')+path.sep)) reads++;
    return open.call(this,file,...args);
  });
  await assert.rejects(preflightReplica(a,bad(b),reply(b.id)), /Line 1: expected the pinned bundle ID/);
  await assert.rejects(preflightReplica(bad(a),b,reply(a.id)),/Need the pinned/);
  assert.equal(reads,0);
  await assert.rejects(preflightReplica(a,bad(b),reply(a.id)),/Need the pinned/);
  assert.ok(reads>0);
  clean();
});

test('R09 a replica granting a different window cannot use the source grant', async t => {
  const root = temp(t), a = await pack(root,'original'), b = await pack(root,'copy',1,[[2,2]]);
  const before = [disk(a),disk(b)];
  await preflight(a,reply(a.id));
  await assert.rejects(preflightReplica(a,b,reply(a.id)),/Anchor not visible/);
  assert.deepEqual([disk(a),disk(b)],before);
});

test('R10 an external save on either side after packing is not accepted or overwritten', async t => {
  const {a,b} = await pair(t);
  for (const f of [a,b]) {
    const p = path.join(f.workspace,'b.js'), old = fs.readFileSync(p);
    fs.appendFileSync(p,'// external\n');
    const before = [disk(a),disk(b)];
    await assert.rejects(preflightReplica(a,b,reply(a.id,block('b.js',3))),/STALE_CONFLICT/);
    assert.deepEqual([disk(a),disk(b)],before);
    fs.writeFileSync(p,old);
  }
});

test('R11 scope is edited requests, not a guarantee about other files', async t => {
  const {a,b} = await pair(t);
  fs.appendFileSync(path.join(b.workspace,'b.js'),'// unrelated change\n');
  const before = [disk(a),disk(b)];
  assert.deepEqual(await preflightReplica(a,b,reply(a.id)),await preflight(b,reply(b.id)));
  assert.deepEqual([disk(a),disk(b)],before);
});

test('R12 reject a canonical data path that would fall back to host storage, on either side', async t => {
  const root = temp(t), a = await pack(root,'app');
  const previous = process.env.PLUGIN_DATA_DIR;
  process.env.PLUGIN_DATA_DIR = a.data;
  try {
    const data = path.join(root,'${PLUGIN_DATA}','replica');
    fs.mkdirSync(data,{recursive:true});
    const alias = path.join(root,'copy-data');
    fs.symlinkSync(data,alias,'dir');
    const workspace = path.join(root,'copy');
    fs.cpSync(a.workspace,workspace,{recursive:true});
    const result = await packContext({
      mode:'pack', workspace_root:workspace, plugin_data_dir:data, targets:['a.js','b.js'],
      slices:{'a.js':[[1,1]]}, format:'selective_hashline', auto_deps:false, skip_repo_map:true,
    });
    assert.equal(path.dirname(result.bundle_path),path.join(a.data,'bundles'));
    const b = {workspace,data:alias,id:result.bundle_id,pin:result.bundle_xml_sha256};
    const before = disk(a);
    for (const [source,replica] of [[a,b],[b,a]]) {
      await assert.rejects(preflightReplica(source,replica,reply(source.id)),/explicit data directories/);
    }
    assert.deepEqual(disk(a),before);
    assert.deepEqual(fs.readdirSync(data),[]);
  } finally {
    if (previous===undefined) delete process.env.PLUGIN_DATA_DIR;
    else process.env.PLUGIN_DATA_DIR = previous;
  }
});
