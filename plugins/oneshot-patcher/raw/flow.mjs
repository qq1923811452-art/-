// Local orchestration only. No model-supplied approval, test command or file path.
import path from 'node:path';
import {isMainModule, atomicWriteBuffer, sha256Buffer as sha} from '../server/lib/paths.mjs';
import {appendRepairDelta} from '../server/lib/packer.mjs';
import {localPlan, checkedRetryGrants, recheckInputs, readFile, planWithTests} from './verify.mjs';
import {prepareRepair, mergeRepair} from './repair.mjs';
import {preflight} from './raw.mjs';
import {applyReviewedBatch} from '../server/lib/applier.mjs';

const check = ok => { if (!ok) throw new Error('Invalid local workflow'); };
const decode = b => new TextDecoder('utf-8',{fatal:true}).decode(b);

async function buildPlan(source,args) {
  const tests=[],support=[],hints=[];
  let timeoutMs, inSupport=false;
  for (let i=0;i<args.length;i++) {
    const arg=args[i];
    if (arg==='--support') {
      check(!inSupport && tests.length && i+1<args.length);
      inSupport=true;
    } else if (arg==='--timeout') {
      check(!inSupport && timeoutMs===undefined && /^\d+$/.test(args[i+1]));
      timeoutMs=Number(args[++i]);
    } else if (arg==='--hint') {
      check(!inSupport && tests.length && hints[tests.length-1]===undefined &&
        args[i+1]?.trim() && !args[i+1].startsWith('--'));
      hints[tests.length-1]=args[++i];
    } else {
      check(!arg.startsWith('--'));
      (inSupport?support:tests).push(arg);
    }
  }
  const pinned=await planWithTests(source,tests,support);
  if (timeoutMs!==undefined) pinned.timeoutMs=timeoutMs;
  hints.forEach((text,i)=>{pinned.tests[i].public_hint=text;});
  localPlan(pinned);
  return pinned;
}

export async function runFlow(input, bytes, {reviewed, apply=false}={}) {
  check(Buffer.isBuffer(bytes) && bytes.length <= 2*1024*1024 && typeof apply === 'boolean');
  const reply = Buffer.from(bytes);
  const plan = structuredClone(input);
  const local = localPlan(plan,reply,reviewed);
  check(!apply || reviewed !== undefined);
  const {source} = local;
  const result = await prepareRepair(plan,reply,reviewed);
  if (result.ticket_id) {
    const xml = readFile(path.join(source.data,`repair-${result.ticket_id}.xml`),65536);
    check(sha(xml) === result.xml_sha256);
    await checkedRetryGrants(local);
    const delta = await appendRepairDelta(source,result.ticket_id,decode(xml));
    return {...result,delta_id:delta.delta_id,context_fingerprint:delta.context_fingerprint};
  }
  if (apply && result.action === 'DONE' && result.receipt.status === 'PASS') {
    // Rebuild the request from the approved bytes, never from a serialized dry run.
    const dry = await preflight(source,reply);
    const grants = await checkedRetryGrants(local);
    const r = await applyReviewedBatch({...dry,plugin_data_dir:source.data},source.pin,()=>recheckInputs(local,grants));
    check(r.status === 'SUCCESS' && r.batch_id);
    return {...result,action:'APPLIED',batch_id:r.batch_id};
  }
  return result;
}

if (isMainModule(import.meta.url)) {
  try {
    const [mode, file, ...args] = process.argv.slice(2);
    const plan = JSON.parse(decode(readFile(file,128*1024)));
    let result;
    if (mode === 'plan') {
      const pinned = await buildPlan(plan.source,args);
      const body = JSON.stringify(pinned,null,2)+'\n';
      const dest = path.join(pinned.source.data,`tests-${sha(body)}.json`);
      try { atomicWriteBuffer(dest,body,{mode:0o600,exclusive:true}); }
      catch (err) {
        if (err.code !== 'EEXIST' || !readFile(dest,128*1024).equals(Buffer.from(body))) throw err;
      }
      result={action:'PLAN',file:dest};
    } else {
      const reply=readFile(args.shift(),2*1024*1024);
      if (mode==='merge') {
        check(args.length===2);
        result=await mergeRepair(plan,reply,args[0],readFile(args[1],2*1024*1024));
      } else {
        check(['run','apply'].includes(mode) && (!args.length || (args.length===2 && args[0]==='--reviewed')));
        result=await runFlow(plan,reply,{reviewed:args[1],apply:mode==='apply'});
      }
    }
    console.log(JSON.stringify(result));
    process.exitCode=['DONE','APPLIED','PLAN'].includes(result.action)?0:result.action==='REVIEW'?2:result.ticket_id?3:1;
  } catch {
    console.error('Flow refused. Inspect current plan, pinned sources, approvals and any snapshot before retry.');
    process.exitCode=1;
  }
}
