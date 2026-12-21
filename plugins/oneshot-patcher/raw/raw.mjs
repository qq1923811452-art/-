// Local, preflight-only bridge for pinned full and sliced Hashline bundles.
import fs from 'node:fs';
import {createHash} from 'node:crypto';
import path from 'node:path';
import {isDeepStrictEqual} from 'node:util';
import {readMainGrants, assertVisibleHunk, assertVisibleEdits} from '../server/lib/visible-grants.mjs';
import {isMainModule, resolveInsideWorkspace, assertNotSymlinkTarget} from '../server/lib/paths.mjs';
import {packContext} from '../server/lib/packer.mjs';
import {applyPatchBatch} from '../server/lib/applier.mjs';
import {resolveBlocks} from './blocks.mjs';

const MAX_REPLY = 2 * 1024 * 1024;
const utf8 = bytes => new TextDecoder('utf-8', {fatal:true}).decode(bytes);
const requireOk = (ok, message) => { if (!ok) throw new Error(message); };
const format = 'selective_hashline';

function rejectionMessage(result, edits) {
  const list = Array.isArray(edits) ? edits : [];
  let status = 'UNKNOWN';
  let path;
  let hunk;
  let line;
  let column;

  switch (result?.status) {
    case 'SYNTAX_ERROR': {
      status = 'SYNTAX_ERROR';
      const item = Array.isArray(result.syntax_errors) ? result.syntax_errors[0] : null;
      path = item?.path;
      const err = Array.isArray(item?.errors) ? item.errors[0] : null;
      line = err?.line;
      column = err?.column;
      break;
    }
    case 'PARTIAL_FAIL': {
      status = 'PARTIAL_FAIL';
      const item = Array.isArray(result.failed_hunks) ? result.failed_hunks[0] : null;
      path = item?.path;
      hunk = item?.hunk_index;
      break;
    }
    case 'STALE_CONFLICT': {
      status = 'STALE_CONFLICT';
      const item = Array.isArray(result.stale_conflicts) ? result.stale_conflicts[0] : null;
      path = item?.path;
      break;
    }
    case 'NO_OP': {
      status = 'NO_OP';
      path = Array.isArray(result.unchanged_files) ? result.unchanged_files[0] : undefined;
      break;
    }
    case 'DRY_RUN_OK': {
      status = 'UNCHANGED';
      const applied = new Set(Array.isArray(result.applied_files) ? result.applied_files : []);
      path = list.find(e => typeof e?.path === 'string' && !applied.has(e.path))?.path;
      break;
    }
  }

  let message = `Rejected: ${status}`;
  if (typeof path !== 'string') return message;
  const entry = list.findIndex(e => e?.path === path);
  if (entry < 0) return message;
  message += ` entry=${entry}`;
  const hunks = list[entry]?.hunks;
  if (Number.isSafeInteger(hunk) && hunk >= 0 && Array.isArray(hunks) && hunk < hunks.length) {
    message += ` hunk=${hunk}`;
  }
  if (Number.isSafeInteger(line) && line > 0) message += ` line=${line}`;
  if (Number.isSafeInteger(column) && column > 0) message += ` column=${column}`;
  return message;
}

function parse(reply,id,files,pending) {
  requireOk(!/\r(?!\n)|\0/.test(reply), 'Unexpected CR or NUL');
  const lines = reply.replaceAll('\r\n','\n').split('\n');
  if (lines.at(-1)==='') lines.pop();
  let i=0;
  const check = (ok,reason)=>requireOk(ok,`Line ${i}: ${reason}`);
  check(lines[i++]===`@@BEGIN ${id}`, 'expected the pinned bundle ID');
  const edits = [], seen = new Set();
  const control = /^@@(REPLACE|AFTER|DELETE|BLOCK) ([1-9]\d*:[a-f0-9]{2})(?: ([1-9]\d*:[a-f0-9]{2}))?$/;
  while (lines[i]?.startsWith('@@FILE ')) {
    const path = lines[i++].slice(7);
    const file = files.get(path);
    check(file && !seen.has(path),'unlisted, read-only or repeated file');
    seen.add(path);
    const hunks = [], occupied = new Set();
    while (i<lines.length && !lines[i].startsWith('@@FILE ') && lines[i]!=='@@DONE') {
      const cmd=control.exec(lines[i++]);
      check(cmd,'unknown command or malformed anchor');
      const [,op,start,end=start]=cmd;
      const line = i;
      if (op==='BLOCK') check(pending && !cmd[3],'BLOCK requires a bound source and one anchor');
      const lo=parseInt(start,10), hi=parseInt(end,10);
      const location=op==='AFTER' ? {after_anchor:start} : {start_anchor:start,end_anchor:end};
      try { assertVisibleHunk(file,location); } catch (error) { check(false,error.message); }
      check(lo<=hi && !(op==='AFTER' && cmd[3]),'invalid range');
      // Also reserve the insertion point and its reference line. This rejects
      // order-sensitive combinations instead of guessing the model's intent.
      const last=op==='AFTER'?hi+1:hi;
      for(let n=lo;n<=last;n++){
        check(!occupied.has(n),'overlapping or repeated edit');
        occupied.add(n);
      }
      const rows=[];
      if(op!=='DELETE'){
        while(i<lines.length && lines[i]!=='@@END'){
          let row=lines[i++];
          if(row.startsWith('@@@@')) row=row.slice(2);
          else check(!row.trimStart().startsWith('@@'),'unexpected control line inside body');
          check(!/^\d+:[0-9a-fA-F]{2}\|/.test(row),'echoed Hashline prefix');
          rows.push(row);
        }
        check(lines[i++]==='@@END' && rows.length,'missing @@END or empty body; use @@DELETE for removal');
      }
      // Hashline consumes one final newline. Append one even for a real blank row.
      const replacement=rows.length ? rows.join('\n')+'\n' : '';
      const hunk = {...location,replacement};
      if (op==='BLOCK') {
        check(replacement.trim(),'empty block body');
        if (!pending.has(path)) pending.set(path,[]);
        pending.get(path).push({hunk,line,occupied});
      }
      hunks.push(hunk);
    }
    check(hunks.length,'empty file block');
    edits.push({path,expected_sha256:file.sha,hunks});
  }
  check(edits.length && lines[i++]==='@@DONE' && i===lines.length,'missing @@DONE or trailing data');
  return {bundle_id:id,format,dry_run:true,atomic_all:true,strict_syntax_check:true,edits};
}

// The retry planner needs hunk coordinates even when the engine rejects syntax.
// Parsing a reply is not preflight or permission to write.
export function parseVisibleReply(bytes,id,files) {
  requireOk(Buffer.isBuffer(bytes) && bytes.length<=MAX_REPLY,'Expected a UTF-8 reply up to 2 MiB');
  return parse(utf8(bytes),id,files);
}

export async function parseBoundReply(bytes,id,files,workspace) {
  requireOk(Buffer.isBuffer(bytes) && bytes.length<=MAX_REPLY,'Expected a UTF-8 reply up to 2 MiB');
  const pending = new Map();
  const request = parse(utf8(bytes),id,files,pending);
  for (const [rel,blocks] of pending) await resolveBlocks(workspace,rel,files.get(rel),blocks);
  return request;
}

export async function preflight({workspace,data,id,pin},bytes) {
  requireOk(Buffer.isBuffer(bytes) && bytes.length<=MAX_REPLY,'Expected a UTF-8 reply up to 2 MiB');
  const snapshot=Buffer.from(bytes);
  requireOk(/^bnd_\d{14}_[0-9a-f]{6}$/.test(id) && /^[0-9a-f]{64}$/.test(pin),'Invalid local binding');
  const local={workspace_root:fs.realpathSync(workspace),plugin_data_dir:fs.realpathSync(data)};
  const resume=await packContext({...local,mode:'resume',bundle_id:id});
  requireOk(resume.integrity_status==='verified' && resume.deltas.every(d => d.repair_ticket) &&
    resume.edit_format===format && resume.bundle.xml_sha256===pin,'Need the pinned, verified Hashline main without file deltas');
  const xml=fs.readFileSync(resume.bundle_path);
  requireOk(createHash('sha256').update(xml).digest('hex')===pin,'XML changed during preflight');
  const files=readMainGrants(utf8(xml),local.workspace_root);
  for (const [path,file] of files) {
    requireOk(!/[\\\x00-\x1f]/.test(path) && !/^[A-Za-z]:/.test(path),'Unsupported editable path');
    requireOk(file.anchors,'Need an unredacted Hashline file');
  }
  const args=await parseBoundReply(snapshot,id,files,local.workspace_root);
  for (const edit of args.edits) {
    const grant=files.get(edit.path);
    if (!grant.sliced) continue;
    const abs=resolveInsideWorkspace(local.workspace_root,edit.path);
    assertNotSymlinkTarget(local.workspace_root,abs);
    requireOk(fs.lstatSync(abs).isFile(),'Expected regular slice source');
    assertVisibleEdits(grant,edit.hunks,fs.readFileSync(abs));
  }
  const result=await applyPatchBatch({...local,...args});
  requireOk(result.status==='DRY_RUN_OK' && !result.batch_id &&
    result.applied_files.length===args.edits.length &&
    args.edits.every(e=>result.applied_files.includes(e.path)),rejectionMessage(result,args.edits));
  return {...args,workspace_root:local.workspace_root};
}

const containsPath = (parent, child) => {
  const rel = path.relative(parent, child);
  return rel === '' || (rel !== '..' && !rel.startsWith(`..${path.sep}`) && !path.isAbsolute(rel));
};

const rebindReply = (snapshot, sourceId, replicaId) => {
  const start = snapshot.length >= 3 && snapshot[0] === 0xef && snapshot[1] === 0xbb && snapshot[2] === 0xbf ? 3 : 0;
  const header = Buffer.from(`@@BEGIN ${sourceId}`, 'ascii');
  const end = start + header.length;
  const hasEol = (end < snapshot.length && snapshot[end] === 0x0a) ||
    (end + 1 < snapshot.length && snapshot[end] === 0x0d && snapshot[end + 1] === 0x0a);
  requireOk(hasEol && snapshot.subarray(start, end).equals(header), 'Expected initial @@BEGIN line');
  const nextId = Buffer.from(replicaId, 'ascii');
  requireOk(nextId.length === sourceId.length, 'Invalid local binding');
  const copy = Buffer.from(snapshot);
  nextId.copy(copy, start + 8);
  return copy;
};

const comparableRequest = ({bundle_id: _bundleId, workspace_root: _workspaceRoot, ...rest}) => rest;

export async function preflightReplica(source, replica, bytes) {
  requireOk(Buffer.isBuffer(bytes) && bytes.length <= MAX_REPLY, 'Expected a UTF-8 reply up to 2 MiB');
  const snapshot = Buffer.from(bytes);
  requireOk(source && typeof source === 'object' && replica && typeof replica === 'object', 'Invalid local binding');
  const {workspace: srcWs, data: srcData, id: srcId, pin: srcPin} = source;
  const {workspace: repWs, data: repData, id: repId, pin: repPin} = replica;
  requireOk(typeof srcId === 'string' && typeof repId === 'string', 'Invalid local binding');
  requireOk(srcId !== repId, 'Expected distinct source and replica bundle IDs');
  const dirs = [srcWs, srcData, repWs, repData].map(dir => fs.realpathSync(dir));
  // The engine falls back to host storage for unresolved data placeholders.
  requireOk(!dirs[1].includes('${PLUGIN_DATA}') && !dirs[3].includes('${PLUGIN_DATA}'),
    'Expected explicit data directories');
  for (const dir of dirs) requireOk(fs.lstatSync(dir).isDirectory(), 'Expected canonical directories');
  for (let i = 0; i < dirs.length; i++) {
    for (let j = i + 1; j < dirs.length; j++) {
      requireOk(!containsPath(dirs[i], dirs[j]) && !containsPath(dirs[j], dirs[i]), 'Expected disjoint canonical directories');
    }
  }
  const sourceReq = await preflight({workspace: dirs[0], data: dirs[1], id: srcId, pin: srcPin}, snapshot);
  requireOk(/^bnd_\d{14}_[0-9a-f]{6}$/.test(repId), 'Invalid local binding');
  const rebound = rebindReply(snapshot, srcId, repId);
  const replicaReq = await preflight({workspace: dirs[2], data: dirs[3], id: repId, pin: repPin}, rebound);
  requireOk(isDeepStrictEqual(comparableRequest(sourceReq), comparableRequest(replicaReq)), 'Replica preflight request did not match source');
  return replicaReq;
}

if(isMainModule(import.meta.url)){
  try{
    const [workspace,data,id,pin,input]=process.argv.slice(2);
    requireOk(process.argv.length===7,'Usage: node raw.mjs WORKSPACE PRIVATE_DATA BUNDLE_ID PINNED_XML_SHA256 REPLY');
    const st=fs.lstatSync(input);
    requireOk(st.isFile() && st.size<=MAX_REPLY,'Expected a regular reply up to 2 MiB');
    const payload=await preflight({workspace,data,id,pin},fs.readFileSync(input));
    process.stdout.write(JSON.stringify(payload)+'\n');
  } catch(e) {
    console.error(e.message);
    process.exitCode=1;
  }
}
