import path from 'node:path';
import {rollbackPatch, scanRecovery} from './lib/applier.mjs';
import {resolveCanonicalWorkspaceRoot} from './lib/paths.mjs';

const [mode, workspace, data, id, ...extra] = process.argv.slice(2);
try {
  if (!path.isAbsolute(workspace) || !path.isAbsolute(data) || extra.length ||
      !(mode === 'scan' ? !id : ['inspect','recover'].includes(mode) && id)) throw new Error();
  const root = resolveCanonicalWorkspaceRoot(workspace);
  const r = mode === 'scan' ? scanRecovery(data,root) :
    await rollbackPatch({workspace_root:root, plugin_data_dir:data, batch_id:id, recovery:mode});
  if (r.conflicts) {
    console.log(JSON.stringify({status:r.status, conflicts:r.conflicts.length, action:'MANUAL_REVIEW'}));
    process.exitCode = 2;
  } else console.log(JSON.stringify(r));
} catch {
  console.error('Refused. Use recover.mjs scan|inspect|recover ABS_WORKSPACE ABS_DATA [BATCH_ID]. Inspect manually.');
  process.exitCode = 1;
}
