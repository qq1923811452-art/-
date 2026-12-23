// Trusted local setup only. The host never exposes this command as an MCP tool.
import fs from 'node:fs';
import path from 'node:path';
import {packContext,validContractMentions} from '../server/lib/packer.mjs';
import {isMainModule,atomicWriteBuffer} from '../server/lib/paths.mjs';
import {localPlan,checkedRetryGrants} from './verify.mjs';
import {privatePath} from './strict.mjs';

const check = ok => { if (!ok) throw new Error('Cannot bind all requested targets'); };
const RAW_MAX_FILE_BYTES = 2 * 1024 * 1024;
const OVERSIZED = 'PACK_WARNINGS: oversized target (Raw limit 2 MiB, server limit may be lower)';
const SAFE_REF_CODES = new Set([
  'REF_INVALID','REF_LIMIT','REF_PATH','REF_RANGE','REF_CONFLICT','REF_UNSAFE',
  'REF_OVERSIZED','REF_REDACTED','REF_BUDGET','REF_TOKEN_LIMIT',
]);

export async function bind(workspace,privateParent,...targets) {
  let tokenBudget, testHint, withTests, withContracts;
  const mentions=[];
  const refs=Object.create(null);
  let refCount=0;
  while (['--token-budget','--ref','--with-tests','--test-hint','--with-contracts','--mention'].includes(targets[0])) {
    const flag=targets.shift();
    if (flag==='--with-contracts') {
      check(!withContracts);
      withContracts=true;
      continue;
    }
    if (flag==='--with-tests') {
      check(!withTests);
      withTests=true;
      continue;
    }
    const value=targets.shift();
    if (flag==='--mention') {
      check(mentions.length<8 && typeof value==='string' && !value.startsWith('--'));
      mentions.push(value);
    } else if (flag==='--test-hint') {
      check(testHint===undefined && typeof value==='string' && !/^--\S*$/.test(value.trim()) &&
        value.length<=160 && value.trim() && value.isWellFormed() && !/[\p{Cc}\u2028\u2029]/u.test(value));
      testHint=value;
    } else if (flag==='--ref') {
      const match=typeof value==='string' && /^([^:]{1,512}):([1-9]\d*)-([1-9]\d*)$/.exec(value);
      if (!match || refCount>=128) throw new Error('INVALID_REF');
      const [,file,start,end]=match;
      (refs[file]??=[]).push([Number(start),Number(end)]);
      refCount++;
    } else {
      check(tokenBudget===undefined && /^[1-9]\d*$/.test(value) && Number.isSafeInteger(Number(value)));
      tokenBudget=Number(value);
    }
  }
  check(testHint===undefined || withTests);
  check(!mentions.length || (withContracts && validContractMentions(mentions)));
  check(path.isAbsolute(workspace) && path.isAbsolute(privateParent) && targets.length && targets.length<=128);
  workspace = fs.realpathSync(workspace);
  privateParent = fs.realpathSync(privateParent);
  const rel = path.relative(workspace,privateParent);
  check(path.isAbsolute(rel) || rel === '..' || rel.startsWith('..'+path.sep));
  check(privatePath(privateParent) && !privateParent.includes('${PLUGIN_DATA}'));
  const requested = new Map();
  for (const spec of targets) {
    check(typeof spec==='string' && !/^--(?:ref|token-budget|with-tests|test-hint|with-contracts|mention)(?:=|$)/.test(spec));
    const [file,symbol,...rest] = spec.split(':');
    check(!rest.length && !/[\\\p{Cc}]/u.test(file) && file.split('/').every(p=>p && !p.startsWith('.')));
    check(symbol === undefined || /^[A-Za-z_$][A-Za-z0-9_$]*$/.test(symbol));
    check(!requested.has(file) || (symbol && requested.get(file)));
    requested.set(file,!!symbol);
  }
  const data = fs.mkdtempSync(path.join(privateParent,'oneshot-'));
  try {
    const p = await packContext({mode:'pack',workspace_root:workspace,plugin_data_dir:data,
      reference_slices:refCount ? refs : undefined,
      include_test_contracts:withTests,test_hint:testHint,
      include_contracts:withContracts,mentioned_refs:mentions.length ? mentions : undefined,
      token_budget:tokenBudget,soft_warn_tokens:tokenBudget,max_file_bytes:RAW_MAX_FILE_BYTES,
      targets,format:'selective_hashline',auto_deps:false,skip_repo_map:true});
    if (p.warnings.some(w=>w.startsWith('Skipped oversized file ('))) throw new Error(OVERSIZED);
    if (p.warnings.length) throw new Error('PACK_WARNINGS');
    const source = {workspace,data,id:p.bundle_id,pin:p.bundle_xml_sha256};
    const grants = await checkedRetryGrants(localPlan({source}));
    check(grants.size === requested.size);
    for (const [file,sliced] of requested) check(grants.get(file)?.sliced === sliced);
    const plan = path.join(data,'plan.json');
    atomicWriteBuffer(plan,Buffer.from(JSON.stringify({source})+'\n'),{mode:0o600,exclusive:true});
    return {plan,bundle:p.bundle_path,bundle_id:source.id,estimated_tokens:p.token_count,
      ...(withTests && {test_contract_stats:p.test_contract_stats}),
      ...(withContracts && {contract_stats:p.contract_stats}),
      ...(refCount && {reference_stats:p.reference_stats})};
  } catch (err) {
    fs.rmSync(data,{recursive:true,force:true});
    throw err;
  }
}

if (isMainModule(import.meta.url)) {
  try { console.log(JSON.stringify(await bind(...process.argv.slice(2)))); }
  catch (err) {
    const reason = err.message==='PACK_WARNINGS' || err.message===OVERSIZED ? err.message :
      err.message==='INVALID_REF' ? 'INVALID_REF' : SAFE_REF_CODES.has(err.code) ? err.code :
      err.message?.startsWith('Bundle exceeds hard token cap') ? 'HARD_CAP' : 'INVALID_BINDING';
    console.error(`${reason}. Use: node bind.mjs ABS_PROJECT ABS_PRIVATE_PARENT [--token-budget N] [--ref path:start-end]... [--with-tests [--test-hint TEXT]] [--with-contracts [--mention path:export]...] path[:symbol] ...`);
    process.exitCode = 1;
  }
}
