import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import {
  estimateTokens,
  isBinaryPath,
  isLikelyBinaryBuffer,
  loadWorkspaceIgnore,
  normalizeToLf,
  resolveInsideWorkspace,
  resolvePluginDataDir,
  resolveWorkspaceRoot,
  sha256Text,
  toPosixRel,
} from './paths.mjs';
import { isBlockedSecretFile, redactSecrets } from './secrets.mjs';
import { listWorkspaceFiles, searchFilesWithMatches } from './ripgrep.mjs';
import { encodeSelectiveHashline } from './hashline.mjs';
import {
  buildDependencyGraphAndRepoMap,
  detectLanguage,
  findSymbolLineRange,
  foldToSkeleton,
} from './treesitter.mjs';

const DEFAULT_TOKEN_BUDGET = Number(process.env.DEFAULT_TOKEN_BUDGET || 35000);
const SOFT_WARN_TOKENS = Number(process.env.SOFT_WARN_TOKENS || 50000);
const HARD_CAP_TOKENS = Number(process.env.HARD_CAP_TOKENS || 85000);
const HASHLINE_MAX_TARGET_LINES = Number(process.env.HASHLINE_MAX_TARGET_LINES || 2000);

function xmlAttrEscape(str) {
  return String(str ?? '')
    .replace(/&/g, '&amp;')
    .replace(/"/g, '&quot;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;');
}

function wrapCdataSafe(text) {
  // Prevent accidental closing of XML tags inside source code
  return `<![CDATA[${String(text ?? '').replace(/]]>/g, ']]]]><![CDATA[>')}]]>`;
}

function makeBundleId() {
  const ts = new Date().toISOString().replace(/[-:.TZ]/g, '').slice(0, 14);
  const rand = crypto.randomBytes(3).toString('hex');
  return `bnd_${ts}_${rand}`;
}

function readSafeSourceFile(workspaceRoot, rawPath, ig) {
  const abs = resolveInsideWorkspace(workspaceRoot, rawPath);
  const rel = toPosixRel(workspaceRoot, abs);
  if (!fs.existsSync(abs) || !fs.statSync(abs).isFile()) {
    return { ok: false, rel, warning: `File not found: ${rel}` };
  }
  if (isBlockedSecretFile(rel)) {
    return { ok: false, rel, warning: `Blocked secret file: ${rel}` };
  }
  if (isBinaryPath(rel)) {
    return { ok: false, rel, warning: `Skipped binary file: ${rel}` };
  }
  if (ig && ig.ignores(rel)) {
    return { ok: false, rel, warning: `Skipped ignored file: ${rel}` };
  }
  const buf = fs.readFileSync(abs);
  if (isLikelyBinaryBuffer(buf)) {
    return { ok: false, rel, warning: `Skipped binary content: ${rel}` };
  }
  const rawText = buf.toString('utf8');
  const sha256 = sha256Text(rawText);
  const redactedRes = redactSecrets(rawText);
  return {
    ok: true,
    abs,
    rel,
    rawText,
    safeText: redactedRes.text,
    redacted: redactedRes.redacted,
    redactedHits: redactedRes.hits,
    sha256,
    lineCount: normalizeToLf(rawText).split('\n').length,
  };
}

function sliceTextByRanges(text, ranges) {
  const lf = normalizeToLf(text);
  const lines = lf.split('\n');
  const out = [];
  for (const [rawStart, rawEnd] of ranges) {
    const s = Math.max(1, Number(rawStart) || 1);
    const e = Math.min(lines.length, Number(rawEnd) || lines.length);
    if (s > e) continue;
    out.push({ startLine: s, endLine: e, text: lines.slice(s - 1, e).join('\n') });
  }
  return out;
}

/**
 * Parses a need_files item such as:
 *  - "src/foo.ts"
 *  - "src/foo.ts:myFunction"
 *  - "src/foo.ts:10-80"
 */
function parseNeedSpec(spec) {
  const s = String(spec || '').trim();
  // Keep Windows drive letter intact if present (e.g. C:\...)
  const drivePrefix = /^[A-Za-z]:[\\/]/.test(s) ? s.slice(0, 2) : '';
  const rest = drivePrefix ? s.slice(2) : s;
  const colonIdx = rest.lastIndexOf(':');
  if (colonIdx <= 0) {
    return { filePath: s, lineRange: null, symbol: null };
  }
  const filePath = drivePrefix + rest.slice(0, colonIdx);
  const qualifier = rest.slice(colonIdx + 1).trim();
  const rangeMatch = qualifier.match(/^(\d+)-(\d+)$/);
  if (rangeMatch) {
    return { filePath, lineRange: [Number(rangeMatch[1]), Number(rangeMatch[2])], symbol: null };
  }
  if (/^[A-Za-z_$][A-Za-z0-9_$]*$/.test(qualifier)) {
    return { filePath, lineRange: null, symbol: qualifier };
  }
  return { filePath: s, lineRange: null, symbol: null };
}

export function getBundlesDir(pluginDataDir = '') {
  const dir = path.join(resolvePluginDataDir(pluginDataDir), 'bundles');
  fs.mkdirSync(dir, { recursive: true });
  return dir;
}

export function loadBundleMeta(bundleId, pluginDataDir = '') {
  const metaPath = path.join(getBundlesDir(pluginDataDir), `${bundleId}.meta.json`);
  if (!fs.existsSync(metaPath)) return null;
  return JSON.parse(fs.readFileSync(metaPath, 'utf8'));
}

export function listSavedBundles(pluginDataDir = '', limit = 30) {
  const dir = getBundlesDir(pluginDataDir);
  const metas = fs
    .readdirSync(dir)
    .filter((f) => f.endsWith('.meta.json'))
    .map((f) => {
      try {
        return JSON.parse(fs.readFileSync(path.join(dir, f), 'utf8'));
      } catch {
        return null;
      }
    })
    .filter(Boolean)
    .sort((a, b) => String(b.created_at || '').localeCompare(String(a.created_at || '')))
    .slice(0, limit);
  return metas;
}

export async function packContext(params = {}) {
  const workspaceRoot = resolveWorkspaceRoot(params.workspace_root);
  const pluginDataDir = resolvePluginDataDir(params.plugin_data_dir);
  const mode = params.append_to_bundle_id
    ? 'append_delta'
    : (params.mode || (params.targets?.length ? 'pack' : 'discover'));

  const tokenBudget = Number(params.token_budget) > 0 ? Number(params.token_budget) : DEFAULT_TOKEN_BUDGET;
  const softWarnTokens = Number(params.soft_warn_tokens) > 0 ? Number(params.soft_warn_tokens) : SOFT_WARN_TOKENS;
  const hardCapTokens = Number(params.hard_cap_tokens) > 0 ? Number(params.hard_cap_tokens) : HARD_CAP_TOKENS;
  const include = Array.isArray(params.include) ? params.include : [];
  const exclude = Array.isArray(params.exclude) ? params.exclude : [];
  const warnings = [];

  // ---------------------------------------------------------------------------
  // MODE 1: DISCOVER (0-Token ripgrep pre-filter + PageRank Repo Map)
  // ---------------------------------------------------------------------------
  if (mode === 'discover') {
    const maxDiscover = Number(params.max_discover) > 0 ? Number(params.max_discover) : 40;
    const searchRes = params.query
      ? await searchFilesWithMatches(workspaceRoot, params.query, {
          include,
          exclude,
          maxFiles: maxDiscover,
          regex: Boolean(params.regex),
        })
      : await listWorkspaceFiles(workspaceRoot, { include, exclude, maxFiles: maxDiscover });

    const allListed = await listWorkspaceFiles(workspaceRoot, { include, exclude, maxFiles: 1200 });
    const graph = await buildDependencyGraphAndRepoMap(workspaceRoot, allListed.files, {
      maxAnalyzeFiles: 250,
    });
    const repoMap = graph.formatRepoMap({
      maxTokens: 1400,
      priorityFiles: searchRes.files.slice(0, 20),
    });

    const candidates = searchRes.files.map((rel) => {
      const abs = path.join(workspaceRoot, rel);
      let bytes = 0;
      try {
        bytes = fs.statSync(abs).size;
      } catch {}
      return {
        path: rel,
        language: detectLanguage(rel),
        est_tokens: Math.ceil(bytes / 3.6),
        rank: Number((graph.ranks.get(rel) || 0).toFixed(4)),
      };
    });

    return {
      mode: 'discover',
      workspace_root: workspaceRoot,
      search_engine: searchRes.engine,
      matched_count: candidates.length,
      candidates,
      repo_map: repoMap.text,
      repo_map_tokens: repoMap.tokenCount,
      warnings,
    };
  }

  // ---------------------------------------------------------------------------
  // MODE 3: APPEND_DELTA (Append-Only Delta Packing to preserve KV prompt cache)
  // ---------------------------------------------------------------------------
  if (mode === 'append_delta') {
    const baseId = String(params.append_to_bundle_id || '').trim();
    const meta = loadBundleMeta(baseId, pluginDataDir);
    if (!meta) {
      throw new Error(`Base bundle not found for append_to_bundle_id="${baseId}"`);
    }
    const baseWorkspace = meta.workspace_root || workspaceRoot;
    const ig = loadWorkspaceIgnore(baseWorkspace, exclude);
    const requestedSpecs = [
      ...(Array.isArray(params.need_files) ? params.need_files : []),
      ...(Array.isArray(params.targets) ? params.targets : []),
      ...(Array.isArray(params.skeletons) ? params.skeletons : []),
    ];
    const requestedTier = params.delta_tier === 'skeleton' ? 'skeleton' : 'editable';
    const editFormat = params.format && params.format !== 'auto' ? params.format : meta.edit_format;

    const deltaXmlParts = [];
    const addedFiles = [];
    const newHashes = { ...(meta.file_hashes || {}) };
    const slicesMap = params.slices && typeof params.slices === 'object' ? params.slices : {};

    for (const rawSpec of requestedSpecs) {
      const spec = parseNeedSpec(rawSpec);
      const readRes = readSafeSourceFile(baseWorkspace, spec.filePath, ig);
      if (!readRes.ok) {
        warnings.push(readRes.warning);
        continue;
      }
      if (readRes.redacted) {
        warnings.push(`Redacted secrets in ${readRes.rel}`);
      }
      newHashes[readRes.rel] = readRes.sha256;

      let ranges = slicesMap[readRes.rel] || slicesMap[spec.filePath] || null;
      if (!ranges && spec.lineRange) {
        ranges = [spec.lineRange];
      } else if (!ranges && spec.symbol) {
        const symRange = await findSymbolLineRange(readRes.safeText, readRes.rel, spec.symbol);
        if (symRange) ranges = [symRange];
        else warnings.push(`Symbol "${spec.symbol}" not found in ${readRes.rel}; included full file.`);
      }

      let bodyContent = readRes.safeText;
      let rangeAttr = '';
      if (ranges && ranges.length > 0) {
        const sliced = sliceTextByRanges(readRes.safeText, ranges);
        bodyContent = sliced
          .map((seg) =>
            requestedTier === 'editable' && editFormat === 'selective_hashline'
              ? encodeSelectiveHashline(seg.text, seg.startLine)
              : seg.text,
          )
          .join('\n// ... [slice gap] ...\n');
        rangeAttr = ` lines="${sliced.map((s) => `${s.startLine}-${s.endLine}`).join(',')}"`;
      } else if (requestedTier === 'skeleton') {
        const folded = await foldToSkeleton(readRes.safeText, readRes.rel);
        bodyContent = folded.text;
      } else if (editFormat === 'selective_hashline') {
        bodyContent = encodeSelectiveHashline(readRes.safeText, 1);
      }

      const formatAttr = requestedTier === 'editable' ? ` format="${xmlAttrEscape(editFormat)}"` : '';
      deltaXmlParts.push(
        `  <file path="${xmlAttrEscape(readRes.rel)}" tier="${requestedTier}" sha256="${readRes.sha256}"${formatAttr}${rangeAttr}>${wrapCdataSafe(bodyContent)}</file>`,
      );
      addedFiles.push(readRes.rel);
    }

    const nextSeq = (Array.isArray(meta.deltas) ? meta.deltas.length : 0) + 1;
    const deltaId = `${baseId}-delta-${nextSeq}`;
    const bundlesDir = getBundlesDir(pluginDataDir);
    const deltaPath = path.join(bundlesDir, `${deltaId}.xml`);
    const deltaXml =
      `<oneshot_delta parent_bundle_id="${xmlAttrEscape(baseId)}" delta_id="${xmlAttrEscape(deltaId)}" edit_format="${xmlAttrEscape(editFormat)}">\n` +
      deltaXmlParts.join('\n') +
      `\n</oneshot_delta>\n`;

    fs.writeFileSync(deltaPath, deltaXml, 'utf8');
    const deltaTokens = estimateTokens(deltaXml);

    meta.file_hashes = newHashes;
    meta.deltas = [...(meta.deltas || []), { delta_id: deltaId, path: deltaPath, files: addedFiles, token_count: deltaTokens }];
    meta.total_token_count = (meta.total_token_count || meta.token_count || 0) + deltaTokens;
    fs.writeFileSync(path.join(bundlesDir, `${baseId}.meta.json`), JSON.stringify(meta, null, 2), 'utf8');

    return {
      mode: 'append_delta',
      bundle_id: baseId,
      delta_id: deltaId,
      bundle_path: deltaPath,
      parent_bundle_immutable: true,
      edit_format: editFormat,
      added_files: addedFiles,
      token_count: deltaTokens,
      cumulative_token_count: meta.total_token_count,
      file_hashes: Object.fromEntries(addedFiles.map((f) => [f, newHashes[f]])),
      warnings,
    };
  }

  // ---------------------------------------------------------------------------
  // MODE 2: PACK (Tier 1 targets + Tier 2 skeletons + Tier 3 PageRank Repo Map)
  // ---------------------------------------------------------------------------
  const ig = loadWorkspaceIgnore(workspaceRoot, exclude);
  const slicesMap = params.slices && typeof params.slices === 'object' ? params.slices : {};
  const rawTargets = Array.isArray(params.targets) ? params.targets : [];
  const rawSkeletons = Array.isArray(params.skeletons) ? params.skeletons : [];

  const targetFiles = [];
  const targetSeen = new Set();
  for (const t of rawTargets) {
    const readRes = readSafeSourceFile(workspaceRoot, t, ig);
    if (!readRes.ok) {
      warnings.push(readRes.warning);
      continue;
    }
    if (targetSeen.has(readRes.rel)) continue;
    targetSeen.add(readRes.rel);
    if (readRes.redacted) warnings.push(`Redacted secrets in ${readRes.rel}`);
    targetFiles.push(readRes);
  }

  // Build workspace graph when auto_deps is enabled or for Tier 3 repo map
  const includeRepoMap = params.include_repo_map !== false;
  let graph = null;
  let autoDeps = [];
  if (params.auto_deps !== false || includeRepoMap) {
    const listed = await listWorkspaceFiles(workspaceRoot, { include, exclude, maxFiles: 2500 });
    graph = await buildDependencyGraphAndRepoMap(workspaceRoot, listed.files, {
      maxAnalyzeFiles: 260,
      seedFiles: targetFiles.map((f) => f.rel),
    });
    if (params.auto_deps !== false && targetFiles.length > 0) {
      autoDeps = graph.getNeighbors(
        targetFiles.map((f) => f.rel),
        Number(params.max_auto_deps) > 0 ? Number(params.max_auto_deps) : 10,
      );
    }
  }

  const skeletonFiles = [];
  const skeletonSeen = new Set();
  for (const s of [...rawSkeletons, ...autoDeps]) {
    const readRes = readSafeSourceFile(workspaceRoot, s, ig);
    if (!readRes.ok) {
      if (rawSkeletons.includes(s)) warnings.push(readRes.warning);
      continue;
    }
    if (targetSeen.has(readRes.rel) || skeletonSeen.has(readRes.rel)) continue;
    skeletonSeen.add(readRes.rel);
    if (readRes.redacted) warnings.push(`Redacted secrets in ${readRes.rel}`);
    skeletonFiles.push(readRes);
  }

  // Edit-density automatic format switcher
  const totalTargetLines = targetFiles.reduce((acc, f) => acc + f.lineCount, 0);
  let editFormat = params.format || 'auto';
  if (editFormat === 'auto') {
    editFormat = totalTargetLines > HASHLINE_MAX_TARGET_LINES ? 'search_replace' : 'selective_hashline';
  }
  if (editFormat !== 'selective_hashline' && editFormat !== 'search_replace') {
    editFormat = 'selective_hashline';
  }

  // Render Tier 1 editable entries
  const renderedTargets = [];
  for (const f of targetFiles) {
    const ranges = slicesMap[f.rel] || null;
    let body;
    let rangeAttr = '';
    if (ranges && ranges.length > 0) {
      const sliced = sliceTextByRanges(f.safeText, ranges);
      body = sliced
        .map((seg) => (editFormat === 'selective_hashline' ? encodeSelectiveHashline(seg.text, seg.startLine) : seg.text))
        .join('\n// ... [slice gap] ...\n');
      rangeAttr = ` lines="${sliced.map((s) => `${s.startLine}-${s.endLine}`).join(',')}"`;
    } else {
      body = editFormat === 'selective_hashline' ? encodeSelectiveHashline(f.safeText, 1) : f.safeText;
    }
    renderedTargets.push({
      file: f,
      tier: 'editable',
      rangeAttr,
      body,
      tokens: estimateTokens(body),
    });
  }

  // Render Tier 2 skeleton entries (NO Hashline anchors to avoid read-only anchor tax!)
  const renderedSkeletons = [];
  for (const f of skeletonFiles) {
    const folded = await foldToSkeleton(f.safeText, f.rel);
    renderedSkeletons.push({
      file: f,
      tier: 'skeleton',
      foldedCount: folded.foldedCount,
      body: folded.text,
      tokens: estimateTokens(folded.text),
      rank: graph?.ranks.get(f.rel) || 0,
      explicit: rawSkeletons.some((r) => toPosixRel(workspaceRoot, resolveInsideWorkspace(workspaceRoot, r)) === f.rel),
    });
  }

  // Tier 3 Repo Map
  let repoMapText = '';
  let repoMapTokens = 0;
  if (includeRepoMap && graph) {
    const rm = graph.formatRepoMap({
      maxTokens: 1400,
      priorityFiles: [...targetFiles.map((f) => f.rel), ...skeletonFiles.map((f) => f.rel)],
    });
    repoMapText = rm.text;
    repoMapTokens = rm.tokenCount;
  }

  // Token Budget Enforcement & Auto-Demotion
  const calcTotal = () =>
    repoMapTokens +
    renderedTargets.reduce((a, x) => a + x.tokens, 0) +
    renderedSkeletons.reduce((a, x) => a + x.tokens, 0);

  // 1) If over tokenBudget, first trim lowest-priority non-explicit Tier 2 skeletons
  if (calcTotal() > tokenBudget && renderedSkeletons.length > 0) {
    renderedSkeletons.sort((a, b) => Number(b.explicit) - Number(a.explicit) || b.rank - a.rank);
    while (calcTotal() > tokenBudget && renderedSkeletons.length > 0) {
      const last = renderedSkeletons[renderedSkeletons.length - 1];
      if (last.explicit && calcTotal() <= softWarnTokens) break;
      const dropped = renderedSkeletons.pop();
      warnings.push(`Budget auto-trimmed Tier 2 skeleton: ${dropped.file.rel} (${dropped.tokens} tokens)`);
    }
  }

  // 2) If still over softWarnTokens, shrink Repo Map
  if (calcTotal() > softWarnTokens && repoMapTokens > 400) {
    const lines = repoMapText.split('\n').slice(0, 20);
    repoMapText = lines.join('\n');
    repoMapTokens = estimateTokens(repoMapText);
    warnings.push('Budget auto-trimmed Tier 3 repo map to stay below soft warning threshold.');
  }

  // 3) If still over hardCapTokens, demote trailing Tier 1 targets (after the first) to skeletons
  if (calcTotal() > hardCapTokens && renderedTargets.length > 1) {
    for (let i = renderedTargets.length - 1; i >= 1 && calcTotal() > hardCapTokens; i--) {
      const item = renderedTargets[i];
      const folded = await foldToSkeleton(item.file.safeText, item.file.rel);
      const foldedTokens = estimateTokens(folded.text);
      if (foldedTokens < item.tokens) {
        item.tier = 'skeleton';
        item.body = folded.text;
        item.tokens = foldedTokens;
        warnings.push(
          `Hard cap (${hardCapTokens} tokens) auto-demoted ${item.file.rel} to Tier 2 skeleton; use <need_files> if full source is required.`,
        );
      }
    }
  }

  const finalTokenEstimate = calcTotal();
  if (finalTokenEstimate > softWarnTokens) {
    warnings.push(
      `Bundle size (~${finalTokenEstimate} tokens) exceeds soft warning (${softWarnTokens}); consider passing line slices to prevent context rot.`,
    );
  }

  // Emit XML bundle to ${PLUGIN_DATA}/bundles/<bundle_id>.xml
  const bundleId = makeBundleId();
  const bundlesDir = getBundlesDir(pluginDataDir);
  const bundlePath = path.join(bundlesDir, `${bundleId}.xml`);
  const fileHashes = {};
  const xmlFiles = [];

  for (const item of renderedTargets) {
    fileHashes[item.file.rel] = item.file.sha256;
    const formatAttr = item.tier === 'editable' ? ` format="${xmlAttrEscape(editFormat)}"` : '';
    xmlFiles.push(
      `    <file path="${xmlAttrEscape(item.file.rel)}" tier="${item.tier}" sha256="${item.file.sha256}" lines="${item.file.lineCount}"${formatAttr}${item.rangeAttr}>${wrapCdataSafe(item.body)}</file>`,
    );
  }
  for (const item of renderedSkeletons) {
    fileHashes[item.file.rel] = item.file.sha256;
    xmlFiles.push(
      `    <file path="${xmlAttrEscape(item.file.rel)}" tier="skeleton" sha256="${item.file.sha256}" folded_bodies="${item.foldedCount}">${wrapCdataSafe(item.body)}</file>`,
    );
  }

  const repoMapBlock = repoMapText
    ? `  <repo_map>${wrapCdataSafe(repoMapText)}</repo_map>\n`
    : '';

  const xml =
    `<oneshot_bundle bundle_id="${xmlAttrEscape(bundleId)}" workspace="${xmlAttrEscape(workspaceRoot)}" edit_format="${xmlAttrEscape(editFormat)}" token_budget="${tokenBudget}">\n` +
    repoMapBlock +
    `  <files>\n` +
    xmlFiles.join('\n') +
    `\n  </files>\n` +
    `</oneshot_bundle>\n`;

  fs.writeFileSync(bundlePath, xml, 'utf8');
  const actualTokenCount = estimateTokens(xml);

  const targetPaths = renderedTargets.filter((x) => x.tier === 'editable').map((x) => x.file.rel);
  const skeletonPaths = [
    ...renderedTargets.filter((x) => x.tier === 'skeleton').map((x) => x.file.rel),
    ...renderedSkeletons.map((x) => x.file.rel),
  ];

  const meta = {
    bundle_id: bundleId,
    bundle_path: bundlePath,
    workspace_root: workspaceRoot,
    created_at: new Date().toISOString(),
    edit_format: editFormat,
    token_count: actualTokenCount,
    total_token_count: actualTokenCount,
    target_files: targetPaths,
    skeleton_files: skeletonPaths,
    file_hashes: fileHashes,
    deltas: [],
    warnings,
  };
  fs.writeFileSync(path.join(bundlesDir, `${bundleId}.meta.json`), JSON.stringify(meta, null, 2), 'utf8');

  // Compact pointer manifest (~100 tokens)
  return {
    mode: 'pack',
    bundle_id: bundleId,
    bundle_path: bundlePath,
    token_count: actualTokenCount,
    edit_format: editFormat,
    target_files: targetPaths,
    skeleton_files: skeletonPaths,
    file_hashes: fileHashes,
    warnings,
  };
}
