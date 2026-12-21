import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import {
  resolveInsideWorkspace,
  resolvePluginDataDir,
  resolveWorkspaceRoot,
  sha256Text,
  toPosixRel,
} from './paths.mjs';
import { isBlockedSecretFile } from './secrets.mjs';
import { applyHashlineEdits } from './hashline.mjs';
import { applySearchReplaceEdits } from './fuzzy-patch.mjs';
import { checkSyntaxDiff } from './treesitter.mjs';
import { loadBundleMeta } from './packer.mjs';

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

function atomicWriteFile(targetPath, content) {
  fs.mkdirSync(path.dirname(targetPath), { recursive: true });
  // Always stage temp file in targetPath's own directory to stay on the same volume (avoids Windows EXDEV).
  const tmpPath = `${targetPath}.oneshot.tmp-${process.pid}-${crypto.randomBytes(3).toString('hex')}`;
  try {
    fs.writeFileSync(tmpPath, content, 'utf8');
    let lastErr = null;
    for (let attempt = 0; attempt < 3; attempt++) {
      try {
        fs.renameSync(tmpPath, targetPath);
        return;
      } catch (err) {
        lastErr = err;
        if (err && err.code === 'EXDEV') {
          fs.copyFileSync(tmpPath, targetPath);
          fs.unlinkSync(tmpPath);
          return;
        }
        if (err && (err.code === 'EPERM' || err.code === 'EBUSY') && attempt < 2) {
          // Brief synchronous pause for Windows AV / indexer handle release
          Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, 35 * (attempt + 1));
          continue;
        }
        throw err;
      }
    }
    throw lastErr;
  } catch (err) {
    try {
      if (fs.existsSync(tmpPath)) fs.unlinkSync(tmpPath);
    } catch {}
    throw err;
  }
}

export function listRecentBatches(pluginDataDir = '', limit = 25) {
  const dir = getSnapshotsDir(pluginDataDir);
  const entries = [];
  for (const name of fs.readdirSync(dir)) {
    const manifestPath = path.join(dir, name, 'manifest.json');
    if (!fs.existsSync(manifestPath)) continue;
    try {
      entries.push(JSON.parse(fs.readFileSync(manifestPath, 'utf8')));
    } catch {}
  }
  return entries
    .sort((a, b) => String(b.created_at || '').localeCompare(String(a.created_at || '')))
    .slice(0, limit);
}

/**
 * Stage 3: Deterministic 0-Token Atomic Patch Application
 * 1. Optimistic SHA-256 + Hashline CRC32 concurrency check
 * 2. In-memory Hashline or 4-tier cascading SEARCH/REPLACE application
 * 3. In-memory Tree-sitter syntax pre-check (ERROR / MISSING node diff)
 * 4. Shadow snapshot into ${PLUGIN_DATA}/snapshots/<batch_id>/
 * 5. Atomic write-all with automatic rollback on unexpected I/O error
 */
export async function applyPatchBatch(params = {}) {
  const pluginDataDir = resolvePluginDataDir(params.plugin_data_dir);
  const bundleMeta = params.bundle_id ? loadBundleMeta(params.bundle_id, pluginDataDir) : null;
  const workspaceRoot = resolveWorkspaceRoot(params.workspace_root || bundleMeta?.workspace_root);
  const defaultFormat = params.format || bundleMeta?.edit_format || 'selective_hashline';
  const dryRun = Boolean(params.dry_run);
  const skipSyntaxCheck = Boolean(params.skip_syntax_check);
  const atomicAll = params.atomic_all === true;

  const rawFileEdits = Array.isArray(params.edits) ? params.edits : [];
  if (rawFileEdits.length === 0) {
    return {
      status: 'NO_OP',
      batch_id: null,
      applied_files: [],
      failed_hunks: [],
      syntax_errors: [],
      stale_conflicts: [],
    };
  }

  // Group edits targeting the same file while preserving order
  const staleConflicts = [];
  const failedHunks = [];
  const syntaxErrors = [];
  const preparedPlans = [];

  for (const entry of rawFileEdits) {
    const abs = resolveInsideWorkspace(workspaceRoot, entry.path);
    const rel = toPosixRel(workspaceRoot, abs);

    if (isBlockedSecretFile(rel)) {
      failedHunks.push({
        path: rel,
        hunk_index: 0,
        reason: `Refusing to modify protected secret file: ${rel}`,
      });
      continue;
    }

    const existsOnDisk = fs.existsSync(abs) && fs.statSync(abs).isFile();

    // Handle explicit file creation
    if (entry.action === 'create' || entry.create_file === true) {
      if (existsOnDisk && !entry.overwrite) {
        staleConflicts.push({
          path: rel,
          reason: 'File already exists on disk (set overwrite: true to replace).',
        });
        continue;
      }
      const nextContent = String(entry.content ?? entry.replacement ?? '');
      if (!skipSyntaxCheck) {
        const syn = await checkSyntaxDiff('', nextContent, rel);
        if (syn.checked && !syn.ok) {
          syntaxErrors.push({
            path: rel,
            language: syn.language,
            errors: syn.introducedErrors,
          });
          continue;
        }
      }
      preparedPlans.push({
        abs,
        rel,
        existedBefore: existsOnDisk,
        originalContent: existsOnDisk ? fs.readFileSync(abs, 'utf8') : null,
        nextContent,
        action: 'create',
        matchTiers: [],
      });
      continue;
    }

    // Handle explicit file deletion
    if (entry.action === 'delete' || entry.delete_file === true) {
      if (!existsOnDisk) {
        staleConflicts.push({ path: rel, reason: 'Target file does not exist for deletion.' });
        continue;
      }
      const originalContent = fs.readFileSync(abs, 'utf8');
      const actualSha = sha256Text(originalContent);
      const expectedSha = entry.expected_sha256 || bundleMeta?.file_hashes?.[rel] || null;
      if (expectedSha && expectedSha !== actualSha) {
        staleConflicts.push({
          path: rel,
          expected_sha256: expectedSha,
          actual_sha256: actualSha,
          reason: 'File changed on disk since packing (SHA-256 mismatch).',
        });
        continue;
      }
      preparedPlans.push({
        abs,
        rel,
        existedBefore: true,
        originalContent,
        nextContent: null,
        action: 'delete',
        matchTiers: [],
      });
      continue;
    }

    // Normal modification
    if (!existsOnDisk) {
      failedHunks.push({
        path: rel,
        hunk_index: 0,
        reason: `Target file not found on disk: ${rel}`,
      });
      continue;
    }

    const originalContent = fs.readFileSync(abs, 'utf8');
    const actualSha = sha256Text(originalContent);
    const expectedSha = entry.expected_sha256 || bundleMeta?.file_hashes?.[rel] || null;

    // 1. Optimistic SHA-256 concurrency check
    if (expectedSha && expectedSha !== actualSha) {
      staleConflicts.push({
        path: rel,
        expected_sha256: expectedSha,
        actual_sha256: actualSha,
        reason: 'File modified on disk after packing; refusing silent overwrite.',
      });
      continue;
    }

    const fileFormat = entry.format || defaultFormat;
    const hunks = Array.isArray(entry.hunks)
      ? entry.hunks
      : (entry.diff ? [{ diff: entry.diff }] : [entry]);

    let applyRes;
    if (fileFormat === 'selective_hashline') {
      applyRes = applyHashlineEdits(originalContent, hunks);
    } else {
      applyRes = applySearchReplaceEdits(originalContent, hunks);
    }

    if (!applyRes.ok) {
      const hasStaleAnchor = applyRes.failures.some((f) => /Stale .*anchor/i.test(f.reason));
      if (hasStaleAnchor) {
        for (const f of applyRes.failures) {
          staleConflicts.push({ path: rel, ...f });
        }
      } else {
        for (const f of applyRes.failures) {
          failedHunks.push({ path: rel, ...f });
        }
      }
      continue;
    }

    // 3. In-memory Tree-sitter syntax pre-check BEFORE touching disk
    if (!skipSyntaxCheck) {
      const syn = await checkSyntaxDiff(originalContent, applyRes.content, rel);
      if (syn.checked && !syn.ok) {
        syntaxErrors.push({
          path: rel,
          language: syn.language,
          errors: syn.introducedErrors,
        });
        continue;
      }
    }

    preparedPlans.push({
      abs,
      rel,
      existedBefore: true,
      originalContent,
      nextContent: applyRes.content,
      action: 'modify',
      matchTiers: applyRes.matchTiers || [],
    });
  }

  // Hard abort on any optimistic concurrency conflict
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

  // Hard abort if syntax errors occurred or atomic_all forbids partial writes
  if (syntaxErrors.length > 0 && (atomicAll || preparedPlans.length === 0)) {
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
      failed_hunks: failedHunks,
      syntax_errors: syntaxErrors,
      stale_conflicts: [],
    };
  }

  // 4. Atomic Shadow Snapshot into ${PLUGIN_DATA}/snapshots/<batch_id>/
  const batchId = makeBatchId();
  const snapDir = path.join(getSnapshotsDir(pluginDataDir), batchId);
  const filesDir = path.join(snapDir, 'files');
  fs.mkdirSync(filesDir, { recursive: true });

  const snapshotEntries = [];
  for (let i = 0; i < preparedPlans.length; i++) {
    const plan = preparedPlans[i];
    let backupFile = null;
    if (plan.existedBefore && plan.originalContent !== null) {
      backupFile = `${String(i).padStart(3, '0')}_${crypto.createHash('md5').update(plan.rel).digest('hex').slice(0, 8)}.bak`;
      fs.writeFileSync(path.join(filesDir, backupFile), plan.originalContent, 'utf8');
    }
    snapshotEntries.push({
      path: plan.rel,
      action: plan.action,
      existed_before: plan.existedBefore,
      backup_file: backupFile,
      before_sha256: plan.originalContent !== null ? sha256Text(plan.originalContent) : null,
      after_sha256: plan.nextContent !== null ? sha256Text(plan.nextContent) : null,
    });
  }

  const manifest = {
    batch_id: batchId,
    bundle_id: params.bundle_id || null,
    workspace_root: workspaceRoot,
    created_at: new Date().toISOString(),
    files: snapshotEntries,
    rolled_back: false,
  };
  fs.writeFileSync(path.join(snapDir, 'manifest.json'), JSON.stringify(manifest, null, 2), 'utf8');

  // 5. Atomic Write-All (rolls back immediately if any disk write throws)
  const appliedFiles = [];
  try {
    for (const plan of preparedPlans) {
      if (plan.action === 'delete') {
        if (fs.existsSync(plan.abs)) fs.unlinkSync(plan.abs);
      } else {
        atomicWriteFile(plan.abs, plan.nextContent);
      }
      appliedFiles.push(plan.rel);
    }
  } catch (ioErr) {
    await rollbackPatch({ batch_id: batchId, plugin_data_dir: pluginDataDir });
    throw new Error(`Atomic write failed and rolled back (${batchId}): ${ioErr.message}`);
  }

  // Update bundle meta hashes for successfully applied files so follow-up delta calls stay coherent
  if (bundleMeta && params.bundle_id) {
    try {
      const nextHashes = { ...(bundleMeta.file_hashes || {}) };
      for (const plan of preparedPlans) {
        if (plan.action === 'delete') delete nextHashes[plan.rel];
        else nextHashes[plan.rel] = sha256Text(plan.nextContent);
      }
      bundleMeta.file_hashes = nextHashes;
      const metaPath = path.join(resolvePluginDataDir(pluginDataDir), 'bundles', `${params.bundle_id}.meta.json`);
      fs.writeFileSync(metaPath, JSON.stringify(bundleMeta, null, 2), 'utf8');
    } catch {}
  }

  const status = failedHunks.length === 0 && syntaxErrors.length === 0 ? 'SUCCESS' : 'PARTIAL_FAIL';
  return {
    status,
    batch_id: batchId,
    applied_files: appliedFiles,
    failed_hunks: failedHunks,
    syntax_errors: syntaxErrors,
    stale_conflicts: [],
  };
}

/**
 * Atomically restores all files touched by a batch_id from its shadow snapshot.
 */
export async function rollbackPatch(params = {}) {
  const batchId = String(params.batch_id || '').trim();
  if (!batchId) throw new Error('batch_id is required for rollback_patch');
  const pluginDataDir = resolvePluginDataDir(params.plugin_data_dir);
  const snapDir = path.join(getSnapshotsDir(pluginDataDir), batchId);
  const manifestPath = path.join(snapDir, 'manifest.json');
  if (!fs.existsSync(manifestPath)) {
    throw new Error(`Snapshot batch not found: ${batchId}`);
  }

  const manifest = JSON.parse(fs.readFileSync(manifestPath, 'utf8'));
  const workspaceRoot = manifest.workspace_root;
  const restoredFiles = [];
  const removedCreatedFiles = [];

  for (const entry of manifest.files || []) {
    const abs = resolveInsideWorkspace(workspaceRoot, entry.path);
    if (!entry.existed_before) {
      if (fs.existsSync(abs)) {
        fs.unlinkSync(abs);
        removedCreatedFiles.push(entry.path);
      }
    } else if (entry.backup_file) {
      const bakPath = path.join(snapDir, 'files', entry.backup_file);
      if (!fs.existsSync(bakPath)) {
        throw new Error(`Missing backup file in snapshot ${batchId}: ${entry.backup_file}`);
      }
      const origContent = fs.readFileSync(bakPath, 'utf8');
      atomicWriteFile(abs, origContent);
      restoredFiles.push(entry.path);
    }
  }

  manifest.rolled_back = true;
  manifest.rolled_back_at = new Date().toISOString();
  fs.writeFileSync(manifestPath, JSON.stringify(manifest, null, 2), 'utf8');

  return {
    status: 'RESTORED',
    batch_id: batchId,
    restored_files: restoredFiles,
    removed_created_files: removedCreatedFiles,
  };
}
