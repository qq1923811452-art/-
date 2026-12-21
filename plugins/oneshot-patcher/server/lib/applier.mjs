import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import {readFile as readBoundFile} from './bound-file.mjs';
import {
  assertNotSymlinkTarget,
  atomicWriteBuffer,
  atomicWriteJson,
  isBinaryPath,
  isLikelyBinaryBuffer,
  normalizeToLf,
  pruneOldEntries,
  resolveCanonicalWorkspaceRoot,
  resolveInsideWorkspace,
  resolvePluginDataDir,
  resolveWorkspaceRoot,
  sameWorkspaceRoot,
  sha256Buffer,
  toPosixRel,
  validateBatchId,
  validateBundleId,
} from './paths.mjs';
import {
  hasUnauthorizedRedactedPlaceholder,
  isBlockedSecretFile,
  redactSecrets,
  scrubKnownSecrets,
} from './secrets.mjs';
import {
  makeBatchLockKey,
  makeBundleLockKey,
  makeFileLockKey,
  withLocks,
} from './locks.mjs';
import { applyHashlineEdits, buildHashlineWindow, lineHash2 } from './hashline.mjs';
import { applySearchReplaceEdits, buildLocalWindow } from './fuzzy-patch.mjs';
import { checkSyntaxDiff } from './treesitter.mjs';
import {
  getRecordedDeltaHash,
  loadBundleMeta,
  resolveBundleHashState,
  validateBundleChainLocked,
  validateBundleMainBinding,
} from './packer.mjs';
import { assertVisibleEdits, readEditorRestrictions } from './visible-grants.mjs';

const UTF8_BOM = Buffer.from([0xef, 0xbb, 0xbf]);
const utf8FatalDecoder = new TextDecoder('utf-8', { fatal: true });
const DELTA_ID_RE = /^(bnd_\d{14}_[0-9a-f]{6})-delta-(\d+)$/;
const RAW = Symbol('pinned local workflow');
const RAW_BUNDLE_LIMIT = 4 * 1024 * 1024;

// Repeat bounded reads inside the editor locks, including for unsliced targets.
export function preflightRawBatch(params, pin) {
  if (!params.bundle_id || !pin) throw new Error('Missing Raw binding');
  return applyPatchBatch({...params, dry_run:true, [RAW]:{pin}});
}

// Only the local workflow can supply this additional guard, never MCP arguments.
export function applyReviewedBatch(dry,pin,recheck) {
  if (!dry.bundle_id || !dry.dry_run || !dry.atomic_all || !dry.strict_syntax_check ||
      dry.skip_syntax_check || typeof recheck !== 'function') throw new Error('Invalid reviewed dry run');
  return applyPatchBatch({...dry,dry_run:false,[RAW]:{pin,recheck}});
}

const UNSETTLED_MANIFEST_STATUSES = new Set([
  'PREPARED',
  'COMMITTING',
  'ROLLING_BACK',
  'RECOVERY_REQUIRED',
]);

class CommitConflictError extends Error {
  constructor(conflict) {
    super(conflict.reason || `File changed before commit: ${conflict.path}`);
    this.name = 'CommitConflictError';
    this.conflict = conflict;
  }
}

class RollbackConflictError extends Error {
  constructor(conflict) {
    super(conflict.reason || `File changed during rollback: ${conflict.path}`);
    this.name = 'RollbackConflictError';
    this.conflict = conflict;
  }
}

class CompensationConflictError extends Error {
  constructor(conflict) {
    super(conflict.reason || `External change detected during compensation: ${conflict.path}`);
    this.name = 'CompensationConflictError';
    this.conflict = conflict;
  }
}

function validateDeltaId(rawDeltaId) {
  const id = String(rawDeltaId || '').trim();
  const m = id.match(DELTA_ID_RE);
  if (!m) {
    throw new Error(`Invalid delta_id: "${id}"`);
  }
  return { deltaId: id, parentBundleId: m[1] };
}

function hasUtf8BomBytes(buf) {
  return (
    Buffer.isBuffer(buf) &&
    buf.length >= 3 &&
    buf[0] === 0xef &&
    buf[1] === 0xbb &&
    buf[2] === 0xbf
  );
}

function decodeStrictUtf8PreservingBom(buf) {
  const hasBom = hasUtf8BomBytes(buf);
  const bodyBuf = hasBom ? buf.subarray(3) : buf;
  try {
    return { ok: true, text: utf8FatalDecoder.decode(bodyBuf), hasBom };
  } catch {
    return { ok: false, text: null, hasBom };
  }
}

function encodeUtf8WithBom(text, preserveBom) {
  const clean = preserveBom && text.startsWith('\uFEFF') ? text.slice(1) : text;
  const bodyBuf = Buffer.from(clean, 'utf8');
  return preserveBom ? Buffer.concat([UTF8_BOM, bodyBuf]) : bodyBuf;
}

export function getSnapshotsDir(pluginDataDir = '') {
  const dir = path.join(resolvePluginDataDir(pluginDataDir), 'snapshots');
  fs.mkdirSync(dir, { recursive: true });
  return dir;
}

function makeBatchId() {
  const ts = new Date().toISOString().replace(/[-:.TZ]/g, '').slice(0, 14);
  const rand = crypto.randomBytes(3).toString('hex');
  return `bat_${ts}_${rand}`;
}

function isSafeBackupName(name) {
  return typeof name === 'string' && name.length > 0 && path.basename(name) === name && !name.includes('..');
}

function splitDisplayLines(text) {
  const lf = normalizeToLf(String(text ?? ''));
  const hasTrailing = lf.endsWith('\n');
  return hasTrailing ? lf.slice(0, -1).split('\n') : (lf.length === 0 ? [] : lf.split('\n'));
}

function readSnapshot(dir, id) {
  const file = path.join(dir, 'manifest.json');
  if (!fs.lstatSync(path.dirname(dir)).isDirectory() || !fs.lstatSync(dir).isDirectory() ||
      !fs.lstatSync(file).isFile()) throw new Error('Invalid snapshot path');
  const m = JSON.parse(fs.readFileSync(file, 'utf8'));
  if (m.batch_id !== id || typeof m.workspace_root !== 'string' || !path.isAbsolute(m.workspace_root)) {
    throw new Error('Invalid snapshot binding');
  }
  return m;
}

// Advisory only. An active writer may still own the batch lock at scan time.
export function scanRecovery(pluginDataDir, workspaceRoot = resolveWorkspaceRoot()) {
  const dir = path.join(resolvePluginDataDir(pluginDataDir), 'snapshots');
  const pending = [];
  let unreadable = 0;
  if (fs.existsSync(dir)) {
    if (!fs.lstatSync(dir).isDirectory()) throw new Error('Invalid snapshots directory');
    for (const id of fs.readdirSync(dir)) {
      if (!id.startsWith('bat_')) continue;
      try {
        if (validateBatchId(id) !== id) throw new Error();
        const m = readSnapshot(path.join(dir, id), id);
        if (UNSETTLED_MANIFEST_STATUSES.has(m.status) && sameWorkspaceRoot(workspaceRoot, m.workspace_root)) {
          pending.push({batch_id: id, status: m.status, action: 'INSPECT_UNDER_LOCK'});
        }
      } catch { unreadable++; }
    }
  }
  return {pending, unreadable};
}

export function listRecentBatches(pluginDataDir = '', limit = 25, { workspaceRoot = '' } = {}) {
  const dir = getSnapshotsDir(pluginDataDir);
  const rawFilterRoot = workspaceRoot === undefined || workspaceRoot === null ? '' : String(workspaceRoot);
  const filterRoot = rawFilterRoot.trim().length > 0 ? rawFilterRoot : '';
  const entries = [];
  for (const name of fs.readdirSync(dir)) {
    try {
      const m = readSnapshot(path.join(dir, name), name);
      if (filterRoot && (!m?.workspace_root || !sameWorkspaceRoot(m.workspace_root, filterRoot))) {
        continue;
      }
      entries.push(m);
    } catch {}
  }
  return entries
    .sort((a, b) => String(b.created_at || '').localeCompare(String(a.created_at || '')))
    .slice(0, limit);
}

function entryAction(entry) {
  if (entry.action !== undefined) {
    if (entry.action === 'modify' || entry.action === 'create' || entry.action === 'delete') {
      return entry.action;
    }
    return 'invalid';
  }
  if (entry.create_file === true) return 'create';
  if (entry.delete_file === true) return 'delete';
  return 'modify';
}

function extractEntryHunks(entry, entryIndex) {
  if ('hunks' in entry) {
    if (!Array.isArray(entry.hunks) || entry.hunks.length === 0) {
      return { ok: false, reason: 'Empty or invalid "hunks" array is not allowed.' };
    }
    return {
      ok: true,
      hunks: entry.hunks.map((h, hIdx) =>
        h && typeof h === 'object' ? { ...h, _entryIndex: entryIndex, _hunkIndex: hIdx } : h,
      ),
    };
  }
  if ('diff' in entry) {
    if (typeof entry.diff !== 'string' || entry.diff.trim().length === 0) {
      return { ok: false, reason: 'Empty or invalid "diff" string is not allowed.' };
    }
    return {
      ok: true,
      hunks: [{ diff: entry.diff, _entryIndex: entryIndex, _hunkIndex: 0 }],
    };
  }
  return {
    ok: true,
    hunks: [{ ...entry, _entryIndex: entryIndex, _hunkIndex: 0 }],
  };
}

function redactSyntaxErrorsFromSource(errors, workingText, secretFragments = []) {
  if (!Array.isArray(errors) || errors.length === 0) return [];
  const redactedWorking = scrubKnownSecrets(workingText ?? '', secretFragments);
  const redactedLines = splitDisplayLines(redactedWorking);
  return errors.map((e) => {
    const ln = Number(e?.line);
    const safeSnippet = Number.isInteger(ln) && ln >= 1 && ln <= redactedLines.length
      ? redactedLines[ln - 1].trim().slice(0, 120)
      : scrubKnownSecrets(String(e?.snippet || ''), secretFragments).slice(0, 120);
    return { ...e, snippet: safeSnippet };
  });
}

function buildSanitizedDiskFailures({
  failures,
  rel,
  entries,
  format,
  diskDisplayLines,
  mutatedBeforeFailure,
  workingLineCount,
  secretFragments,
}) {
  const affectedEntryIndices = entries.map((e) => e._entryIndex);
  const hasDiskSnapshot = Array.isArray(diskDisplayLines);

  return failures.map((f) => {
    const {
      failure_line: failureLine,
      stale_anchor_kind: staleKind,
      stale_anchor_value: staleAnchor,
      ...rest
    } = f;

    const out = {
      path: rel,
      ...rest,
      file_discarded: true,
      affected_entry_indices: affectedEntryIndices,
      hint: 'Entire file remained untouched on disk; retry all edits for this file against disk state.',
    };

    if (!hasDiskSnapshot) {
      delete out.actual_line;
      delete out.local_window;
      if (staleKind && staleAnchor) {
        out.reason = `Stale ${staleKind} ${staleAnchor}: mismatch against uncommitted in-memory edits (target does not exist on disk).`;
      } else {
        out.reason = scrubKnownSecrets(out.reason || '', secretFragments);
      }
      return out;
    }

    const lineCenter =
      Number.isInteger(failureLine) && failureLine >= 1
        ? failureLine
        : (out.local_window && typeof out.local_window.from_line === 'number'
            ? Math.floor((out.local_window.from_line + out.local_window.to_line) / 2) || 1
            : 1);

    if (out.local_window || mutatedBeforeFailure) {
      out.local_window = format === 'selective_hashline'
        ? buildHashlineWindow(diskDisplayLines, lineCenter)
        : buildLocalWindow(diskDisplayLines, lineCenter);
    }

    if (mutatedBeforeFailure) {
      const lineMappingReliable =
        Number.isInteger(workingLineCount) &&
        workingLineCount === diskDisplayLines.length &&
        Number.isInteger(failureLine) &&
        failureLine >= 1 &&
        failureLine <= diskDisplayLines.length;

      if (staleKind && staleAnchor) {
        if (lineMappingReliable) {
          const safeDiskLine = diskDisplayLines[failureLine - 1];
          const safeDiskHash = lineHash2(safeDiskLine);
          out.actual_line = `${failureLine}:${safeDiskHash}|${safeDiskLine}`;
          out.reason = `Stale ${staleKind} ${staleAnchor}: disk line ${failureLine} has hash ${safeDiskHash} (earlier in-memory edits for this file were discarded).`;
        } else {
          delete out.actual_line;
          out.reason = `Stale ${staleKind} ${staleAnchor}: anchor failed after earlier in-memory edits; file remains unchanged on disk (inspect local_window).`;
        }
      } else {
        delete out.actual_line;
        out.reason = scrubKnownSecrets(out.reason || '', secretFragments);
      }
    } else {
      if (typeof out.actual_line === 'string') {
        out.actual_line = scrubKnownSecrets(out.actual_line, secretFragments);
      }
      if (out.local_window && typeof out.local_window.snippet === 'string') {
        out.local_window = {
          ...out.local_window,
          snippet: scrubKnownSecrets(out.local_window.snippet, secretFragments),
        };
      }
      out.reason = scrubKnownSecrets(out.reason || '', secretFragments);
    }

    return out;
  });
}

function verifyPlanPreconditionSync(workspaceRoot, plan) {
  try {
    assertNotSymlinkTarget(workspaceRoot, plan.abs);
  } catch (symErr) {
    return { path: plan.rel, reason: symErr.message };
  }

  let curStat = null;
  try {
    curStat = fs.lstatSync(plan.abs);
  } catch (err) {
    if (err?.code !== 'ENOENT') throw err;
  }

  const existsNow = curStat !== null && curStat.isFile();
  if (plan.existedBefore) {
    if (!existsNow) {
      return {
        path: plan.rel,
        expected_sha256: plan.beforeSha256,
        actual_sha256: null,
        reason: curStat ? 'Target path is no longer a regular file.' : 'File disappeared before commit.',
      };
    }
    const curMode = curStat.mode & 0o777;
    if (process.platform !== 'win32' && plan.originalMode !== null && curMode !== plan.originalMode) {
      return {
        path: plan.rel,
        expected_mode: plan.originalMode.toString(8),
        actual_mode: curMode.toString(8),
        reason: 'File permissions changed on disk before commit.',
      };
    }
    const curSha = sha256Buffer(fs.readFileSync(plan.abs));
    if (curSha !== plan.beforeSha256) {
      return {
        path: plan.rel,
        expected_sha256: plan.beforeSha256,
        actual_sha256: curSha,
        reason: 'File changed on disk before commit.',
      };
    }
  } else if (curStat !== null) {
    return {
      path: plan.rel,
      expected_sha256: null,
      reason: 'File was created externally before commit.',
    };
  }
  return null;
}

function verifyRollbackTargetUnchangedSync(workspaceRoot, op) {
  try {
    assertNotSymlinkTarget(workspaceRoot, op.abs);
  } catch (symErr) {
    return { path: op.entry.path, reason: symErr.message };
  }

  let curStat = null;
  try {
    curStat = fs.lstatSync(op.abs);
  } catch (err) {
    if (err?.code !== 'ENOENT') throw err;
  }

  const expectedExists = op.currentBuf !== null;
  if (!expectedExists) {
    if (curStat !== null) {
      return {
        path: op.entry.path,
        reason: 'File was created externally during rollback; refusing to overwrite.',
      };
    }
    return null;
  }

  if (!curStat || !curStat.isFile()) {
    return {
      path: op.entry.path,
      expected_sha256: op.currentSha256,
      actual_sha256: null,
      reason: curStat ? 'Target path is no longer a regular file during rollback.' : 'File disappeared during rollback.',
    };
  }

  const curMode = curStat.mode & 0o777;
  if (process.platform !== 'win32' && op.currentMode !== null && curMode !== op.currentMode) {
    return {
      path: op.entry.path,
      expected_mode: op.currentMode.toString(8),
      actual_mode: curMode.toString(8),
      reason: 'File permissions changed externally during rollback.',
    };
  }

  const curSha = sha256Buffer(fs.readFileSync(op.abs));
  if (curSha !== op.currentSha256) {
    return {
      path: op.entry.path,
      expected_sha256: op.currentSha256,
      actual_sha256: curSha,
      reason: 'File was modified externally during rollback.',
    };
  }
  return null;
}

function verifyCommittedPlanStillIntactSync(workspaceRoot, plan) {
  try {
    assertNotSymlinkTarget(workspaceRoot, plan.abs);
  } catch (symErr) {
    throw new CompensationConflictError({
      path: plan.rel,
      preserved_external: true,
      reason: symErr.message,
    });
  }

  let curStat = null;
  try {
    curStat = fs.lstatSync(plan.abs);
  } catch (err) {
    if (err?.code !== 'ENOENT') throw err;
  }

  if (plan.action === 'delete') {
    if (curStat !== null) {
      throw new CompensationConflictError({
        path: plan.rel,
        preserved_external: true,
        reason: 'Deleted file was recreated externally before rollback; left intact.',
      });
    }
    return;
  }

  if (!plan.existedBefore && curStat === null) {
    return;
  }

  if (!curStat || !curStat.isFile()) {
    throw new CompensationConflictError({
      path: plan.rel,
      preserved_external: true,
      reason: 'Committed file disappeared or changed type before rollback; left intact.',
    });
  }

  const curMode = curStat.mode & 0o777;
  if (process.platform !== 'win32' && plan.afterMode !== null && curMode !== plan.afterMode) {
    throw new CompensationConflictError({
      path: plan.rel,
      preserved_external: true,
      expected_mode: plan.afterMode.toString(8),
      actual_mode: curMode.toString(8),
      reason: 'Committed file permissions changed externally during failure recovery; preserved external permissions.',
    });
  }

  const curBuf = fs.readFileSync(plan.abs);
  if (plan.afterSha256 && sha256Buffer(curBuf) !== plan.afterSha256) {
    throw new CompensationConflictError({
      path: plan.rel,
      preserved_external: true,
      expected_sha256: plan.afterSha256,
      actual_sha256: sha256Buffer(curBuf),
      reason: 'Committed file was modified externally during failure recovery; preserved external edit.',
    });
  }
}

function verifyRestoredOpStillAtBeforeSync(workspaceRoot, op) {
  try {
    assertNotSymlinkTarget(workspaceRoot, op.abs);
  } catch (symErr) {
    throw new CompensationConflictError({
      path: op.entry.path,
      preserved_external: true,
      reason: symErr.message,
    });
  }

  let curStat = null;
  try {
    curStat = fs.lstatSync(op.abs);
  } catch (err) {
    if (err?.code !== 'ENOENT') throw err;
  }

  if (!op.entry.existed_before) {
    if (curStat !== null) {
      throw new CompensationConflictError({
        path: op.entry.path,
        preserved_external: true,
        reason: 'File was recreated externally after rollback removal; preserved external file.',
      });
    }
    return;
  }

  const existsNow = curStat !== null && curStat.isFile();
  const curBuf = existsNow ? fs.readFileSync(op.abs) : null;
  const curMode = existsNow ? (curStat.mode & 0o777) : null;

  if (!isAlreadyAtBeforeState(op.entry, existsNow, curBuf, curMode)) {
    throw new CompensationConflictError({
      path: op.entry.path,
      preserved_external: true,
      reason: 'File was modified externally after being restored during rollback; preserved external edit.',
    });
  }
}

/**
 * Updates ONLY bundleMeta.workspace_file_hashes (informational tracking of latest disk state).
 * Uses resolveBundleHashState so legacy uncertain paths are NEVER promoted into baseline_file_hashes
 * (F02, F03, B15, B20).
 */
function updateBundleWorkspaceHashesLocked(bundleId, pluginDataDir, updates, lastBatchId = null) {
  if (!bundleId) return;
  try {
    const meta = loadBundleMeta(bundleId, pluginDataDir);
    if (!meta) return;
    const { trustedBaselines, uncertainPaths } = resolveBundleHashState(meta);
    const baseWorkspace = {
      ...(meta.workspace_file_hashes || meta.file_hashes || trustedBaselines),
    };
    for (const [rel, shaOrNull] of Object.entries(updates)) {
      if (shaOrNull === null) delete baseWorkspace[rel];
      else baseWorkspace[rel] = shaOrNull;
    }
    meta.baseline_file_hashes = trustedBaselines;
    if (uncertainPaths.size > 0) {
      meta.uncertain_baseline_paths = [...uncertainPaths];
    }
    meta.workspace_file_hashes = baseWorkspace;
    if (lastBatchId) meta.last_applied_batch_id = lastBatchId;
    const metaPath = path.join(resolvePluginDataDir(pluginDataDir), 'bundles', `${bundleId}.meta.json`);
    atomicWriteJson(metaPath, meta);
  } catch {}
}

function shouldSkipSnapshotPrune(item) {
  for (const p of item.paths || []) {
    const manifestPath = path.join(p, 'manifest.json');
    if (!fs.existsSync(manifestPath)) continue;
    try {
      const m = JSON.parse(fs.readFileSync(manifestPath, 'utf8'));
      if (UNSETTLED_MANIFEST_STATUSES.has(m?.status)) {
        return true;
      }
    } catch {
      return true;
    }
  }
  return false;
}

function compensateFailedApplyLocked({
  workspaceRoot,
  manifest,
  manifestPath,
  snapDir,
  appliedPlans,
  uncertainPlan = null,
  externallyReplacedPlan = null,
  causeErr,
}) {
  const committedSet = new Set(appliedPlans.map((p) => p.rel));
  const revertedFiles = [...new Set(Array.isArray(manifest.reverted_files) ? manifest.reverted_files : [])];
  const compensationConflicts = [];
  let manifestPersistError = null;

  function persistManifestObj(obj) {
    try {
      atomicWriteJson(manifestPath, obj);
      return true;
    } catch (err) {
      manifestPersistError = err;
      return false;
    }
  }

  manifest.status = 'ROLLING_BACK';
  manifest.rolled_back = false;
  delete manifest.rolled_back_at;
  manifest.committed_files = [...committedSet];
  manifest.reverted_files = [...revertedFiles];
  manifest.error = causeErr?.message || String(causeErr);
  persistManifestObj(manifest);

  if (externallyReplacedPlan) {
    compensationConflicts.push({
      path: externallyReplacedPlan.rel,
      preserved_external: true,
      reason: causeErr?.cleanupSkippedReason ||
        'Target path was replaced or modified externally during exclusive publish failure; preserved external file.',
    });
  } else if (uncertainPlan) {
    committedSet.add(uncertainPlan.rel);
    manifest.committed_files = [...committedSet];
    compensationConflicts.push({
      path: uncertainPlan.rel,
      reason: `Target publish/cleanup failed in an uncertain state (${causeErr?.cleanupError || causeErr?.message}); manual inspection or recovery required.`,
    });
  }

  let unsettledRemovingCreatedFile = null;

  for (let i = appliedPlans.length - 1; i >= 0; i--) {
    const plan = appliedPlans[i];
    if (revertedFiles.includes(plan.rel)) continue;

    const assertStillCommittedNow = () => verifyCommittedPlanStillIntactSync(workspaceRoot, plan);
    let unlinkAttempted = false;

    try {
      assertStillCommittedNow();

      if (!plan.existedBefore) {
        if (fs.existsSync(plan.abs)) {
          // I02 / I12: Persist removing_created_file intent BEFORE unlinkSync; NEVER unlink if persist fails
          manifest.removing_created_file = plan.rel;
          manifestPersistError = null;
          if (!persistManifestObj(manifest)) {
            manifest.removing_created_file = null;
            compensationConflicts.push({
              path: plan.rel,
              reason: `Failed to persist deletion intent before removing created file: ${manifestPersistError?.message || 'manifest write failed'}`,
            });
            continue;
          }

          // I13: Re-verify target AFTER persisting intent, immediately before unlinkSync
          assertStillCommittedNow();

          unlinkAttempted = true;
          fs.unlinkSync(plan.abs);
          revertedFiles.push(plan.rel);
          manifest.reverted_files = [...revertedFiles];
          manifest.removing_created_file = null;
          manifestPersistError = null;
          if (!persistManifestObj(manifest)) {
            // I02 / I15: Keep removing_created_file intent unsettled & stop further created-file removals
            // so a subsequent created file cannot overwrite the single intent slot.
            manifest.removing_created_file = plan.rel;
            unsettledRemovingCreatedFile = plan.rel;
            compensationConflicts.push({
              path: plan.rel,
              reason: `Created file was removed but persisting reverted state failed: ${manifestPersistError?.message || 'manifest write failed'}`,
            });
            break;
          }
          continue;
        }

        revertedFiles.push(plan.rel);
        manifest.reverted_files = [...revertedFiles];
        persistManifestObj(manifest);
        continue;
      }

      const bakPath = path.join(snapDir, 'files', plan.backupFile);
      const bakBuf = fs.readFileSync(bakPath);
      if (plan.beforeSha256 && sha256Buffer(bakBuf) !== plan.beforeSha256) {
        compensationConflicts.push({
          path: plan.rel,
          reason: 'Snapshot backup hash mismatch during automatic compensation.',
        });
        continue;
      }

      atomicWriteBuffer(plan.abs, bakBuf, {
        mode: plan.originalMode,
        exclusive: plan.action === 'delete',
        beforePublish: assertStillCommittedNow,
      });

      revertedFiles.push(plan.rel);
      manifest.reverted_files = [...revertedFiles];
      persistManifestObj(manifest);
    } catch (compErr) {
      if (compErr instanceof CompensationConflictError) {
        if (!unlinkAttempted && manifest.removing_created_file === plan.rel) {
          // I13: Conflict caught BEFORE unlinkSync ran -> clear unused intent
          manifest.removing_created_file = null;
        }
        compensationConflicts.push(compErr.conflict);
      } else {
        compensationConflicts.push({
          path: plan.rel,
          reason: `Compensation failed: ${compErr.message}`,
        });
        if (unlinkAttempted) {
          // I15: unlinkSync failed in an uncertain state -> keep removing_created_file intent
          // intact and stop further removals so the single intent slot is never overwritten.
          manifest.removing_created_file = plan.rel;
          unsettledRemovingCreatedFile = plan.rel;
          break;
        }
        if (manifest.removing_created_file === plan.rel) {
          manifest.removing_created_file = null;
        }
      }
    }
  }

  const finalStatus = compensationConflicts.length === 0 ? 'ROLLED_BACK' : 'RECOVERY_REQUIRED';
  const finalManifest = {
    ...manifest,
    in_progress_file: null,
    removing_created_file: unsettledRemovingCreatedFile,
    status: finalStatus,
    rolled_back: compensationConflicts.length === 0,
    reverted_files: [...revertedFiles],
  };
  if (compensationConflicts.length === 0) {
    finalManifest.rolled_back_at = new Date().toISOString();
    delete finalManifest.compensation_conflicts;
  } else {
    delete finalManifest.rolled_back_at;
    finalManifest.compensation_conflicts = compensationConflicts;
  }

  manifestPersistError = null;
  persistManifestObj(finalManifest);

  return {
    revertedFiles,
    compensationConflicts,
    manifestPersistError,
    finalStatus,
  };
}

/**
 * Stage 3: Deterministic 0-Token Atomic Patch Application
 */
export async function applyPatchBatch(params = {}) {
  const pluginDataDir = resolvePluginDataDir(params.plugin_data_dir);
  const rawBundleId = params.bundle_id !== undefined && params.bundle_id !== null
    ? String(params.bundle_id).trim()
    : '';
  const rawDeltaId = params.delta_id !== undefined && params.delta_id !== null
    ? String(params.delta_id).trim()
    : '';
  const rawFileEdits = Array.isArray(params.edits) ? params.edits : [];

  let bundleId = null;
  let deltaId = null;

  if (rawDeltaId) {
    const parsedDelta = validateDeltaId(rawDeltaId);
    deltaId = parsedDelta.deltaId;
    if (rawBundleId) {
      bundleId = validateBundleId(rawBundleId);
      if (bundleId !== parsedDelta.parentBundleId) {
        throw new Error(`delta_id "${deltaId}" does not belong to bundle_id "${bundleId}"`);
      }
    } else {
      bundleId = parsedDelta.parentBundleId;
    }
  } else if (rawBundleId) {
    bundleId = validateBundleId(rawBundleId);
  }

  // Validate any per-edit delta_id values up front so parent bundle mismatches fail fast
  for (let eIdx = 0; eIdx < rawFileEdits.length; eIdx++) {
    const entry = rawFileEdits[eIdx];
    const entryRawDelta = entry && typeof entry === 'object' && entry.delta_id !== undefined && entry.delta_id !== null
      ? String(entry.delta_id).trim()
      : '';
    if (entryRawDelta) {
      const parsedEntryDelta = validateDeltaId(entryRawDelta);
      if (bundleId) {
        if (bundleId !== parsedEntryDelta.parentBundleId) {
          throw new Error(
            `Edit #${eIdx} delta_id "${parsedEntryDelta.deltaId}" does not belong to bundle_id "${bundleId}"`,
          );
        }
      } else {
        bundleId = parsedEntryDelta.parentBundleId;
      }
    }
  }

  const rawExplicitWorkspace =
    params.workspace_root !== undefined && params.workspace_root !== null
      ? String(params.workspace_root)
      : '';
  const explicitWorkspaceRoot = rawExplicitWorkspace.trim().length > 0 ? rawExplicitWorkspace : '';

  // H02: Bind permanently to canonical physical workspace root (preferring bundle's validated bound root)
  let workspaceRoot;
  if (bundleId) {
    const preBound = validateBundleMainBinding({
      bundleId,
      maxBytes: params[RAW] ? RAW_BUNDLE_LIMIT : undefined,
      pluginDataDir,
      workspaceRoot: explicitWorkspaceRoot || null,
      requireWorkspaceOwnership: false,
      checkExplicitWorkspace: Boolean(explicitWorkspaceRoot),
      allowMissingLegacyXml: true,
      notFoundMessage: `Bundle not found: ${bundleId}`,
    });
    workspaceRoot = preBound.canonicalWorkspaceRoot;
  } else {
    workspaceRoot = resolveCanonicalWorkspaceRoot(explicitWorkspaceRoot);
  }
  if (rawFileEdits.length === 0) {
    return {
      status: 'NO_OP',
      batch_id: null,
      applied_files: [],
      failed_hunks: [],
      syntax_errors: [],
      syntax_checks: [],
      stale_conflicts: [],
    };
  }

  const groupedByFile = new Map();
  for (let eIdx = 0; eIdx < rawFileEdits.length; eIdx++) {
    const entry = rawFileEdits[eIdx];
    if (!entry || typeof entry !== 'object' || typeof entry.path !== 'string' || !entry.path.trim()) {
      throw new Error(`Invalid edit entry at index ${eIdx}: missing non-empty "path"`);
    }
    const abs = resolveInsideWorkspace(workspaceRoot, entry.path);
    const rel = toPosixRel(workspaceRoot, abs);
    if (!groupedByFile.has(rel)) {
      groupedByFile.set(rel, { abs, rel, entries: [] });
    }
    groupedByFile.get(rel).entries.push({ ...entry, _entryIndex: eIdx });
  }

  // C15: Pre-allocate batchId and hold Tier 1 batch lock jointly with Tier 2 bundle & Tier 3 file locks
  const preallocatedBatchId = params.dry_run ? null : makeBatchId();
  const lockKeys = [];
  if (preallocatedBatchId) lockKeys.push(makeBatchLockKey(pluginDataDir, preallocatedBatchId));
  if (bundleId) lockKeys.push(makeBundleLockKey(pluginDataDir, bundleId));
  for (const { abs } of groupedByFile.values()) {
    lockKeys.push(makeFileLockKey(abs));
  }

  const syntaxChecks = [];
  const batchResult = await withLocks(
    lockKeys,
    () => applyPatchBatchLocked({
      params,
      pluginDataDir,
      bundleId,
      deltaId,
      batchId: preallocatedBatchId,
      workspaceRoot,
      explicitWorkspaceRoot,
      groupedByFile,
      syntaxChecks,
    }),
    { pluginDataDir },
  );
  return { ...batchResult, syntax_checks: syntaxChecks };
}

async function applyPatchBatchLocked({
  params,
  pluginDataDir,
  bundleId,
  deltaId,
  batchId: preallocatedBatchId,
  workspaceRoot,
  explicitWorkspaceRoot,
  groupedByFile,
  syntaxChecks,
}) {
  let bundleMeta = null;
  let restrictions = null;
  if (bundleId) {
    const lockedBound = validateBundleMainBinding({
      bundleId,
      maxBytes: params[RAW] ? RAW_BUNDLE_LIMIT : undefined,
      pluginDataDir,
      workspaceRoot: explicitWorkspaceRoot || null,
      requireWorkspaceOwnership: false,
      checkExplicitWorkspace: Boolean(explicitWorkspaceRoot),
      allowMissingLegacyXml: true,
      notFoundMessage: `Bundle not found: ${bundleId}`,
    });
    if (!sameWorkspaceRoot(workspaceRoot, lockedBound.canonicalWorkspaceRoot)) {
      throw new Error(
        `Bundle ${bundleId} workspace binding changed before lock acquisition ("${workspaceRoot}" vs "${lockedBound.canonicalWorkspaceRoot}")`,
      );
    }
    bundleMeta = lockedBound.meta;
    if (params[RAW] && (!lockedBound.isIntegrityTracked || bundleMeta.bundle_xml_sha256 !== params[RAW].pin)) {
      throw new Error(params.dry_run ? 'Pinned Raw bundle changed before staging' :
        'Reviewed inputs or syntax coverage changed before commit');
    }
    if (lockedBound.isIntegrityTracked) {
      restrictions = readEditorRestrictions(lockedBound.mainXmlText, workspaceRoot);
    }
  }

  const deltasById = new Map();
  for (const d of Array.isArray(bundleMeta?.deltas) ? bundleMeta.deltas : []) {
    if (d && typeof d.delta_id === 'string') deltasById.set(d.delta_id, d);
  }

  let topLevelDeltaEntry = null;
  if (deltaId) {
    topLevelDeltaEntry = deltasById.get(deltaId) || null;
    if (!topLevelDeltaEntry) {
      throw new Error(`Delta not found in bundle ${bundleId}: ${deltaId}`);
    }
  }

  // F02/F03/B15: Unified baseline classification across modern & legacy bundle metadata
  const { trustedBaselines, uncertainPaths } = bundleMeta
    ? resolveBundleHashState(bundleMeta)
    : { trustedBaselines: {}, uncertainPaths: new Set() };

  const defaultFormat = params.format || bundleMeta?.edit_format || 'selective_hashline';
  const dryRun = Boolean(params.dry_run);
  const skipSyntaxCheck = Boolean(params.skip_syntax_check);
  const strictSyntaxCheck = Boolean(params.strict_syntax_check);
  const atomicAll = params.atomic_all === true;
  const allowPartialOnSyntaxError = params.allow_partial_on_syntax_error === true;

  const staleConflicts = [];
  // Only a hunk-aware check can supply hunk_index; zero is a real first hunk.
  const failedHunks = [];
  const syntaxErrors = [];
  const unchangedFiles = [];
  const preparedPlans = [];

  for (const { abs, rel, entries } of groupedByFile.values()) {
    const affectedEntryIndices = entries.map((e) => e._entryIndex);

    if (isBlockedSecretFile(rel)) {
      failedHunks.push({
        path: rel,
        entry_index: entries[0]._entryIndex,
        file_discarded: true,
        affected_entry_indices: affectedEntryIndices,
        reason: `Refusing to modify protected secret file: ${rel}`,
      });
      continue;
    }

    try {
      assertNotSymlinkTarget(workspaceRoot, abs);
    } catch (symErr) {
      failedHunks.push({
        path: rel,
        entry_index: entries[0]._entryIndex,
        file_discarded: true,
        affected_entry_indices: affectedEntryIndices,
        reason: symErr.message,
      });
      continue;
    }

    let lstat = null;
    try {
      lstat = fs.lstatSync(abs);
    } catch (err) {
      if (err?.code !== 'ENOENT') throw err;
    }

    if (lstat && !lstat.isFile()) {
      failedHunks.push({
        path: rel,
        entry_index: entries[0]._entryIndex,
        file_discarded: true,
        affected_entry_indices: affectedEntryIndices,
        reason: `Target path exists and is not a regular file: ${rel}`,
      });
      continue;
    }

    const existsOnDisk = lstat !== null;
    if (restrictions?.isSkeleton(rel)) {
      const first = entries[0];
      const reason = 'Main bundle skeleton is read-only; repack this file as an editable target.';
      // Keep an ordinary create collision batch-fatal, even in non-atomic mode.
      if (existsOnDisk && entryAction(first) === 'create' && !first.overwrite) {
        staleConflicts.push({ path: rel, entry_index: first._entryIndex, reason });
      } else {
        failedHunks.push({
          path: rel,
          entry_index: first._entryIndex,
          file_discarded: true,
          affected_entry_indices: affectedEntryIndices,
          reason,
        });
      }
      continue;
    }

    const originalBuf = !existsOnDisk ? null :
      params[RAW] ? readBoundFile(abs, 2 * 1024 * 1024) : fs.readFileSync(abs);
    const originalMode = existsOnDisk ? (lstat.mode & 0o777) : null;
    const actualSha = originalBuf !== null ? sha256Buffer(originalBuf) : null;

    const invalidActionEntry = entries.find((e) => entryAction(e) === 'invalid');
    if (invalidActionEntry) {
      failedHunks.push({
        path: rel,
        entry_index: invalidActionEntry._entryIndex,
        file_discarded: true,
        affected_entry_indices: affectedEntryIndices,
        reason: `Unknown action "${String(invalidActionEntry.action)}" for ${rel}`,
      });
      continue;
    }

    const explicitShas = [
      ...new Set(
        entries
          .map((e) => (typeof e.expected_sha256 === 'string' ? e.expected_sha256.trim() : ''))
          .filter(Boolean),
      ),
    ];
    if (explicitShas.length > 1) {
      staleConflicts.push({
        path: rel,
        expected_sha256_list: explicitShas,
        actual_sha256: actualSha,
        reason: 'Conflicting expected_sha256 values supplied across multiple entries for the same file.',
      });
      continue;
    }

    const entryDeltaIds = [
      ...new Set(
        entries
          .map((e) => (typeof e.delta_id === 'string' ? e.delta_id.trim() : ''))
          .filter(Boolean),
      ),
    ];
    if (entryDeltaIds.length > 1) {
      staleConflicts.push({
        path: rel,
        delta_id_list: entryDeltaIds,
        reason: 'Conflicting delta_id values supplied across multiple entries for the same file.',
      });
      continue;
    }

    let fileDeltaEntry = topLevelDeltaEntry;
    if (entryDeltaIds.length === 1) {
      fileDeltaEntry = deltasById.get(entryDeltaIds[0]) || null;
      if (!fileDeltaEntry) {
        throw new Error(`Delta not found in bundle ${bundleId}: ${entryDeltaIds[0]}`);
      }
    }

    const explicitExpected = explicitShas[0] || null;
    let expectedSha = explicitExpected;

    if (!expectedSha && bundleMeta) {
      const hasExplicitEntryDelta = entryDeltaIds.length === 1;
      const recordedDeltaHash = fileDeltaEntry ? getRecordedDeltaHash(fileDeltaEntry, rel) : null;
      const deltaDeclaresPath = Boolean(
        fileDeltaEntry &&
        Array.isArray(fileDeltaEntry.files) &&
        fileDeltaEntry.files.includes(rel),
      );

      if (recordedDeltaHash) {
        expectedSha = recordedDeltaHash;
      } else if (fileDeltaEntry && (hasExplicitEntryDelta || deltaDeclaresPath)) {
        // G03 + F02/F03: Never silently fall back to base bundle when a per-edit delta_id does not
        // cover `rel` or when the referenced delta lists `rel` without a valid recorded sha256.
        // Only a top-level default delta_id that does not list `rel` may continue to bundle baseline (G04).
        staleConflicts.push({
          path: rel,
          delta_id: fileDeltaEntry.delta_id,
          actual_sha256: actualSha,
          reason: deltaDeclaresPath
            ? `Delta "${fileDeltaEntry.delta_id}" does not record a valid per-delta sha256 for "${rel}"; re-read via a fresh delta or pass explicit expected_sha256.`
            : `Edit explicitly specified delta_id "${fileDeltaEntry.delta_id}", which does not cover "${rel}"; pass the matching delta_id, omit per-edit delta_id to check the bundle baseline, or pass explicit expected_sha256.`,
        });
        continue;
      } else if (uncertainPaths.has(rel)) {
        staleConflicts.push({
          path: rel,
          actual_sha256: actualSha,
          reason: `Path "${rel}" in bundle "${bundleId}" was affected by a legacy delta without per-delta hashes, so its baseline version cannot be verified. Pass explicit expected_sha256 or repack.`,
        });
        continue;
      } else {
        expectedSha = trustedBaselines[rel] || null;
      }
    }

    if (existsOnDisk) {
      if (expectedSha && expectedSha !== actualSha) {
        staleConflicts.push({
          path: rel,
          expected_sha256: expectedSha,
          actual_sha256: actualSha,
          reason: 'File modified on disk since expected version; refusing silent overwrite.',
        });
        continue;
      }
    } else if (expectedSha) {
      staleConflicts.push({
        path: rel,
        expected_sha256: expectedSha,
        actual_sha256: null,
        reason: 'Expected file version was deleted on disk; refusing silent recreate from stale context.',
      });
      continue;
    }

    const sliceGrant = restrictions?.sliceFor(rel);
    if (sliceGrant) {
      if (actualSha !== sliceGrant.sha) {
        staleConflicts.push({
          path: rel,
          expected_sha256: sliceGrant.sha,
          actual_sha256: actualSha,
          reason: existsOnDisk
            ? 'File modified on disk since sliced bundle snapshot; repack before editing.'
            : 'Expected sliced file was deleted on disk; repack before editing.',
        });
        continue;
      }

      if (fileDeltaEntry) {
        const deltaEntry = entries.find((e) => typeof e.delta_id === 'string' && e.delta_id.trim()) || entries[0];
        failedHunks.push({
          path: rel,
          entry_index: deltaEntry._entryIndex,
          file_discarded: true,
          affected_entry_indices: affectedEntryIndices,
          reason: `Sliced file "${rel}" cannot be modified via a delta; request a fresh pack.`,
        });
        continue;
      }

      const disallowedEntry = entries.find(
        (e) =>
          entryAction(e) !== 'modify' ||
          Boolean(e.overwrite) ||
          (e.format || defaultFormat) !== 'selective_hashline',
      );
      if (disallowedEntry) {
        const disallowedAction = entryAction(disallowedEntry);
        const disallowedFormat = disallowedEntry.format || defaultFormat;
        let reason;
        if (disallowedAction !== 'modify') {
          reason = `Sliced file "${rel}" only allows "modify" entries (got "${disallowedAction}").`;
        } else if (Boolean(disallowedEntry.overwrite)) {
          reason = `Sliced file "${rel}" does not allow overwrite.`;
        } else {
          reason = `Sliced file "${rel}" only allows selective_hashline edits (got "${disallowedFormat}").`;
        }
        failedHunks.push({
          path: rel,
          entry_index: disallowedEntry._entryIndex,
          file_discarded: true,
          affected_entry_indices: affectedEntryIndices,
          reason,
        });
        continue;
      }
    }

    if (entries.length === 1 && entryAction(entries[0]) === 'delete') {
      if (!existsOnDisk) {
        staleConflicts.push({
          path: rel,
          reason: 'Target file does not exist for deletion.',
        });
        continue;
      }
      preparedPlans.push({
        abs,
        rel,
        existedBefore: true,
        originalBuf,
        originalMode,
        afterMode: null,
        beforeSha256: actualSha,
        nextBuf: null,
        afterSha256: null,
        action: 'delete',
        matchTiers: [],
      });
      continue;
    }

    const isBinary = originalBuf !== null && (isBinaryPath(rel) || isLikelyBinaryBuffer(originalBuf));
    let originalText = null;
    let originalHadBom = false;
    if (originalBuf !== null) {
      const allCreateOverwrite = entries.every((e) => entryAction(e) === 'create' && e.overwrite === true);
      if (!allCreateOverwrite) {
        if (isBinary) {
          failedHunks.push({
            path: rel,
            entry_index: entries[0]._entryIndex,
            file_discarded: true,
            affected_entry_indices: affectedEntryIndices,
            reason: `Refusing text edit on binary file: ${rel}`,
          });
          continue;
        }
        const decoded = decodeStrictUtf8PreservingBom(originalBuf);
        if (!decoded.ok) {
          failedHunks.push({
            path: rel,
            entry_index: entries[0]._entryIndex,
            file_discarded: true,
            affected_entry_indices: affectedEntryIndices,
            reason: `Refusing text edit on non-UTF-8 file: ${rel}`,
          });
          continue;
        }
        originalText = decoded.text;
        originalHadBom = decoded.hasBom;
      }
    }

    const redactedOrig = originalText !== null ? redactSecrets(originalText) : null;
    const diskDisplayLines = redactedOrig !== null ? splitDisplayLines(redactedOrig.text) : null;
    const secretFragments = redactedOrig?.secretFragments || [];

    const firstAction = entryAction(entries[0]);
    const allModify = entries.every((e) => entryAction(e) === 'modify');
    const firstFormat = entries[0].format || defaultFormat;
    const sameFormat = entries.every((e) => (e.format || defaultFormat) === firstFormat);

    let workingText = originalText;
    let finalAction = firstAction;
    let replacedWholeFileViaCreate = false;
    let fileFailed = false;
    const matchTiers = [];
    const collectedSpans = [];

    if (allModify && sameFormat) {
      if (!existsOnDisk) {
        failedHunks.push({
          path: rel,
          entry_index: entries[0]._entryIndex,
          file_discarded: true,
          affected_entry_indices: affectedEntryIndices,
          reason: `Target file not found on disk: ${rel}`,
        });
        continue;
      }
      const mergedHunks = [];
      let extractErr = null;
      for (const entry of entries) {
        const ex = extractEntryHunks(entry, entry._entryIndex);
        if (!ex.ok) {
          extractErr = { entry_index: entry._entryIndex, reason: ex.reason };
          break;
        }
        mergedHunks.push(...ex.hunks);
      }
      if (extractErr) {
        failedHunks.push(
          ...buildSanitizedDiskFailures({
            failures: [extractErr],
            rel,
            entries,
            format: firstFormat,
            diskDisplayLines,
            mutatedBeforeFailure: false,
            workingLineCount: diskDisplayLines?.length ?? 0,
            secretFragments,
          }),
        );
        continue;
      }

      if (sliceGrant) {
        try {
          assertVisibleEdits(sliceGrant, mergedHunks, originalBuf);
        } catch (grantErr) {
          // File-wide failures (e.g. mixed EOL) have no responsible hunk.
          const badHunk = mergedHunks[grantErr?.hunkOffset];
          failedHunks.push({
            path: rel,
            ...(Number.isInteger(badHunk?._entryIndex)
              ? { entry_index: badHunk._entryIndex, hunk_index: badHunk._hunkIndex }
              : {}),
            file_discarded: true,
            affected_entry_indices: affectedEntryIndices,
            reason: grantErr?.message || 'Edit violates visible slice restrictions.',
          });
          continue;
        }
      }

      const applyRes = firstFormat === 'selective_hashline'
        ? applyHashlineEdits(originalText, mergedHunks, {
            redactedSource: redactedOrig.text,
          })
        : applySearchReplaceEdits(originalText, mergedHunks, {
            redactedSource: redactedOrig.text,
          });

      if (!applyRes.ok) {
        const sanitized = buildSanitizedDiskFailures({
          failures: applyRes.failures,
          rel,
          entries,
          format: firstFormat,
          diskDisplayLines,
          mutatedBeforeFailure: false,
          workingLineCount: diskDisplayLines?.length ?? 0,
          secretFragments,
        });
        const hasStaleAnchor = applyRes.failures.some((f) => /Stale .*anchor/i.test(f.reason));
        if (hasStaleAnchor) staleConflicts.push(...sanitized);
        else failedHunks.push(...sanitized);
        continue;
      }
      workingText = applyRes.content;
      if (applyRes.matchTiers) matchTiers.push(...applyRes.matchTiers);
      if (applyRes.appliedSpans) collectedSpans.push(...applyRes.appliedSpans);
    } else {
      for (const entry of entries) {
        const act = entryAction(entry);

        if (act === 'create') {
          if (workingText !== null || (existsOnDisk && finalAction !== 'delete' && workingText === null && !entry.overwrite)) {
            if (!entry.overwrite) {
              staleConflicts.push({
                path: rel,
                entry_index: entry._entryIndex,
                reason: 'File already exists on disk (set overwrite: true to replace).',
              });
              fileFailed = true;
              break;
            }
          }
          const hasContent = typeof entry.content === 'string' || typeof entry.replacement === 'string';
          if (!hasContent) {
            failedHunks.push({
              path: rel,
              entry_index: entry._entryIndex,
              file_discarded: true,
              affected_entry_indices: affectedEntryIndices,
              reason: 'Missing required "content" string for action: "create" (pass explicit "" for an empty file).',
            });
            fileFailed = true;
            break;
          }
          workingText = typeof entry.content === 'string' ? entry.content : entry.replacement;
          replacedWholeFileViaCreate = true;
          collectedSpans.length = 0;
          finalAction = existsOnDisk ? 'modify' : 'create';
          continue;
        }

        if (act === 'delete') {
          if (workingText === null && !existsOnDisk) {
            staleConflicts.push({
              path: rel,
              entry_index: entry._entryIndex,
              reason: 'Target file does not exist for deletion.',
            });
            fileFailed = true;
            break;
          }
          workingText = null;
          collectedSpans.length = 0;
          finalAction = 'delete';
          continue;
        }

        if (workingText === null) {
          failedHunks.push({
            path: rel,
            entry_index: entry._entryIndex,
            file_discarded: true,
            affected_entry_indices: affectedEntryIndices,
            reason: `Target file not found on disk: ${rel}`,
          });
          fileFailed = true;
          break;
        }

        const fmt = entry.format || defaultFormat;
        const ex = extractEntryHunks(entry, entry._entryIndex);
        const mutatedBeforeFailure = workingText !== originalText;
        const workingLineCount = splitDisplayLines(workingText).length;

        if (!ex.ok) {
          failedHunks.push(
            ...buildSanitizedDiskFailures({
              failures: [{ entry_index: entry._entryIndex, reason: ex.reason }],
              rel,
              entries,
              format: fmt,
              diskDisplayLines,
              mutatedBeforeFailure,
              workingLineCount,
              secretFragments,
            }),
          );
          fileFailed = true;
          break;
        }

        const redactedCurText = scrubKnownSecrets(workingText, secretFragments);
        const applyRes = fmt === 'selective_hashline'
          ? applyHashlineEdits(workingText, ex.hunks, { redactedSource: redactedCurText })
          : applySearchReplaceEdits(workingText, ex.hunks, { redactedSource: redactedCurText });

        if (!applyRes.ok) {
          const sanitized = buildSanitizedDiskFailures({
            failures: applyRes.failures,
            rel,
            entries,
            format: fmt,
            diskDisplayLines,
            mutatedBeforeFailure,
            workingLineCount,
            secretFragments,
          });
          const hasStaleAnchor = applyRes.failures.some((f) => /Stale .*anchor/i.test(f.reason));
          if (hasStaleAnchor) staleConflicts.push(...sanitized);
          else failedHunks.push(...sanitized);
          fileFailed = true;
          break;
        }
        workingText = applyRes.content;
        if (applyRes.matchTiers) matchTiers.push(...applyRes.matchTiers);
        if (applyRes.appliedSpans) collectedSpans.push(...applyRes.appliedSpans);
      }
      if (fileFailed) continue;
    }

    if (
      workingText !== null &&
      hasUnauthorizedRedactedPlaceholder(originalText, workingText, {
        appliedSpans: replacedWholeFileViaCreate ? null : collectedSpans,
        originalHadSecrets: Boolean(redactedOrig?.redacted),
      })
    ) {
      failedHunks.push({
        path: rel,
        entry_index: entries[0]._entryIndex,
        file_discarded: true,
        affected_entry_indices: affectedEntryIndices,
        reason: 'Refusing to write [REDACTED_*] secret placeholder back to disk; keep secret lines unmodified or replace with an environment variable.',
      });
      continue;
    }

    if (skipSyntaxCheck && workingText !== null) {
      syntaxChecks.push({ path: rel, status: 'skipped' });
    }
    if (!skipSyntaxCheck && workingText !== null) {
      const syn = await checkSyntaxDiff(originalText ?? '', workingText, rel);
      syntaxChecks.push({ path: rel, status: syn.status });
      if (syn.checked && !syn.ok) {
        syntaxErrors.push({
          path: rel,
          language: syn.language,
          // New line positions cannot be mapped safely to original visible slices.
          errors: sliceGrant
            ? syn.introducedErrors.map(({ type, nodeType, line, column, spanLines }) =>
                ({ type, nodeType, line, column, spanLines, snippet: '' }))
            : redactSyntaxErrorsFromSource(syn.introducedErrors, workingText, secretFragments),
        });
        continue;
      }
      if (strictSyntaxCheck && !syn.checked && syn.status === 'parse_error') {
        syntaxErrors.push({
          path: rel,
          language: syn.language,
          errors: [{
            // An internal parser failure has no source coordinates.
            type: 'PARSER_ERROR',
            snippet: sliceGrant ? '' : scrubKnownSecrets(syn.error || 'Tree-sitter parse failure', secretFragments),
          }],
        });
        continue;
      }
    }

    const nextBuf = workingText !== null
      ? encodeUtf8WithBom(workingText, originalHadBom && !replacedWholeFileViaCreate)
      : null;

    if (existsOnDisk && finalAction === 'modify' && nextBuf !== null && originalBuf.equals(nextBuf)) {
      unchangedFiles.push(rel);
      continue;
    }

    preparedPlans.push({
      abs,
      rel,
      existedBefore: existsOnDisk,
      originalBuf,
      originalMode,
      afterMode: null,
      beforeSha256: actualSha,
      nextBuf,
      afterSha256: nextBuf !== null ? sha256Buffer(nextBuf) : null,
      action: finalAction,
      matchTiers,
    });
  }

  if (staleConflicts.length > 0) {
    return {
      status: 'STALE_CONFLICT',
      batch_id: null,
      dry_run: dryRun,
      applied_files: [],
      failed_hunks: failedHunks,
      syntax_errors: syntaxErrors,
      stale_conflicts: staleConflicts,
    };
  }

  if (syntaxErrors.length > 0 && (!allowPartialOnSyntaxError || atomicAll || preparedPlans.length === 0)) {
    return {
      status: 'SYNTAX_ERROR',
      batch_id: null,
      dry_run: dryRun,
      applied_files: [],
      failed_hunks: failedHunks,
      syntax_errors: syntaxErrors,
      stale_conflicts: [],
    };
  }

  if (atomicAll && (failedHunks.length > 0 || syntaxErrors.length > 0)) {
    return {
      status: 'PARTIAL_FAIL',
      batch_id: null,
      dry_run: dryRun,
      applied_files: [],
      failed_hunks: failedHunks,
      syntax_errors: syntaxErrors,
      stale_conflicts: [],
    };
  }

  if (preparedPlans.length === 0) {
    if (failedHunks.length === 0 && syntaxErrors.length === 0) {
      return {
        status: 'NO_OP',
        batch_id: null,
        dry_run: dryRun,
        applied_files: [],
        unchanged_files: unchangedFiles,
        failed_hunks: [],
        syntax_errors: [],
        stale_conflicts: [],
      };
    }
    return {
      status: syntaxErrors.length > 0 ? 'SYNTAX_ERROR' : 'PARTIAL_FAIL',
      batch_id: null,
      dry_run: dryRun,
      applied_files: [],
      failed_hunks: failedHunks,
      syntax_errors: syntaxErrors,
      stale_conflicts: [],
    };
  }

  if (dryRun) {
    return {
      status: failedHunks.length === 0 && syntaxErrors.length === 0 ? 'DRY_RUN_OK' : 'PARTIAL_FAIL',
      batch_id: null,
      dry_run: true,
      applied_files: preparedPlans.map((p) => p.rel),
      ...(unchangedFiles.length > 0 ? { unchanged_files: unchangedFiles } : {}),
      failed_hunks: failedHunks,
      syntax_errors: syntaxErrors,
      stale_conflicts: [],
    };
  }

  if (params[RAW]) {
    const chain = validateBundleChainLocked({bundleId,pluginDataDir,workspaceRoot,
      requireWorkspaceOwnership:true,maxBytes:RAW_BUNDLE_LIMIT});
    if (!chain.isIntegrityTracked || chain.mainXmlSha256 !== params[RAW].pin ||
        chain.deltaPointers.some(d=>!d.repair_ticket) || syntaxChecks.length !== groupedByFile.size ||
        preparedPlans.length !== groupedByFile.size || syntaxChecks.some(row=>row.status !== 'ok')) {
      throw new Error('Reviewed inputs or syntax coverage changed before commit');
    }
    params[RAW].recheck();
  }
  const recheckConflicts = [];
  for (const plan of preparedPlans) {
    const conflict = verifyPlanPreconditionSync(workspaceRoot, plan);
    if (conflict) recheckConflicts.push(conflict);
  }
  if (recheckConflicts.length > 0) {
    return {
      status: 'STALE_CONFLICT',
      batch_id: null,
      dry_run: false,
      applied_files: [],
      failed_hunks: failedHunks,
      syntax_errors: syntaxErrors,
      stale_conflicts: recheckConflicts,
    };
  }

  const batchId = preallocatedBatchId || makeBatchId();
  const snapshotsDir = getSnapshotsDir(pluginDataDir);
  const snapDir = path.join(snapshotsDir, batchId);
  const filesDir = path.join(snapDir, 'files');
  fs.mkdirSync(filesDir, { recursive: true });

  const snapshotEntries = [];
  const snapshotEntryByPath = new Map();
  for (let i = 0; i < preparedPlans.length; i++) {
    const plan = preparedPlans[i];
    let backupFile = null;
    if (plan.existedBefore && plan.originalBuf !== null) {
      backupFile = `${String(i).padStart(3, '0')}_${crypto.createHash('md5').update(plan.rel).digest('hex').slice(0, 8)}.bak`;
      plan.backupFile = backupFile;
      atomicWriteBuffer(path.join(filesDir, backupFile), plan.originalBuf, { mode: 0o600 });
    }
    const snapEntry = {
      path: plan.rel,
      action: plan.action,
      existed_before: plan.existedBefore,
      backup_file: backupFile,
      before_mode: plan.originalMode,
      after_mode: null,
      before_sha256: plan.beforeSha256,
      after_sha256: plan.afterSha256,
    };
    snapshotEntries.push(snapEntry);
    snapshotEntryByPath.set(plan.rel, snapEntry);
  }

  const manifestPath = path.join(snapDir, 'manifest.json');
  const manifest = {
    batch_id: batchId,
    bundle_id: bundleId || null,
    workspace_root: workspaceRoot,
    created_at: new Date().toISOString(),
    status: 'PREPARED',
    files: snapshotEntries,
    committed_files: [],
    reverted_files: [],
    in_progress_file: null,
    rolled_back: false,
  };
  atomicWriteJson(manifestPath, manifest);

  manifest.status = 'COMMITTING';
  atomicWriteJson(manifestPath, manifest);

  const appliedPlans = [];
  const appliedFiles = [];
  let activePlan = null;

  try {
    for (const plan of preparedPlans) {
      const fastConflict = verifyPlanPreconditionSync(workspaceRoot, plan);
      if (fastConflict) {
        throw new CommitConflictError(fastConflict);
      }

      activePlan = plan;
      manifest.in_progress_file = plan.rel;
      atomicWriteJson(manifestPath, manifest);

      const assertPreconditionNow = () => {
        const tightConflict = verifyPlanPreconditionSync(workspaceRoot, plan);
        if (tightConflict) {
          throw new CommitConflictError(tightConflict);
        }
      };

      if (plan.action === 'delete') {
        assertPreconditionNow();
        fs.unlinkSync(plan.abs);
      } else if (!plan.existedBefore) {
        atomicWriteBuffer(plan.abs, plan.nextBuf, {
          exclusive: true,
          beforePublish: assertPreconditionNow,
        });
      } else {
        atomicWriteBuffer(plan.abs, plan.nextBuf, {
          mode: plan.originalMode,
          beforePublish: assertPreconditionNow,
        });
      }

      if (plan.action !== 'delete' && process.platform !== 'win32') {
        try {
          plan.afterMode = fs.lstatSync(plan.abs).mode & 0o777;
          const se = snapshotEntryByPath.get(plan.rel);
          if (se) se.after_mode = plan.afterMode;
        } catch {}
      }

      appliedPlans.push(plan);
      appliedFiles.push(plan.rel);
      activePlan = null;

      manifest.in_progress_file = null;
      manifest.committed_files = [...appliedFiles];
      atomicWriteJson(manifestPath, manifest);
    }

    const finalManifest = {
      ...manifest,
      status: 'COMMITTED',
      in_progress_file: null,
      committed_files: [...appliedFiles],
    };
    atomicWriteJson(manifestPath, finalManifest);
  } catch (commitErr) {
    const externallyReplacedPlan = commitErr?.targetExternallyReplaced ? activePlan : null;
    const uncertainPlan = !externallyReplacedPlan && commitErr?.targetPossiblyCreated ? activePlan : null;
    const { revertedFiles, compensationConflicts, manifestPersistError, finalStatus } =
      compensateFailedApplyLocked({
        workspaceRoot,
        manifest,
        manifestPath,
        snapDir,
        appliedPlans,
        uncertainPlan,
        externallyReplacedPlan,
        causeErr: commitErr,
      });

    if (
      commitErr instanceof CommitConflictError &&
      compensationConflicts.length === 0 &&
      !manifestPersistError
    ) {
      return {
        status: 'STALE_CONFLICT',
        batch_id: null,
        rolled_back_batch_id: batchId,
        dry_run: false,
        applied_files: [],
        reverted_files: revertedFiles,
        failed_hunks: failedHunks,
        syntax_errors: syntaxErrors,
        stale_conflicts: [commitErr.conflict],
      };
    }

    const detailParts = [`batch_id=${batchId}`, `recovery_status=${finalStatus}`];
    if (revertedFiles.length > 0) detailParts.push(`reverted=[${revertedFiles.join(',')}]`);
    if (compensationConflicts.length > 0) detailParts.push(`conflicts=${compensationConflicts.length}`);
    if (manifestPersistError) detailParts.push(`manifest_persist_error=${manifestPersistError.message}`);
    const summary = compensationConflicts.length === 0 && !manifestPersistError
      ? ' and rolled back'
      : ` (${finalStatus})`;
    throw new Error(`Atomic write failed${summary} (${detailParts.join('; ')}): ${commitErr.message}`);
  }

  if (bundleId) {
    const wsUpdates = {};
    for (const plan of appliedPlans) {
      wsUpdates[plan.rel] = plan.action === 'delete' ? null : plan.afterSha256;
    }
    updateBundleWorkspaceHashesLocked(bundleId, pluginDataDir, wsUpdates, batchId);
  }

  pruneOldEntries(snapshotsDir, {
    maxCount: 40,
    maxAgeMs: 14 * 86400_000,
    shouldSkip: shouldSkipSnapshotPrune,
  });

  const status = failedHunks.length === 0 && syntaxErrors.length === 0 ? 'SUCCESS' : 'PARTIAL_FAIL';
  return {
    status,
    batch_id: batchId,
    applied_files: appliedFiles,
    ...(unchangedFiles.length > 0 ? { unchanged_files: unchangedFiles } : {}),
    failed_hunks: failedHunks,
    syntax_errors: syntaxErrors,
    stale_conflicts: [],
  };
}

function validateManifestPathList(list, fieldName, allFileSet, batchId) {
  if (!Array.isArray(list)) {
    throw new Error(`Corrupt snapshot manifest ${batchId}: ${fieldName} must be an array.`);
  }
  const seen = new Set();
  for (const item of list) {
    if (typeof item !== 'string' || item.trim().length === 0) {
      throw new Error(`Corrupt snapshot manifest ${batchId}: ${fieldName} contains an invalid path entry.`);
    }
    if (!allFileSet.has(item)) {
      throw new Error(`Corrupt snapshot manifest ${batchId}: ${fieldName} contains unknown path "${item}".`);
    }
    if (seen.has(item)) {
      throw new Error(`Corrupt snapshot manifest ${batchId}: ${fieldName} contains duplicate path "${item}".`);
    }
    seen.add(item);
  }
  return seen;
}

/**
 * Resolves rollback ownership & inspection scope from a freshly read manifest.
 * Keeps confirmed committed paths in `committedSet` separately from inspection union `ownedPaths`
 * so unconfirmed or previously-removed created files never delete another batch's file (F04, G02, H01, H15).
 */
function selectRollbackScope(manifest, batchId) {
  const allFiles = Array.isArray(manifest.files) ? manifest.files : [];
  const allFileSet = new Set();
  for (const e of allFiles) {
    if (!e || typeof e.path !== 'string' || !e.path.trim()) {
      throw new Error(`Corrupt snapshot manifest ${batchId}: files contains an invalid entry.`);
    }
    if (allFileSet.has(e.path)) {
      throw new Error(`Corrupt snapshot manifest ${batchId}: files contains duplicate path "${e.path}".`);
    }
    allFileSet.add(e.path);
  }

  const status = manifest.status;

  if (manifest.in_progress_file !== undefined && manifest.in_progress_file !== null) {
    if (typeof manifest.in_progress_file !== 'string' || !allFileSet.has(manifest.in_progress_file)) {
      throw new Error(
        `Corrupt snapshot manifest ${batchId}: in_progress_file "${String(manifest.in_progress_file)}" is not in planned files.`,
      );
    }
  }
  if (manifest.removing_created_file !== undefined && manifest.removing_created_file !== null) {
    if (typeof manifest.removing_created_file !== 'string' || !allFileSet.has(manifest.removing_created_file)) {
      throw new Error(
        `Corrupt snapshot manifest ${batchId}: removing_created_file "${String(manifest.removing_created_file)}" is not in planned files.`,
      );
    }
  }

  const revertedSet = manifest.reverted_files !== undefined
    ? validateManifestPathList(manifest.reverted_files, 'reverted_files', allFileSet, batchId)
    : new Set();

  if (status === undefined) {
    if (manifest.rolled_back === true) {
      return {
        alreadyRolledBack: true,
        entries: [],
        interruptedMode: false,
        needsCommittedMigration: false,
        committedSet: new Set(),
        revertedSet: new Set(),
        preservedExternalSet: new Set(),
      };
    }
    return {
      alreadyRolledBack: false,
      entries: allFiles,
      interruptedMode: false,
      needsCommittedMigration: true,
      committedSet: new Set(allFileSet),
      revertedSet: new Set(),
      preservedExternalSet: new Set(),
    };
  }

  if (status === 'ROLLED_BACK') {
    return {
      alreadyRolledBack: true,
      entries: [],
      interruptedMode: false,
      needsCommittedMigration: false,
      committedSet: new Set(),
      revertedSet: new Set(),
      preservedExternalSet: new Set(),
    };
  }

  if (status === 'PREPARED') {
    throw new Error(
      `Snapshot batch ${batchId} is in state "PREPARED" (never started committing); nothing to roll back.`,
    );
  }

  const hasExplicitCommitted = manifest.committed_files !== undefined;
  const committedSet = hasExplicitCommitted
    ? validateManifestPathList(manifest.committed_files, 'committed_files', allFileSet, batchId)
    : new Set();

  const preservedExternalSet = new Set(
    (Array.isArray(manifest.compensation_conflicts) ? manifest.compensation_conflicts : [])
      .filter((c) => c && c.preserved_external === true && typeof c.path === 'string')
      .map((c) => c.path),
  );

  if (status === 'COMMITTED') {
    if (!hasExplicitCommitted) {
      throw new Error(`Corrupt COMMITTED snapshot manifest ${batchId}: missing committed_files.`);
    }
    if (committedSet.size !== allFileSet.size) {
      throw new Error(
        `Corrupt COMMITTED snapshot manifest ${batchId}: committed_files (${committedSet.size}) does not match planned files (${allFileSet.size}).`,
      );
    }
    return {
      alreadyRolledBack: allFiles.length === 0,
      entries: allFiles,
      interruptedMode: false,
      needsCommittedMigration: false,
      committedSet,
      revertedSet,
      preservedExternalSet,
    };
  }

  if (status === 'RECOVERY_REQUIRED' || status === 'COMMITTING' || status === 'ROLLING_BACK') {
    const isLegacyInterruptedWithoutCommitted =
      !hasExplicitCommitted &&
      manifest.in_progress_file === undefined &&
      (status === 'ROLLING_BACK' || status === 'RECOVERY_REQUIRED');

    if (isLegacyInterruptedWithoutCommitted) {
      return {
        alreadyRolledBack: false,
        entries: allFiles,
        interruptedMode: true,
        needsCommittedMigration: true,
        committedSet: new Set(allFileSet),
        revertedSet,
        preservedExternalSet,
      };
    }

    if (!hasExplicitCommitted) {
      throw new Error(
        `Incomplete snapshot manifest ${batchId} (${status}) is missing committed_files; cannot determine rollback ownership safely.`,
      );
    }

    const ownedPaths = new Set([...committedSet, ...revertedSet]);
    if (typeof manifest.in_progress_file === 'string' && manifest.in_progress_file) {
      ownedPaths.add(manifest.in_progress_file);
    }

    if (status === 'COMMITTING' && ownedPaths.size === 0) {
      if (manifest.in_progress_file === null) {
        return {
          alreadyRolledBack: false,
          entries: [],
          interruptedMode: true,
          needsCommittedMigration: false,
          committedSet,
          revertedSet,
          preservedExternalSet,
        };
      }
      throw new Error(
        `Legacy COMMITTING snapshot ${batchId} lacks per-file progress (in_progress_file); inspect workspace manually before recovery.`,
      );
    }

    const entries = allFiles.filter((e) => ownedPaths.has(e.path));
    return {
      alreadyRolledBack: false,
      entries,
      interruptedMode: true,
      needsCommittedMigration: false,
      committedSet,
      revertedSet,
      preservedExternalSet,
    };
  }

  throw new Error(`Unsupported snapshot batch status "${String(status)}" for ${batchId}`);
}

function isAlreadyAtBeforeState(entry, existsNow, currentBuf, currentMode) {
  if (!entry.existed_before) {
    return !existsNow;
  }
  if (!existsNow || !currentBuf || !entry.before_sha256) return false;
  if (sha256Buffer(currentBuf) !== entry.before_sha256) return false;
  if (process.platform !== 'win32' && Number.isInteger(entry.before_mode) && currentMode !== entry.before_mode) {
    return false;
  }
  return true;
}

function isAtAfterState(entry, existsNow, currentBuf, currentMode) {
  if (entry.action === 'delete') {
    return !existsNow;
  }
  if (!existsNow || !currentBuf || !entry.after_sha256) return false;
  if (sha256Buffer(currentBuf) !== entry.after_sha256) return false;
  // A crash just after rename may precede recording after_mode. Edits preserve the prior mode.
  const expectedMode = entry.after_mode ?? (entry.existed_before ? entry.before_mode : null);
  if (process.platform !== 'win32' && Number.isInteger(expectedMode) && currentMode !== expectedMode) {
    return false;
  }
  return true;
}

/**
 * Atomically restores files committed by a batch_id from its shadow snapshot.
 */
export async function rollbackPatch(params = {}) {
  const rawBatchId = String(params.batch_id || '').trim();
  if (!rawBatchId) throw new Error('batch_id is required for rollback_patch');
  const batchId = validateBatchId(rawBatchId);
  const recovery = params.recovery;
  if (recovery !== undefined && !['inspect', 'recover'].includes(recovery)) throw new Error('Invalid recovery mode');
  if (recovery && (!params.workspace_root || params.force)) throw new Error('Recovery requires a workspace and forbids force');
  const force = params.force === true;
  const pluginDataDir = resolvePluginDataDir(params.plugin_data_dir);

  return await withLocks(
    [makeBatchLockKey(pluginDataDir, batchId)],
    async () => {
      const snapDir = path.join(getSnapshotsDir(pluginDataDir), batchId);
      const manifestPath = path.join(snapDir, 'manifest.json');
      if (!fs.existsSync(manifestPath)) {
        throw new Error(`Snapshot batch not found: ${batchId}`);
      }

      const rawExplicitWorkspace =
        params.workspace_root !== undefined && params.workspace_root !== null
          ? String(params.workspace_root)
          : '';
      const explicitWorkspaceRoot = rawExplicitWorkspace.trim().length > 0 ? rawExplicitWorkspace : '';

      const initialManifest = readSnapshot(snapDir, batchId);
      if (path.relative(initialManifest.workspace_root,resolveCanonicalWorkspaceRoot(initialManifest.workspace_root)) !== '') {
        throw new Error('Snapshot workspace has been redirected');
      }
      if (recovery && !UNSETTLED_MANIFEST_STATUSES.has(initialManifest.status) && initialManifest.status !== 'ROLLED_BACK') {
        throw new Error('Not an interrupted batch');
      }
      if (explicitWorkspaceRoot && (!initialManifest.workspace_root || !sameWorkspaceRoot(explicitWorkspaceRoot, initialManifest.workspace_root))) {
        throw new Error(`Snapshot batch ${batchId} does not belong to workspace "${explicitWorkspaceRoot}"`);
      }
      if (recovery && initialManifest.status === 'PREPARED') {
        if (![initialManifest.committed_files,initialManifest.reverted_files].every(a=>Array.isArray(a) && !a.length) ||
            initialManifest.in_progress_file !== null) throw new Error('Ambiguous prepared state');
        if (recovery === 'inspect') return {status:'NO_WRITES', batch_id:batchId};
        atomicWriteJson(manifestPath, {...initialManifest, status:'ROLLED_BACK', rolled_back:true,
          rolled_back_at:new Date().toISOString(), recovery_action:'DISCARD_PREPARED'});
        return {status:'RESTORED', batch_id:batchId, restored_files:[], removed_created_files:[]};
      }
      const initialScope = selectRollbackScope(initialManifest, batchId);

      if (initialScope.alreadyRolledBack) {
        return {
          status: 'ALREADY_ROLLED_BACK',
          batch_id: batchId,
          restored_files: [],
          removed_created_files: [],
          hint: 'Batch was already rolled back; no files were modified.',
        };
      }

      // H02: Resolve canonical physical workspace directory bound in snapshot manifest
      const workspaceRoot = resolveCanonicalWorkspaceRoot(initialManifest.workspace_root);
      const allManifestFiles = Array.isArray(initialManifest.files) ? initialManifest.files : [];
      const subLockKeys = [];
      let validBundleId = null;
      if (initialManifest.bundle_id) {
        try {
          validBundleId = validateBundleId(initialManifest.bundle_id);
          subLockKeys.push(makeBundleLockKey(pluginDataDir, validBundleId));
        } catch {}
      }
      for (const entry of allManifestFiles) {
        const abs = resolveInsideWorkspace(workspaceRoot, entry.path);
        subLockKeys.push(makeFileLockKey(abs));
      }

      return await withLocks(
        subLockKeys,
        async () => {
          const manifest = readSnapshot(snapDir, batchId);
          if (recovery && JSON.stringify(initialManifest) !== JSON.stringify(manifest)) {
            throw new Error('Snapshot changed during recovery');
          }
          if (explicitWorkspaceRoot && (!manifest.workspace_root || !sameWorkspaceRoot(explicitWorkspaceRoot, manifest.workspace_root))) {
            throw new Error(`Snapshot batch ${batchId} does not belong to workspace "${explicitWorkspaceRoot}"`);
          }
          if (manifest.workspace_root && !sameWorkspaceRoot(workspaceRoot, manifest.workspace_root)) {
            throw new Error(`Snapshot batch ${batchId} workspace root changed unexpectedly during rollback.`);
          }
          const priorStatus = manifest.status;
          const scope = selectRollbackScope(manifest, batchId);

          if (scope.alreadyRolledBack) {
            return {
              status: 'ALREADY_ROLLED_BACK',
              batch_id: batchId,
              restored_files: [],
              removed_created_files: [],
              hint: 'Batch was already rolled back; no files were modified.',
            };
          }

          // Phase A: Full disk reconciliation & backup integrity pre-validation BEFORE touching disk
          const conflicts = [];
          const validatedOps = [];
          const verifiedRevertedSet = new Set();
          const keptExternalConflicts = [];

          const ownedPathSet = new Set(scope.entries.map((e) => e.path));
          for (const c of Array.isArray(manifest.compensation_conflicts) ? manifest.compensation_conflicts : []) {
            if (c && typeof c.path === 'string' && !ownedPathSet.has(c.path)) {
              keptExternalConflicts.push(c);
            }
          }

          for (const entry of scope.entries) {
            if (recovery) {
              const digest = v=>typeof v === 'string' && /^[a-f0-9]{64}$/.test(v);
              if (typeof entry.existed_before !== 'boolean' ||
                  (entry.existed_before && (!digest(entry.before_sha256) || !isSafeBackupName(entry.backup_file))) ||
                  (entry.action !== 'delete' && !digest(entry.after_sha256)) ||
                  (!entry.existed_before && (entry.action !== 'create' || entry.before_sha256 != null || entry.backup_file != null)) ||
                  (process.platform !== 'win32' && !Number.isInteger(entry.existed_before ? entry.before_mode : entry.after_mode) &&
                    (entry.existed_before || scope.committedSet.has(entry.path)))) {
                throw new Error('Incomplete interrupted snapshot; inspect manually');
              }
            }
            const abs = resolveInsideWorkspace(workspaceRoot, entry.path);
            assertNotSymlinkTarget(workspaceRoot, abs);

            let curStat = null;
            try {
              curStat = fs.lstatSync(abs);
            } catch (err) {
              if (err?.code !== 'ENOENT') throw err;
            }
            if (curStat && !curStat.isFile()) {
              throw new Error(`Cannot rollback over non-regular file: ${entry.path}`);
            }

            const existsNow = curStat !== null;
            const currentBuf = existsNow ? fs.readFileSync(abs) : null;
            const currentSha256 = currentBuf !== null ? sha256Buffer(currentBuf) : null;
            const currentMode = existsNow ? (curStat.mode & 0o777) : null;

            const wasListedReverted = scope.revertedSet.has(entry.path);
            const atAfter = isAtAfterState(entry, existsNow, currentBuf, currentMode);
            const atBefore = isAlreadyAtBeforeState(entry, existsNow, currentBuf, currentMode);

            if (scope.interruptedMode) {
              const uncertainCreatedOwnership =
                !entry.existed_before &&
                (!scope.committedSet.has(entry.path) ||
                  wasListedReverted ||
                  manifest.removing_created_file === entry.path);
              if (uncertainCreatedOwnership) {
                // F04, G02, H01, H15: A created file that was never confirmed committed, was already
                // recorded in reverted_files, or had a removal intent persisted cannot be proven to
                // still belong to this batch when present on disk; refuse deletion even under force: true.
                if (!existsNow) {
                  verifiedRevertedSet.add(entry.path);
                  continue;
                }
                conflicts.push({
                  path: entry.path,
                  actual_sha256: currentSha256,
                  reason: `Interrupted batch (${priorStatus}): cannot prove ownership of existing created file "${entry.path}" (unconfirmed creation or prior removal already started/completed); refusing deletion.`,
                });
                continue;
              }

              if (atAfter) {
                // Confirmed committed (or in-progress edit of pre-existing file) still at post-patch state -> roll back
              } else if (atBefore) {
                verifiedRevertedSet.add(entry.path);
                continue;
              } else if (wasListedReverted && scope.preservedExternalSet.has(entry.path)) {
                verifiedRevertedSet.add(entry.path);
                const prevConflict = (manifest.compensation_conflicts || []).find((c) => c?.path === entry.path);
                if (prevConflict) keptExternalConflicts.push(prevConflict);
                continue;
              } else {
                const canForceOverride =
                  force &&
                  priorStatus === 'RECOVERY_REQUIRED' &&
                  !wasListedReverted &&
                  scope.committedSet.has(entry.path);
                if (!canForceOverride) {
                  conflicts.push({
                    path: entry.path,
                    expected_after_sha256: entry.after_sha256,
                    actual_sha256: currentSha256,
                    reason: wasListedReverted
                      ? `Interrupted batch (${priorStatus}): file listed as reverted matches neither original nor patched version; refusing blind overwrite.`
                      : `Interrupted batch (${priorStatus}): file matches neither original nor patched version; refusing blind overwrite.`,
                  });
                  continue;
                }
              }
            } else {
              if (wasListedReverted && atBefore) {
                verifiedRevertedSet.add(entry.path);
                continue;
              }
              if (!force) {
                if (entry.action === 'delete') {
                  if (existsNow) {
                    conflicts.push({ path: entry.path, reason: 'File was recreated after batch deletion.' });
                  }
                } else if (entry.after_sha256) {
                  if (!existsNow) {
                    conflicts.push({ path: entry.path, reason: 'File was deleted after batch application.' });
                  } else if (currentSha256 !== entry.after_sha256) {
                    conflicts.push({
                      path: entry.path,
                      expected_after_sha256: entry.after_sha256,
                      actual_sha256: currentSha256,
                      reason: 'File was modified on disk after this patch batch.',
                    });
                  } else if (
                    process.platform !== 'win32' &&
                    Number.isInteger(entry.after_mode) &&
                    currentMode !== entry.after_mode
                  ) {
                    conflicts.push({
                      path: entry.path,
                      expected_mode: entry.after_mode.toString(8),
                      actual_mode: currentMode.toString(8),
                      reason: 'File permissions were modified on disk after this patch batch.',
                    });
                  }
                }
              }
            }

            let bakBuf = null;
            if (entry.existed_before) {
              if (!isSafeBackupName(entry.backup_file)) {
                throw new Error(`Invalid backup reference in snapshot ${batchId}: ${String(entry.backup_file)}`);
              }
              const bakPath = path.join(snapDir, 'files', entry.backup_file);
              if (!fs.lstatSync(path.dirname(bakPath), {throwIfNoEntry:false})?.isDirectory() ||
                  !fs.lstatSync(bakPath, {throwIfNoEntry:false})?.isFile()) {
                throw new Error(`Missing backup file in snapshot ${batchId}: ${entry.backup_file}`);
              }
              bakBuf = fs.readFileSync(bakPath);
              if (entry.before_sha256) {
                const bakSha = sha256Buffer(bakBuf);
                if (bakSha !== entry.before_sha256) {
                  throw new Error(
                    `Backup integrity check failed (corrupted backup hash mismatch) for ${entry.path} in snapshot ${batchId}`,
                  );
                }
              }
            }

            validatedOps.push({ entry, abs, bakBuf, currentBuf, currentSha256, currentMode });
          }

          if (conflicts.length > 0) {
            return {
              status: 'MODIFIED_SINCE_BATCH',
              batch_id: batchId,
              conflicts,
              restored_files: [],
              removed_created_files: [],
              ...(scope.interruptedMode ? { interrupted: true } : {}),
              hint: scope.interruptedMode
                ? 'Interrupted batch contains files whose ownership or state cannot be confirmed; inspect manually.'
                : 'Pass force: true to overwrite post-patch changes.',
            };
          }

          if (recovery && keptExternalConflicts.length) {
            return {status:'MODIFIED_SINCE_BATCH', batch_id:batchId, conflicts:keptExternalConflicts};
          }
          if (recovery === 'inspect') {
            return {status:'RECOVERABLE', batch_id:batchId, restore_count:validatedOps.length,
              already_restored:verifiedRevertedSet.size};
          }
          if (validatedOps.length === 0) {
            if (keptExternalConflicts.length > 0) {
              return {
                status: 'MODIFIED_SINCE_BATCH',
                batch_id: batchId,
                conflicts: keptExternalConflicts,
                restored_files: [],
                removed_created_files: [],
                hint: 'Batch has unresolved external-file conflicts requiring manual inspection.',
              };
            }
            const finalizedManifest = {
              ...manifest,
              ...(scope.needsCommittedMigration ? { committed_files: [...scope.committedSet] } : {}),
              status: 'ROLLED_BACK',
              rolled_back: true,
              rolled_back_at: manifest.rolled_back_at || new Date().toISOString(),
              reverted_files: [...verifiedRevertedSet],
              in_progress_file: null,
              removing_created_file: null,
            };
            delete finalizedManifest.compensation_conflicts;
            delete finalizedManifest.rollback_error;
            atomicWriteJson(manifestPath, finalizedManifest);
            return {
              status: 'RESTORED',
              batch_id: batchId,
              restored_files: [],
              removed_created_files: [],
              ...(priorStatus && priorStatus !== 'COMMITTED' ? { finalized_from_status: priorStatus } : {}),
            };
          }

          if (scope.needsCommittedMigration || !Array.isArray(manifest.committed_files)) {
            manifest.committed_files = [...scope.committedSet];
          }
          const revertedSet = new Set(verifiedRevertedSet);
          manifest.status = 'ROLLING_BACK';
          manifest.rolled_back = false;
          delete manifest.rolled_back_at;
          manifest.reverted_files = [...revertedSet];
          atomicWriteJson(manifestPath, manifest);

          const restoredFiles = [];
          const removedCreatedFiles = [];
          const completedOps = [];
          const checkTargetBeforeMutate = !force || scope.interruptedMode;
          let activeUnlinkAttempted = false;

          try {
            for (let i = validatedOps.length - 1; i >= 0; i--) {
              const op = validatedOps[i];
              const assertUnchangedNow = checkTargetBeforeMutate
                ? () => {
                    const midConflict = verifyRollbackTargetUnchangedSync(workspaceRoot, op);
                    if (midConflict) {
                      throw new RollbackConflictError(midConflict);
                    }
                  }
                : () => {
                    assertNotSymlinkTarget(workspaceRoot, op.abs);
                  };

              if (!op.entry.existed_before) {
                activeUnlinkAttempted = false;
                assertUnchangedNow();
                // H15: Persist deletion intent BEFORE unlinkSync, then re-verify target right before unlink
                manifest.removing_created_file = op.entry.path;
                atomicWriteJson(manifestPath, manifest);
                assertUnchangedNow();
                if (fs.existsSync(op.abs)) {
                  activeUnlinkAttempted = true;
                  fs.unlinkSync(op.abs);
                  removedCreatedFiles.push(op.entry.path);
                }
                activeUnlinkAttempted = false;
              } else {
                const targetMode = Number.isInteger(op.entry.before_mode) ? op.entry.before_mode : null;
                atomicWriteBuffer(op.abs, op.bakBuf, {
                  mode: targetMode,
                  exclusive: op.currentBuf === null,
                  beforePublish: assertUnchangedNow,
                });
                restoredFiles.push(op.entry.path);
              }

              completedOps.push(op);
              revertedSet.add(op.entry.path);
              manifest.reverted_files = [...revertedSet];
              manifest.removing_created_file = null;
              atomicWriteJson(manifestPath, manifest);
            }

            const finalManifest = keptExternalConflicts.length === 0
              ? {
                  ...manifest,
                  status: 'ROLLED_BACK',
                  rolled_back: true,
                  rolled_back_at: new Date().toISOString(),
                  reverted_files: [...revertedSet],
                  in_progress_file: null,
                  removing_created_file: null,
                }
              : {
                  ...manifest,
                  status: 'RECOVERY_REQUIRED',
                  rolled_back: false,
                  reverted_files: [...revertedSet],
                  in_progress_file: null,
                  removing_created_file: null,
                  compensation_conflicts: keptExternalConflicts,
                };
            if (keptExternalConflicts.length === 0) {
              delete finalManifest.compensation_conflicts;
              delete finalManifest.rollback_error;
            } else {
              delete finalManifest.rolled_back_at;
            }
            atomicWriteJson(manifestPath, finalManifest);
          } catch (rbErr) {
            manifest.status = 'ROLLING_BACK';
            manifest.rolled_back = false;
            delete manifest.rolled_back_at;

            const rollbackCompensationConflicts = [...keptExternalConflicts];
            for (let i = completedOps.length - 1; i >= 0; i--) {
              const op = completedOps[i];
              const assertStillAtBeforeNow = () => verifyRestoredOpStillAtBeforeSync(workspaceRoot, op);

              try {
                assertStillAtBeforeNow();

                if (!op.entry.existed_before) {
                  if (op.currentBuf !== null) {
                    atomicWriteBuffer(op.abs, op.currentBuf, {
                      mode: op.currentMode,
                      exclusive: true,
                      beforePublish: assertStillAtBeforeNow,
                    });
                  }
                } else if (op.currentBuf !== null) {
                  atomicWriteBuffer(op.abs, op.currentBuf, {
                    mode: op.currentMode,
                    beforePublish: assertStillAtBeforeNow,
                  });
                } else {
                  assertStillAtBeforeNow();
                  if (fs.existsSync(op.abs)) {
                    fs.unlinkSync(op.abs);
                  }
                }

                revertedSet.delete(op.entry.path);
                manifest.reverted_files = [...revertedSet];
                try { atomicWriteJson(manifestPath, manifest); } catch {}
              } catch (undoErr) {
                if (undoErr instanceof CompensationConflictError) {
                  rollbackCompensationConflicts.push(undoErr.conflict);
                } else {
                  rollbackCompensationConflicts.push({
                    path: op.entry.path,
                    reason: `Rollback undo failed: ${undoErr.message}`,
                  });
                }
              }
            }

            if (rbErr instanceof RollbackConflictError && !activeUnlinkAttempted && rollbackCompensationConflicts.length === 0) {
              const restoredPriorManifest = {
                ...manifest,
                status: priorStatus || 'COMMITTED',
                rolled_back: false,
                reverted_files: [...revertedSet],
                removing_created_file: null,
              };
              delete restoredPriorManifest.rollback_error;
              delete restoredPriorManifest.rolled_back_at;
              let restoreManifestErr = null;
              try {
                atomicWriteJson(manifestPath, restoredPriorManifest);
              } catch (pErr) {
                restoreManifestErr = pErr;
              }
              if (!restoreManifestErr) {
                return {
                  status: 'MODIFIED_SINCE_BATCH',
                  batch_id: batchId,
                  conflicts: [rbErr.conflict],
                  restored_files: [],
                  removed_created_files: [],
                  hint: 'File was modified externally during rollback; already-reverted files were safely restored to their pre-rollback state.',
                };
              }
              rollbackCompensationConflicts.push({
                path: rbErr.conflict.path,
                reason: `Failed persisting restored manifest status after mid-rollback conflict: ${restoreManifestErr.message}`,
              });
            }

            const recoveryManifest = {
              ...manifest,
              status: 'RECOVERY_REQUIRED',
              rolled_back: false,
              reverted_files: [...revertedSet],
              rollback_error: rbErr.message,
            };
            delete recoveryManifest.rolled_back_at;
            if (rollbackCompensationConflicts.length > 0) {
              recoveryManifest.compensation_conflicts = rollbackCompensationConflicts;
            }
            let manifestPersistError = null;
            try {
              atomicWriteJson(manifestPath, recoveryManifest);
            } catch (pErr) {
              manifestPersistError = pErr;
            }
            const extra = [
              `batch_id=${batchId}`,
              'recovery_status=RECOVERY_REQUIRED',
              ...(rollbackCompensationConflicts.length > 0 ? [`conflicts=${rollbackCompensationConflicts.length}`] : []),
              ...(manifestPersistError ? [`manifest_persist_error=${manifestPersistError.message}`] : []),
            ].join('; ');
            throw new Error(`Rollback failed (${extra}): ${rbErr.message}`);
          }

          if (validBundleId) {
            const wsUpdates = {};
            for (const { entry } of validatedOps) {
              wsUpdates[entry.path] = entry.existed_before ? (entry.before_sha256 || null) : null;
            }
            updateBundleWorkspaceHashesLocked(validBundleId, pluginDataDir, wsUpdates);
          }

          return {
            status: keptExternalConflicts.length > 0 ? 'MODIFIED_SINCE_BATCH' : 'RESTORED',
            batch_id: batchId,
            ...(keptExternalConflicts.length > 0 ? { conflicts: keptExternalConflicts } : {}),
            restored_files: restoredFiles,
            removed_created_files: removedCreatedFiles,
          };
        },
        { pluginDataDir },
      );
    },
    { pluginDataDir },
  );
}
