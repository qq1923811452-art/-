// Trusted local orchestration only. No source commit and no command from the reply.
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import {isDeepStrictEqual} from 'node:util';
import {readFile} from './bound-file.mjs';
export {readFile};
import {preflightReplica} from './raw.mjs';
import {runReviewedTests} from './replica-runner.mjs';
import {applyPatchBatch} from '../server/lib/applier.mjs';
import {packContext,resumeRawBundle} from '../server/lib/packer.mjs';
import {readMainGrants} from '../server/lib/visible-grants.mjs';
import {assertNotSymlinkTarget, isMainModule, isPrivateStoragePath, resolveInsideWorkspace, sha256Buffer} from '../server/lib/paths.mjs';
import {isBlockedSecretFile, redactSecrets} from '../server/lib/secrets.mjs';

const MiB = 1024 * 1024;
const decoder = new TextDecoder('utf-8', {fatal:true});
const hash = s => typeof s === 'string' && /^[0-9a-f]{64}$/.test(s);
const check = condition => { if (!condition) throw new Error('Verification rejected'); };
class Refusal extends Error {
  constructor(status, details) {
    super(status);
    this.receipt = {status, ...details};
  }
}
const only = (obj, keys) => check(obj && Object.getPrototypeOf(obj) === Object.prototype &&
  Object.keys(obj).every(k => keys.includes(k)));
const inside = (a,b) => {
  const rel = path.relative(a,b);
  return !path.isAbsolute(rel) && rel !== '..' && !rel.startsWith('..' + path.sep);
};

export function localPlan(input, reply, approval) {
  const plan = structuredClone(input);
  only(plan, ['source', 'tests', 'support', 'timeoutMs']);
  const {source, tests = [], support = [], timeoutMs = 10000} = plan;
  only(source, ['workspace', 'data', 'id', 'pin']);
  check(typeof source.id === 'string' && /^bnd_\d{14}_[0-9a-f]{6}$/.test(source.id) && hash(source.pin));
  check(Array.isArray(tests) && tests.length <= 8 && Array.isArray(support) && support.length < 128);
  for (const item of [...tests, ...support]) {
    only(item, tests.includes(item) ? ['path', 'sha256', 'public_hint'] : ['path', 'sha256']);
    check(typeof item.path === 'string' && hash(item.sha256));
    if (item.public_hint !== undefined) {
      const hint = item.public_hint;
      check(typeof hint === 'string' && hint.length <= 256 && !/[\p{Cc}\p{Cs}\uFFFE\uFFFF]/u.test(hint) &&
        !redactSecrets(hint).redacted);
    }
  }
  check(tests.every(t => t.path.endsWith('.test.mjs')));
  check(Number.isSafeInteger(timeoutMs) && timeoutMs >= 100 && timeoutMs <= 60000);
  check(approval === undefined || (tests.length && hash(approval) && sha256Buffer(reply) === approval));
  for (const k of ['workspace', 'data']) {
    check(typeof source[k] === 'string' && path.isAbsolute(source[k]));
    source[k] = fs.realpathSync(source[k]);
    check(fs.lstatSync(source[k]).isDirectory());
  }
  const tmp = fs.realpathSync(os.tmpdir());
  const {workspace, data} = source;
  check(!inside(workspace,data) && !inside(data,workspace) && !inside(workspace,tmp) && !inside(data,tmp));
  check(![data,tmp].some(dir => dir.includes('${PLUGIN_DATA}')));
  check([data,tmp].every(isPrivateStoragePath));
  return {source, tests, support, timeoutMs, tmp};
}

function readTextFile(root, rel) {
  const file = resolveInsideWorkspace(root, rel);
  assertNotSymlinkTarget(root, file);
  const bytes = readFile(file, 2 * MiB);
  check(!bytes.includes(0) && !redactSecrets(decoder.decode(bytes)).redacted);
  return bytes;
}

async function pinnedGrants(source) {
  const current = await resumeRawBundle({workspace_root:source.workspace,
    plugin_data_dir:source.data, bundle_id:source.id});
  check(current.integrity_status === 'verified' && current.bundle.xml_sha256 === source.pin &&
    current.deltas.every(d => d.repair_ticket) && current.edit_format === 'selective_hashline');
  const xml = readFile(current.bundle_path, 4 * MiB);
  check(sha256Buffer(xml) === source.pin);
  const grants = readMainGrants(decoder.decode(xml), source.workspace);
  check(grants.size && [...grants.values()].every(g => g.anchors));
  return grants;
}

function manifest(grants, extra) {
  check(grants.size + extra.length <= 128);
  const files = new Map(), seen = new Set();
  function add(rel, digest) {
    const parts = rel.split('/');
    check(rel.length <= 512 && parts.every(p => p && !p.startsWith('.') &&
      !/[\\:*?"<>|\x00-\x1f]/.test(p) && !/[ .]$/.test(p) && p.toLowerCase() !== 'node_modules'));
    check(!isBlockedSecretFile(rel) && !seen.has(rel.toLowerCase()));
    seen.add(rel.toLowerCase());
    files.set(rel, digest);
  }
  for (const [rel, g] of grants) add(rel, g.sha);
  for (const item of extra) add(item.path, item.sha256);
  return files;
}

// Bind only explicitly named local fixtures. Never discover or execute project scripts here.
export async function planWithTests(source, tests, support = []) {
  const plan = localPlan({source, tests:tests.map(path=>({path,sha256:'0'.repeat(64)})),
    support:support.map(path=>({path,sha256:'0'.repeat(64)}))});
  check(plan.tests.length);
  const grants = await pinnedGrants(plan.source);
  const extra = [...plan.tests,...plan.support];
  manifest(grants, extra);
  for (const item of extra) item.sha256 = sha256Buffer(readTextFile(plan.source.workspace,item.path));
  await checkedRetryGrants(plan);
  return {source:plan.source,tests:plan.tests,support:plan.support,timeoutMs:plan.timeoutMs};
}

function checkFiles(root, files, destination) {
  let total = 0, index = 0;
  for (const [rel,digest] of files) {
    const bytes = readTextFile(root,rel);
    total += bytes.length;
    check(total <= 16 * MiB);
    if (sha256Buffer(bytes) !== digest) {
      if (destination) throw new Refusal('STALE_CONFLICT', {file_index:index});
      throw new Error('Snapshot mismatch');
    }
    if (destination) {
      const dest = path.join(destination,rel);
      fs.mkdirSync(path.dirname(dest), {recursive:true, mode:0o700});
      fs.writeFileSync(dest, bytes, {flag:'wx', mode:0o600});
    }
    index++;
  }
}

// Syntax failures exit before the normal post-test recheck. Repeat all pins
// before publishing a repair request or consuming a prior repair ticket.
export async function checkedRetryGrants({source,tests,support}) {
  const grants = await pinnedGrants(source);
  recheckInputs({source,tests,support},grants);
  return grants;
}

export function recheckInputs({source,tests,support},grants) {
  checkFiles(source.workspace, manifest(grants,[...tests,...support]));
}

async function repack(workspace, data, grants) {
  const slices = Object.create(null);
  for (const [rel,g] of grants) {
    if (!g.sliced) continue;
    const spans = [];
    // Keep even adjacent grants separate. Joining them can authorize a new cross-boundary edit.
    for (const [line,{last}] of g.anchors) {
      if (spans.at(-1)?.[1] !== last) spans.push([line,last]);
    }
    slices[rel] = spans;
  }
  const packed = await packContext({mode:'pack', workspace_root:workspace, plugin_data_dir:data,
    targets:[...grants.keys()], slices:Object.keys(slices).length ? slices : undefined,
    format:'selective_hashline', token_budget:85000,
    auto_deps:false, skip_repo_map:true});
  const replica = {workspace, data, id:packed.bundle_id, pin:packed.bundle_xml_sha256};
  check(isDeepStrictEqual(await pinnedGrants(replica), grants));
  return replica;
}

function rejection(stage, error) {
  if (error instanceof Refusal) return {stage, ...error.receipt};
  if (stage === 'PREFLIGHT') {
    const replyLine = Number(/^Line (\d+): /.exec(error?.message)?.[1]);
    if (Number.isSafeInteger(replyLine) && replyLine > 0) {
      return {stage, status:'REJECTED', reply_line:replyLine};
    }
    const m = /^Rejected: (SYNTAX_ERROR|STALE_CONFLICT|PARTIAL_FAIL|NO_OP|UNCHANGED)(?: entry=(\d+))?(?: hunk=(\d+))?(?: line=(\d+))?(?: column=(\d+))?$/.exec(error?.message);
    if (m) {
      const out = {stage, status:m[1]};
      for (const [i,key] of ['entry','hunk','line','column'].entries()) {
        const n = Number(m[i+2]);
        if (Number.isSafeInteger(n)) out[key] = n;
      }
      return out;
    }
  }
  return {stage, status:stage === 'RECHECK' ? 'SOURCE_CHANGED' : 'REJECTED'};
}

export async function verifyReplica(plan, bytes, approvedReplySha256) {
  let root, result, stage = 'PLAN';
  try {
    check(Buffer.isBuffer(bytes) && bytes.length <= 2 * MiB);
    const reply = Buffer.from(bytes);
    const {source, tests, support, timeoutMs, tmp} = localPlan(plan, reply, approvedReplySha256);
    stage = 'BINDING';
    const grants = await pinnedGrants(source);
    stage = 'COPY';
    const files = manifest(grants, [...tests, ...support]);
    root = fs.mkdtempSync(path.join(tmp, 'oneshot-verify-'));
    const workspace = path.join(root,'work'), data = path.join(root,'data');
    for (const dir of [workspace,data]) fs.mkdirSync(dir, {mode:0o700});
    checkFiles(source.workspace, files, workspace);
    stage = 'REPACK';
    const replica = await repack(workspace, data, grants);
    stage = 'PREFLIGHT';
    const dry = await preflightReplica(source, replica, reply);
    check(dry.workspace_root === workspace && dry.bundle_id === replica.id &&
      dry.dry_run === true && dry.atomic_all === true && dry.strict_syntax_check === true &&
      dry.edits.every(e => grants.has(e.path)));
    stage = 'APPLY';
    const applied = await applyPatchBatch({...dry, workspace_root:workspace, plugin_data_dir:data, dry_run:false});
    check(applied.status === 'SUCCESS' && applied.batch_id &&
      applied.applied_files.length === dry.edits.length &&
      dry.edits.every(e => applied.applied_files.includes(e.path)));
    stage = 'SYNTAX';
    check(applied.syntax_checks.length === dry.edits.length);
    for (const [entry,edit] of dry.edits.entries()) {
      const coverage = applied.syntax_checks.find(row => row.path === edit.path)?.status;
      if (coverage !== 'ok') {
        const known = ['unsupported_language','parser_unavailable','parse_error','skipped'];
        throw new Refusal('SYNTAX_UNVERIFIED', {entry, reason:known.includes(coverage) ? coverage : 'unknown'});
      }
    }
    const staged = new Map(files);
    for (const e of dry.edits) staged.set(e.path, sha256Buffer(readTextFile(workspace,e.path)));
    checkFiles(workspace, staged);
    result = {stage:'APPLY', status:'STAGED_ONLY', changed:dry.edits.length};
    if (approvedReplySha256 !== undefined) {
      stage = 'TEST';
      const outcome = await runReviewedTests(workspace, tests.map(t => t.path), timeoutMs);
      result = {stage, ...outcome, changed:dry.edits.length};
      stage = 'REPLICA_RECHECK';
      checkFiles(workspace, staged);
    }
    stage = 'RECHECK';
    await pinnedGrants(source);
    checkFiles(source.workspace, files);
  } catch (error) {
    result = rejection(stage,error);
  } finally {
    if (root) {
      try { fs.rmSync(root, {recursive:true, force:true}); }
      catch { result = {stage:'CLEANUP', status:'REJECTED'}; }
    }
  }
  return result;
}

if (isMainModule(import.meta.url)) {
  let result;
  try {
    const [plan,reply,flag,approval] = process.argv.slice(2);
    check(process.argv.length === 4 || (process.argv.length === 6 && flag === '--reviewed'));
    result = await verifyReplica(JSON.parse(decoder.decode(readFile(plan, 128 * 1024))),
      readFile(reply, 2 * MiB), approval);
  } catch { result = {stage:'INPUT', status:'REJECTED'}; }
  process.stdout.write(JSON.stringify(result) + '\n');
  process.exitCode = result.status === 'PASS' ? 0 : result.status === 'STAGED_ONLY' ? 2 : 1;
}
