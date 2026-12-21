// Separate local CLI: prepare a reviewable sidecar, then merge corrected bodies.
// Neither step grants a source write or approves a newly synthesized reply.
import fs from 'node:fs';
import path from 'node:path';
import {isDeepStrictEqual} from 'node:util';
import {atomicWriteBuffer, isMainModule, sha256Buffer as sha} from '../server/lib/paths.mjs';
import {localPlan, checkedRetryGrants, readFile, verifyReplica} from './verify.mjs';
import {parseBoundReply,parseVisibleReply} from './raw.mjs';
import {buildDelta, classifyFailure} from './repair-context.mjs';

const limit = 2 * 1024 * 1024;
const decode = bytes => new TextDecoder('utf-8',{fatal:true}).decode(bytes);
const check = ok => { if (!ok) throw new Error('Invalid repair input'); };
function snapshot(bytes) {
  check(Buffer.isBuffer(bytes) && bytes.length <= limit);
  return Buffer.from(bytes);
}
function bind(input, reply, approval) {
  const {source,tests,support,timeoutMs} = localPlan(input,reply,approval);
  return {source,tests,support,timeoutMs};
}

// Publish only complete immutable artifacts outside the native bundle chain.
function publish(data, name, bytes) {
  const dest = path.join(data,name);
  try {
    atomicWriteBuffer(dest,bytes,{exclusive:true,mode:0o600});
  } catch (err) {
    if (err.code !== 'EEXIST') throw err;
  }
  check(readFile(dest,limit).equals(Buffer.from(bytes)));
}

export async function prepareRepair(input, bytes, approval) {
  let stage = 'PLAN';
  try {
    const reply = snapshot(bytes);
    const plan = bind(input,reply,approval);
    const receipt = await verifyReplica(plan,reply,approval);
    const action = classifyFailure(receipt);
    if (!['REPAIR_SYNTAX','REPAIR_TEST'].includes(action)) return {receipt,action};
    stage = 'RECHECK';
    const grants = await checkedRetryGrants(plan);
    stage = 'DELTA';
    const {source} = plan;
    const {edits} = await parseBoundReply(reply,source.id,grants,source.workspace);
    const delta = buildDelta(plan,reply,receipt,edits,grants);
    if (!delta) return {receipt,action:'NARROW_SCOPE'};
    const {ticketId,ticket,xml,tokens,slots} = delta;
    stage = 'PUBLISH';
    publish(source.data,`repair-${ticketId}.json`,ticket);
    publish(source.data,`repair-${ticketId}.xml`,xml);
    return {receipt,action,ticket_id:ticketId,xml_sha256:sha(xml),estimated_tokens:tokens,slots:slots.length};
  } catch {
    return failure(stage);
  }
}

function failure(stage) {
  const stale = stage === 'RECHECK';
  return {action:stale ? 'REPACK' : 'CHECK_LOCAL',receipt:{stage,status:stale ? 'SOURCE_CHANGED' : 'REJECTED'}};
}

function applyBodies(fix, delta, edits) {
  const text = decode(fix);
  check(!/\r(?!\n)|\0/.test(text));
  const lines = text.replaceAll('\r\n','\n').split('\n');
  if (lines.at(-1) === '') lines.pop();
  let i = 0;
  check(lines[i++] === `@@REPAIR ${delta.ticketId}`);
  const allowed = new Set(delta.slots);
  while (i < lines.length && lines[i] !== '@@DONE') {
    const match = /^@@FIX (\d+:\d+)$/.exec(lines[i++]);
    check(match && allowed.delete(match[1]));
    const [entry,hunk] = match[1].split(':').map(Number);
    const rows = [];
    while (i < lines.length && lines[i] !== '@@END') {
      let row = lines[i++];
      if (/^[ \t]*@@@@/.test(row)) row = row.replace(/^([ \t]*)@@/,'$1');
      else check(!row.trimStart().startsWith('@@'));
      rows.push(row);
    }
    check(rows.length && lines[i++] === '@@END');
    const next = rows.join('\n') + '\n';
    const target = edits[entry].hunks[hunk];
    check(next !== target.replacement);
    target.replacement = next;
  }
  check(allowed.size < delta.slots.length && lines[i++] === '@@DONE' && i === lines.length);
}

function serializeReply(id,edits) {
  const out = [`@@BEGIN ${id}`];
  for (const edit of edits) {
    out.push(`@@FILE ${edit.path}`);
    for (const h of edit.hunks) {
      const range = h.start_anchor + (h.start_anchor === h.end_anchor ? '' : ` ${h.end_anchor}`);
      if (!h.replacement) {
        out.push(`@@DELETE ${range}`);
        continue;
      }
      out.push(h.after_anchor ? `@@AFTER ${h.after_anchor}` : `@@REPLACE ${range}`);
      out.push(h.replacement.slice(0,-1).replace(/^([ \t]*)@@/gm,'$1@@@@'),'@@END');
    }
  }
  out.push('@@DONE','');
  const bytes = Buffer.from(out.join('\n'));
  check(bytes.length <= limit);
  return bytes;
}

export async function mergeRepair(input, bytes, ticketId, fixBytes) {
  let stage = 'PLAN';
  try {
    const reply = snapshot(bytes), fix = snapshot(fixBytes);
    const plan = bind(input,reply);
    const {source} = plan;
    stage = 'TICKET';
    // The ticket ID is supplied by the caller, never picked from the fix.
    check(typeof ticketId === 'string' && /^[0-9a-f]{64}$/.test(ticketId));
    const base = path.join(source.data,`repair-${ticketId}`);
    const ticket = readFile(base+'.json',4096);
    check(sha(ticket) === ticketId);
    const {receipt} = JSON.parse(decode(ticket));
    stage = 'RECHECK';
    const grants = await checkedRetryGrants(plan);
    stage = 'TICKET';
    const {edits} = await parseBoundReply(reply,source.id,grants,source.workspace);
    const original = receipt.status === 'TEST_FAILED' ?
      {...receipt,stage:'TEST',cancelled:0} : {...receipt,stage:'PREFLIGHT'};
    const delta = buildDelta(plan,reply,original,edits,grants);
    check(delta?.ticketId === ticketId && readFile(base+'.xml',65536).equals(Buffer.from(delta.xml)));
    stage = 'FIX';
    applyBodies(fix,delta,edits);
    const merged = serializeReply(source.id,edits);
    check(isDeepStrictEqual(parseVisibleReply(merged,source.id,grants).edits,edits));

    // Never carry test approval across changed bytes, even for one corrected line.
    const staged = await verifyReplica(plan,merged);
    if (staged.status !== 'STAGED_ONLY') {
      const action = classifyFailure(staged);
      return {receipt:staged,action:action === 'REPAIR_SYNTAX' ? 'CHECK_REPLY' : action};
    }
    stage = 'PUBLISH';
    const digest = sha(merged);
    publish(source.data,`proposal-${digest}.txt`,merged);
    return {action:'REVIEW',receipt:staged,reply_sha256:digest};
  } catch {
    if (stage === 'FIX') return {action:'CHECK_REPLY',receipt:{stage,status:'REJECTED'}};
    return failure(stage);
  }
}

if (isMainModule(import.meta.url)) {
  let result;
  try {
    const [mode,file,input,...args] = process.argv.slice(2);
    const plan = JSON.parse(decode(readFile(file,128*1024)));
    const reply = readFile(input,limit);
    if (mode === 'prepare') {
      check(!args.length || (args.length === 2 && args[0] === '--reviewed'));
      result = await prepareRepair(plan,reply,args[1]);
    } else {
      check(mode === 'merge' && args.length === 2);
      result = await mergeRepair(plan,reply,args[0],readFile(args[1],limit));
    }
  } catch { result = failure('INPUT'); }
  process.stdout.write(JSON.stringify(result)+'\n');
  process.exitCode = result.action === 'DONE' ? 0 : result.action === 'REVIEW' ? 2 : result.ticket_id ? 3 : 1;
}
