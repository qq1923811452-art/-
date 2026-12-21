// Offline host telemetry. Never infer a provider cache hit from bundle metadata.
import {createHash} from 'node:crypto';
import {createInterface} from 'node:readline';
import {isMainModule} from '../server/lib/paths.mjs';

const fields=['input','cached_input','output','thinking'];
const gemini=['promptTokenCount','cachedContentTokenCount','candidatesTokenCount','thoughtsTokenCount'];
const requireValid=ok=>{if(!ok) throw new Error('Invalid usage record');};
const count=n=>Number.isSafeInteger(n) && n>=0;
const money=n=>Number.isFinite(n) && n>=0;
const object=v=>v && typeof v==='object' && !Array.isArray(v);
const label=s=>typeof s==='string' && /^[A-Za-z0-9_./:@+-]{1,160}$/.test(s);

export function prefixFingerprint(bytes) {
  requireValid(Buffer.isBuffer(bytes) && bytes.length>0);
  return createHash('sha256').update(bytes).digest('hex');
}

function normalize(row) {
  requireValid(object(row) && label(row.task) && label(row.model));
  const {prefix_sha256:prefix,reported_usd:bill,usd_per_million:rates}=row;
  requireValid(prefix==null || (typeof prefix==='string' && /^[a-f0-9]{64}$/.test(prefix)));
  requireValid(bill==null || money(bill));
  requireValid(rates==null || (object(rates) && fields.every(k=>money(rates[k]))));
  requireValid(row.usage==null || row.usageMetadata==null);
  const source=row.usageMetadata ?? row.usage ?? {};
  requireValid(object(source));
  const names=row.usageMetadata==null ? fields : gemini;
  const tokens=Object.fromEntries(fields.map((k,i)=>[k,source[names[i]] ?? null]));
  requireValid(fields.every(k=>tokens[k]===null || count(tokens[k])));
  requireValid(tokens.input===null || tokens.cached_input===null || tokens.input>=tokens.cached_input);
  let estimated=null;
  if(rates && fields.every(k=>tokens[k]!==null)) {
    const units={...tokens,input:tokens.input-tokens.cached_input};
    estimated=fields.reduce((sum,k)=>sum+units[k]*rates[k],0)/1e6;
    requireValid(money(estimated));
  }
  return {tokens,estimated,reported:bill ?? null,prefix:prefix ?? null};
}

function ratio(rows,key) {
  const known=rows.filter(r=>typeof r[key]==='boolean');
  const passed=known.filter(r=>r[key]).length;
  return {passed,known:known.length,unknown:rows.length-known.length,rate:known.length?passed/known.length:null};
}

export function summarize(records) {
  const tasks=new Map(),attempts=[];
  for(const row of records) {
    const {tokens,estimated,reported,prefix}=normalize(row);
    const prev=tasks.get(row.task);
    requireValid(row.round===(prev?.round ?? 0)+1 && !prev?.closed);
    requireValid(['pass','fail','retry','pending'].includes(row.outcome));
    requireValid([row.generated,row.tests_passed].every(v=>v==null || typeof v==='boolean'));
    requireValid(row.test_runs==null || count(row.test_runs));
    const switched=prev && prev.model!==row.model;
    const comparison=!prev?'initial':switched?'model_changed':
      !prefix || !prev.prefix?'unknown':prefix===prev.prefix?'same':'changed';
    const cached=tokens.cached_input;
    const cache=cached===null?'unknown':cached===0?'zero':'hit';
    const drop=!prev || switched || cached===null || prev.cached===null ? null : cached<prev.cached;
    const closed=['pass','fail'].includes(row.outcome);
    const success=closed?row.outcome==='pass':null;
    const task=prev ?? {index:tasks.size+1,generated:row.generated,tests_passed:row.tests_passed,
      first:row.outcome==='pending'?null:row.outcome==='pass'};
    if(prev && task.first===null) task.first=false;
    tasks.set(row.task,Object.assign(task,{round:row.round,closed,success,model:row.model,prefix,cached}));
    attempts.push({task:task.index,round:row.round,prefix:comparison,cache,drop,...tokens,
      test_runs:row.test_runs ?? null,estimated_usd:estimated,reported_usd:reported});
  }
  const all=[...tasks.values()];
  const totals={};
  for(const key of [...fields,'test_runs','estimated_usd','reported_usd']) {
    const values=attempts.map(a=>a[key]).filter(v=>v!==null);
    const sum=values.reduce((a,b)=>a+b,0);
    requireValid(key.endsWith('_usd') ? money(sum) : count(sum));
    totals[key]={known:values.length,subtotal:values.length?sum:null,total:values.length===attempts.length && values.length?sum:null};
  }
  return {tasks:all.length,rounds:attempts.length,first_generation:ratio(all,'generated'),
    first_tests:ratio(all,'tests_passed'),first_success:ratio(all,'first'),final_success:ratio(all,'success'),
    pending:all.filter(t=>!t.closed).length,totals,attempts};
}

if(isMainModule(import.meta.url)) {
  try {
    if(process.argv[2]==='prefix' && process.argv.length===3) {
      const hash=createHash('sha256');
      let bytes=0;
      for await(const data of process.stdin) {hash.update(data);bytes+=data.length;}
      requireValid(bytes);
      console.log(hash.digest('hex'));
    } else {
      requireValid(process.argv.length===2);
      const records=[];
      for await(const line of createInterface({input:process.stdin,crlfDelay:Infinity})) {
        requireValid(line.length<=65536 && records.length<10000);
        if(line.trim()) records.push(JSON.parse(line));
      }
      requireValid(records.length);
      console.log(JSON.stringify(summarize(records),null,2));
    }
  } catch {
    console.error('Usage refused. Supply ordered per-task NDJSON or use prefix with exact request-prefix bytes.');
    process.exitCode=1;
  }
}
