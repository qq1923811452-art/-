// Trusted local setup only. The host never exposes this command as an MCP tool.
import fs from 'node:fs';
import path from 'node:path';
import {packContext} from '../server/lib/packer.mjs';
import {isMainModule,atomicWriteBuffer} from '../server/lib/paths.mjs';
import {localPlan,checkedRetryGrants} from './verify.mjs';
import {privatePath} from './strict.mjs';

const check = ok => { if (!ok) throw new Error('Cannot bind all requested targets'); };

export async function bind(workspace,privateParent,...targets) {
  check(path.isAbsolute(workspace) && path.isAbsolute(privateParent) && targets.length && targets.length<=128);
  workspace = fs.realpathSync(workspace);
  privateParent = fs.realpathSync(privateParent);
  const rel = path.relative(workspace,privateParent);
  check(path.isAbsolute(rel) || rel === '..' || rel.startsWith('..'+path.sep));
  check(privatePath(privateParent) && !privateParent.includes('${PLUGIN_DATA}'));
  const requested = new Map();
  for (const spec of targets) {
    const [file,symbol,...rest] = spec.split(':');
    check(!rest.length && !/[\\\p{Cc}]/u.test(file) && file.split('/').every(p=>p && !p.startsWith('.')));
    check(symbol === undefined || /^[A-Za-z_$][A-Za-z0-9_$]*$/.test(symbol));
    check(!requested.has(file) || (symbol && requested.get(file)));
    requested.set(file,!!symbol);
  }
  const data = fs.mkdtempSync(path.join(privateParent,'oneshot-'));
  try {
    const p = await packContext({mode:'pack',workspace_root:workspace,plugin_data_dir:data,
      targets,format:'selective_hashline',auto_deps:false,skip_repo_map:true});
    check(!p.warnings.length);
    const source = {workspace,data,id:p.bundle_id,pin:p.bundle_xml_sha256};
    const grants = await checkedRetryGrants(localPlan({source}));
    check(grants.size === requested.size);
    for (const [file,sliced] of requested) check(grants.get(file)?.sliced === sliced);
    const plan = path.join(data,'plan.json');
    atomicWriteBuffer(plan,Buffer.from(JSON.stringify({source})+'\n'),{mode:0o600,exclusive:true});
    return {plan,bundle:p.bundle_path,bundle_id:source.id,estimated_tokens:p.token_count};
  } catch (err) {
    fs.rmSync(data,{recursive:true,force:true});
    throw err;
  }
}

if (isMainModule(import.meta.url)) {
  try { console.log(JSON.stringify(await bind(...process.argv.slice(2)))); }
  catch {
    console.error('Binding failed. Use: node bind.mjs ABS_PROJECT ABS_PRIVATE_PARENT path[:symbol] ...');
    process.exitCode = 1;
  }
}
