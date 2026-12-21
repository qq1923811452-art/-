import path from 'node:path';
import {rollbackPatch, scanRecovery} from './lib/applier.mjs';
import {resolveCanonicalWorkspaceRoot} from './lib/paths.mjs';
import {redactSecrets} from './lib/secrets.mjs';

function conflictDetail(item) {
  const rel = item?.path;
  const safe = typeof rel === 'string' && rel.length <= 512 && !path.isAbsolute(rel) &&
    !/[:\\\p{Cc}]/u.test(rel) && rel.split('/').every(p=>p && p!=='.' && p!=='..') &&
    !redactSecrets(rel).redacted;
  const reason = typeof item?.reason === 'string' ? item.reason : '';
  const category = reason.includes('cannot prove ownership') ? 'OWNERSHIP_UNKNOWN' :
    reason.includes('neither original nor patched') ? 'UNEXPECTED_STATE' :
    reason.includes('permissions') ? 'MODE_CHANGED' : 'EXTERNAL_CHANGE';
  return {path:safe ? rel : null, category};
}

function refusal(err) {
  const message = err?.message || '';
  if (/^Timed out waiting for lock/.test(message)) return 'LOCK_TIMEOUT';
  if (/backup/i.test(message)) return 'BACKUP_INVALID';
  if (/workspace/i.test(message)) return 'WORKSPACE_MISMATCH';
  if (/manifest|snapshot|interrupted|batch_id/i.test(message)) return 'SNAPSHOT_INVALID';
  if (['ENOENT','EACCES','EPERM'].includes(err?.code)) return err.code;
  return 'RECOVERY_REFUSED';
}

const [mode, workspace, data, id, ...extra] = process.argv.slice(2);
try {
  if (!workspace || !data || !path.isAbsolute(workspace) || !path.isAbsolute(data) || extra.length ||
      !(mode === 'scan' ? !id : ['inspect','recover'].includes(mode) && id)) {
    throw new TypeError('USAGE');
  }
  const root = resolveCanonicalWorkspaceRoot(workspace);
  const r = mode === 'scan' ? scanRecovery(data,root) :
    await rollbackPatch({workspace_root:root, plugin_data_dir:data, batch_id:id, recovery:mode});
  if (Array.isArray(r.conflicts) && r.conflicts.length) {
    console.log(JSON.stringify({status:r.status, conflicts:r.conflicts.length, action:'MANUAL_REVIEW',
      details:r.conflicts.slice(0,50).map(conflictDetail)}));
    process.exitCode = 2;
  } else console.log(JSON.stringify(r));
} catch (err) {
  console.error(err.message === 'USAGE'
    ? 'Use recover.mjs scan|inspect|recover ABS_WORKSPACE ABS_DATA [BATCH_ID].'
    : JSON.stringify({status:refusal(err),action:'MANUAL_REVIEW'}));
  process.exitCode = 1;
}
