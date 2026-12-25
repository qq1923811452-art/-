import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import {spawnSync} from 'node:child_process';
import {fileURLToPath} from 'node:url';
import {verifyReplica} from './verify.mjs';
import {runnerSkipReason} from './replica-runner.mjs';
import {packContext} from '../server/lib/packer.mjs';
import {lineHash2} from '../server/lib/hashline.mjs';
import {sha256Buffer as sha} from '../server/lib/paths.mjs';

const first = 'export const n = 1;';
const original = `${first}\n// adjacent\n// hidden\n// final\n`;
const replacement = `@@REPLACE 1:${lineHash2(first)}\nexport const n = 2;\n@@END`;
const success = `import test from 'node:test';
import assert from 'node:assert/strict';
import {n} from './lib/n.mjs';
test('value', () => assert.equal(n,2));`;
const supportsRunner = !runnerSkipReason;
const live = (name,fn)=>test(name,{skip:runnerSkipReason},fn);
const before = filepath => sha(fs.readFileSync(filepath));

function snapshot(root) {
  return fs.readdirSync(root, {recursive:true}).sort().map(rel => {
    const file = path.join(root,rel), st = fs.lstatSync(file);
    return [rel, st.mode, st.isFile() ? before(file) : 'dir'];
  });
}

async function fixture(t, body = success, options = {}) {
  const temp = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'verify-case-')));
  const workspace = path.join(temp,'app'), data = path.join(temp,'data');
  const prev = process.env.TMPDIR;
  process.env.TMPDIR = temp;
  t.after(() => {
    if (prev == null) delete process.env.TMPDIR;
    else process.env.TMPDIR = prev;
    const leftovers = fs.readdirSync(temp).filter(name => name.startsWith('oneshot-verify-'));
    fs.rmSync(temp,{recursive:true, force:true});
    assert.deepEqual(leftovers, []);
  });
  function add(rel, text) {
    const file = path.join(workspace, rel);
    fs.mkdirSync(path.dirname(file),{recursive:true});
    fs.writeFileSync(file,text);
    return {path:rel, sha256:before(file)};
  }
  add('lib/n.mjs', original);
  add('b.mjs', first + '\n');
  add('ignored.txt','do not copy');
  const tests = [add('n.test.mjs', body)];
  const packed = await packContext({
    mode:'pack', workspace_root:workspace, plugin_data_dir:data, auto_deps:false,
    skip_repo_map:true, targets:['lib/n.mjs','b.mjs'], format:'selective_hashline',
    slices:{'lib/n.mjs':[[1,1],[2,2],[4,4]]}, ...options,
  });
  const source = {workspace, data, id:packed.bundle_id, pin:packed.bundle_xml_sha256};
  const reply = (edit = replacement, name = 'lib/n.mjs') =>
    Buffer.from(`@@BEGIN ${source.id}\n@@FILE ${name}\n${edit}\n@@DONE\n`);
  const plan = {source,tests}, bytes = reply();
  const approve = () => verifyReplica(plan,bytes,sha(bytes));
  const disk = () => [snapshot(workspace), snapshot(path.join(data,'bundles')), fs.existsSync(path.join(data,'snapshots'))];
  return {workspace, data, temp, plan, bytes, reply, approve, add, disk};
}

test('V01 default only stages edits, including multiple targets, without invoking tests', async t => {
  const {plan,reply,disk} = await fixture(t, 'throw new Error("must not run");');
  const initial = disk();
  const bytes = reply(`${replacement}\n@@FILE b.mjs\n${replacement}`);
  assert.deepEqual(await verifyReplica(plan, bytes),{stage:'APPLY', status:'STAGED_ONLY', changed:2});
  assert.deepEqual(disk(), initial);
});

live('V02 exact approval runs copied tests on patched code with explicit support only', async t => {
  const {plan,add,disk,approve} = await fixture(t, `${success}
import fs from 'node:fs';
import {extra} from './support/extra.mjs';
test('support',()=>assert.equal(extra,3));
test('files',()=>assert.deepEqual(fs.readdirSync('.').sort(),['b.mjs','lib','n.test.mjs','second.test.mjs','support']));
test('private',()=>{
  assert.equal(process.env.NODE_OPTIONS,undefined);
  assert.equal(process.env.PATH,undefined);
  assert.equal(process.env.TEST_PRIVATE_CANARY,undefined);
  assert.equal(process.permission.has('net'),false);
  assert.equal(process.permission.has('child'),false);
  assert.equal(process.permission.has('fs.read', process.cwd()+'/../data'),false);
  assert.throws(()=>fs.writeFileSync('lib/n.mjs','oops'), {code:'ERR_ACCESS_DENIED'});
});`);
  plan.support = [add('support/extra.mjs','export const extra = 3;\n')];
  plan.tests.push(add('second.test.mjs',success));
  const initial = disk();
  const old = process.env.TEST_PRIVATE_CANARY;
  process.env.TEST_PRIVATE_CANARY = 'parent-only';
  try {
    assert.deepEqual(await approve(),{stage:'TEST',status:'PASS',passed:5,test_files:2,changed:1});
  } finally {
    if (old === undefined) delete process.env.TEST_PRIVATE_CANARY;
    else process.env.TEST_PRIVATE_CANARY = old;
  }
  assert.deepEqual(disk(),initial);
});

test('V03 wrong approval, unknown command keys and unpinned test requests cannot execute', async t => {
  const {plan,bytes} = await fixture(t);
  for (const bad of [{...plan,command:'true'}, {...plan,tests:[]}, {...plan,tests:[{path:'n.test.mjs'}]},
    {...plan,approvedReplySha256:sha(bytes)}, {...plan,timeoutMs:0}]) {
    assert.equal((await verifyReplica(bad,bytes,sha(bytes))).stage,'PLAN');
  }
  assert.deepEqual(await verifyReplica(plan,bytes,'0'.repeat(64)), {stage:'PLAN',status:'REJECTED'});
});

test('V04 disjoint, explicit data paths and an original verified XML pin are mandatory', async t => {
  const {workspace,plan,bytes} = await fixture(t);
  const literal = path.join(path.dirname(workspace),'${PLUGIN_DATA}');
  fs.mkdirSync(literal);
  for (const data of [workspace, path.dirname(workspace), path.join(workspace,'lib'), literal]) {
    assert.equal((await verifyReplica({source:{...plan.source,data}},bytes)).stage, 'PLAN');
  }
  plan.source.pin = '1'.repeat(64);
  assert.equal((await verifyReplica(plan,bytes)).stage,'BINDING');
  assert.deepEqual(fs.readdirSync(literal),[]);
});

test('V05 unlisted, duplicate, traversal, hidden, secret and special file inputs fail closed', async t => {
  const {workspace,plan,bytes,add} = await fixture(t);
  const outside = add('outside.txt','safe');
  fs.symlinkSync('outside.txt',path.join(workspace,'link.txt'));
  fs.symlinkSync('lib',path.join(workspace,'dir'));
  for (const name of ['../outside.txt','/outside.txt','link.txt','dir/n.mjs','lib',
    'node_modules/a.txt','n.test.mjs','lib/n.mjs','B.mjs','missing.txt']) {
    plan.support = [{...outside,path:name}];
    assert.deepEqual(await verifyReplica(plan,bytes),{stage:'COPY',status:'REJECTED'});
  }
  for (const [file,content] of [['.env','safe'],['credentials.json','{}'],['bin.txt','\0'],
    ['long.txt',Buffer.alloc(2*1024*1024+1,97)],['a.txt','ghp_'+'A'.repeat(36)]]) {
    plan.support = [add(file,content)];
    assert.equal((await verifyReplica(plan,bytes)).stage,'COPY',file);
  }
});

test('V05b hard links are rejected on filesystems supporting them', async t => {
  const {workspace,plan,bytes,add} = await fixture(t);
  const original = add('regular.txt','ok');
  try { fs.linkSync(path.join(workspace,'regular.txt'),path.join(workspace,'hard.txt')); }
  catch (err) {
    if (process.env.ONESHOT_REQUIRE_HARDLINKS !== '1' && ['EACCES','EPERM','ENOTSUP'].includes(err.code)) {
      return t.skip(`link: ${err.code}`);
    }
    throw err;
  }
  plan.support = [{...original,path:'hard.txt'}];
  assert.deepEqual(await verifyReplica(plan,bytes),{stage:'COPY',status:'REJECTED'});
});

test('V06 hidden saves, changes to unedited grants, and changes to pinned tests block copying', async t => {
  const {plan,bytes,add} = await fixture(t);
  for (const [file_index,[file, prior]] of [['lib/n.mjs',original], ['b.mjs',first+'\n'], ['n.test.mjs',success]].entries()) {
    add(file,prior.replace('hidden','changed')+'// changed\n');
    assert.deepEqual(await verifyReplica(plan,bytes),{stage:'COPY',status:'STALE_CONFLICT',file_index});
    add(file,prior);
  }
});

test('V07 adjacent slices stay separate; hidden lines, changed headers and test edits remain forbidden', async t => {
  const {plan,bytes,reply,disk} = await fixture(t);
  const initial = disk();
  for (const bad of [
    reply(replacement.replace('@@REPLACE 1:',`@@REPLACE 3:`)),
    reply(`@@REPLACE 1:${lineHash2(first)} 2:${lineHash2('// adjacent')}\n// no\n@@END`),
    reply(`@@REPLACE 3:${lineHash2('// hidden')}\n// no\n@@END`),
    reply(replacement,'n.test.mjs'), Buffer.concat([bytes,Buffer.from('tail')]),
    Buffer.from(' '+bytes), reply(`@@AFTER 1:${lineHash2(first)}\n// no\n@@END`),
  ]) {
    const result = await verifyReplica(plan,bad);
    assert.ok(Number.isSafeInteger(result.reply_line) && result.reply_line > 0);
    assert.deepEqual(result,{stage:'PREFLIGHT',status:'REJECTED',reply_line:result.reply_line});
  }
  assert.deepEqual(disk(), initial);
});

test('V08 syntax receipt keeps only safe coordinates; no project tests run', async t => {
  const {plan,reply,disk} = await fixture(t);
  const initial = disk();
  const bad = reply(replacement.replace('= 2;', '= ; // DO_NOT_ECHO'));
  const out = await verifyReplica(plan,bad,sha(bad));
  assert.deepEqual(out,{stage:'PREFLIGHT',status:'SYNTAX_ERROR',entry:0,line:1,column:16});
  assert.deepEqual(disk(),initial);
});

test('V09 missing parser coverage is not a test pass', async t => {
  const {plan,reply} = await fixture(t,success,{targets:['ignored.txt'],slices:undefined});
  const bytes = reply(`@@REPLACE 1:${lineHash2('do not copy')}\nchanged\n@@END`,'ignored.txt');
  assert.deepEqual(await verifyReplica(plan,bytes,sha(bytes)),
    {stage:'SYNTAX',status:'SYNTAX_UNVERIFIED',entry:0,reason:'unsupported_language'});
});

live('V10 an assertion failure returns a numeric location, not names, paths, logs or fake TAP', async t => {
  const {plan,approve,add,disk} = await fixture(t);
  plan.tests.push(add('hidden.test.mjs',`import test from 'node:test';
test('DO_NOT_ECHO',()=>{ console.log('ok 1'); console.error('secret'); throw Error(process.cwd()); });`));
  const initial = disk();
  const result = await approve();
  assert.deepEqual(result,{stage:'TEST',status:'TEST_FAILED',test_index:1,prior_passed:1,changed:1,
    tests:1, passed:0, failed:1, skipped:0, todo:0, cancelled:0, line:2, column:1});
  assert.deepEqual(disk(),initial);
});

live('V11 no registered tests, skips, mixed coverage and TODOs are not passes', async t => {
  const {plan,add,approve} = await fixture(t);
  for (const body of ['', 'test.skip("x",()=>{});','test("ok",()=>{});test.todo("x");']) {
    plan.tests = [add('n.test.mjs',`import test from 'node:test'; ${body}`)];
    const result = await approve();
    assert.equal(result.status,'TEST_INCOMPLETE');
    if (body === '') assert.equal(result.passed,0);
  }
});

live('V12 early exit, bad report and stdout/stderr flood fail closed', async t => {
  const {plan,approve,add} = await fixture(t);
  for (const [body,status] of [['process.exit(0)','TEST_CRASH'],
    [`import fs from 'node:fs';fs.writeSync(3,'bad');`,'TEST_CRASH'],
    [`process.stderr.write('Z'.repeat(65537));`,'TEST_OUTPUT_LIMIT']]) {
    plan.tests = [add('n.test.mjs',body)];
    assert.equal((await approve()).status,status);
  }
});

live('V13 timeout kills a busy test and the replica is cleaned', async t => {
  const {plan,approve} = await fixture(t,`import test from 'node:test';test('hang',()=>{while(true){}});`);
  plan.timeoutMs = 400;
  assert.equal((await approve()).status,'TEST_TIMEOUT');
});

test('V14 a save after copying invalidates the receipt, without reverting the save', async t => {
  const {workspace,plan,bytes} = await fixture(t);
  const saved = '/* external change */';
  const target = path.join(workspace,'n.test.mjs');
  const write = fs.writeFileSync;
  let changed = false;
  t.mock.method(fs,'writeFileSync',function(file,...args) {
    const result = write(file,...args);
    if (!changed && String(file).endsWith('n.test.mjs') && file !== target) {
      changed = true;
      write(target,saved);
    }
    return result;
  });
  assert.deepEqual(await verifyReplica(plan,bytes),{stage:'RECHECK',status:'SOURCE_CHANGED'});
  assert.equal(fs.readFileSync(target,'utf8'),saved);
});

test('V15 snapshot mutable plan and bytes before the first await', async t => {
  const {plan,bytes} = await fixture(t);
  const pending = verifyReplica(plan,bytes);
  plan.source.id = 'invalid';
  plan.tests[0].path = '../outside.txt';
  bytes.fill(0);
  assert.equal((await pending).status,'STAGED_ONLY');
});

test('V16 CLI has distinct non-pass exit codes; raw errors never reach stdout or stderr', async t => {
  const {plan,bytes,temp} = await fixture(t);
  fs.writeFileSync(path.join(temp,'plan.json'),JSON.stringify(plan));
  fs.writeFileSync(path.join(temp,'reply.txt'),bytes);
  const cli = fileURLToPath(new URL('./verify.mjs',import.meta.url));
  const check = (args, code, status) => {
    const p = spawnSync(process.execPath,[cli,...args],{cwd:temp,encoding:'utf8'});
    assert.equal(p.status,code,p.stderr || p.error?.message);
    assert.equal(p.stderr,'');
    assert.equal(JSON.parse(p.stdout).status,status);
    assert.ok(!p.stdout.includes(temp));
  };
  check(['plan.json','reply.txt'],2,'STAGED_ONLY');
  check(['plan.json','reply.txt','--reviewed','0'.repeat(64)],1,'REJECTED');
  check(['missing.private','reply.txt'],1,'REJECTED');
  if (supportsRunner) check(['plan.json','reply.txt','--reviewed',sha(bytes)],0,'PASS');
});

test('V17 missing permission features never fall back to an unrestricted child', async t => {
  const {approve} = await fixture(t);
  const prior = Object.getOwnPropertyDescriptor(process,'allowedNodeEnvironmentFlags');
  try {
    Object.defineProperty(process,'allowedNodeEnvironmentFlags',{value:new Set(),configurable:true});
    assert.deepEqual(await approve(),{stage:'TEST',status:'TEST_UNAVAILABLE',changed:1});
  } finally {
    Object.defineProperty(process,'allowedNodeEnvironmentFlags',prior);
  }
});

test('V18 a subsequent delta cannot silently expand the copied file set', async t => {
  const {plan,bytes,workspace,data,disk} = await fixture(t);
  await packContext({workspace_root:workspace,plugin_data_dir:data,append_to_bundle_id:plan.source.id,
    need_files:['ignored.txt'],format:'selective_hashline',skip_repo_map:true,auto_deps:false});
  const initial = disk();
  assert.deepEqual(await verifyReplica(plan,bytes),{stage:'BINDING',status:'REJECTED'});
  assert.deepEqual(disk(),initial);
});
