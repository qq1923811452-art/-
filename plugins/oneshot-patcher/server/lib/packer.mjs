import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import {
  atomicWriteBuffer,
  atomicWriteJson,
  countLogicalLines,
  estimateTokens,
  isBinaryPath,
  isLikelyBinaryBuffer,
  loadWorkspaceIgnore,
  normalizeToLf,
  pruneOldEntries,
  resolveCanonicalWorkspaceRoot,
  resolveInsideWorkspace,
  resolvePluginDataDir,
  resolveWorkspaceRoot,
  sameWorkspaceRoot,
  sha256Buffer,
  toPosixRel,
  validateBundleId,
} from './paths.mjs';
import { makeBundleLockKey, withLocks } from './locks.mjs';
import { isBlockedSecretFile, redactSecrets } from './secrets.mjs';
import { listWorkspaceFiles, searchFilesMatchingAny, searchFilesWithMatches } from './ripgrep.mjs';
import { encodeSelectiveHashline, encodeSelectiveHashlineLines } from './hashline.mjs';
import {
  buildDependencyGraphAndRepoMap,
  detectLanguage,
  findSymbolLineRange,
  foldToSkeleton,
} from './treesitter.mjs';

const DEFAULT_TOKEN_BUDGET = Number(process.env.DEFAULT_TOKEN_BUDGET || 35000);
const DEFAULT_SOFT_WARN_TOKENS = Number(process.env.SOFT_WARN_TOKENS || 50000);
const DEFAULT_SERVER_HARD_CAP_TOKENS = 85000;
const HASHLINE_MAX_TARGET_LINES = Number(process.env.HASHLINE_MAX_TARGET_LINES || 2000);
const DEFAULT_MAX_SOURCE_FILE_BYTES = 4 * 1024 * 1024; // 4 MB safety guard against huge generated files

function resolveServerHardCapTokens() {
  const envCap = Number(process.env.HARD_CAP_TOKENS);
  return Number.isFinite(envCap) && envCap > 0 ? Math.floor(envCap) : DEFAULT_SERVER_HARD_CAP_TOKENS;
}

/**
 * Server-side hard cap enforcement (R19, R20):
 * Callers may tighten hard_cap_tokens below the server cap (or inherited parent cap),
 * but can NEVER raise it above the server hard cap.
 */
function resolveEffectiveHardCapTokens(requestedCap, inheritedCap = null) {
  let effective = resolveServerHardCapTokens();
  const inherited = Number(inheritedCap);
  if (Number.isFinite(inherited) && inherited > 0) {
    effective = Math.min(effective, Math.floor(inherited));
  }
  const requested = Number(requestedCap);
  if (Number.isFinite(requested) && requested > 0) {
    effective = Math.min(effective, Math.floor(requested));
  }
  return effective;
}

function resolveMaxSourceFileBytes() {
  const envBytes = Number(process.env.ONESHOT_MAX_FILE_BYTES);
  return Number.isFinite(envBytes) && envBytes > 0 ? Math.floor(envBytes) : DEFAULT_MAX_SOURCE_FILE_BYTES;
}

function shouldIncludeRepoMap(params) {
  if (params.skip_repo_map === true) return false;
  if (params.include_repo_map === false) return false;
  return true;
}

function xmlAttrEscape(str) {
  return String(str ?? '')
    .replace(/&/g, '&amp;')
    .replace(/"/g, '&quot;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/\t/g, '&#9;')
    .replace(/\n/g, '&#10;')
    .replace(/\r/g, '&#13;');
}

function findInvalidXml10Char(text) {
  const s = String(text ?? '');
  let line = 1;
  let col = 1;
  for (let i = 0; i < s.length; i++) {
    const code = s.charCodeAt(i);
    if (code === 0x0a) {
      line++;
      col = 1;
      continue;
    }
    if (code === 0x09 || code === 0x0d) {
      col++;
      continue;
    }
    if (code >= 0xd800 && code <= 0xdbff) {
      const next = i + 1 < s.length ? s.charCodeAt(i + 1) : 0;
      if (next >= 0xdc00 && next <= 0xdfff) {
        i++;
        col++;
        continue;
      }
      return { code, line, col, hex: `U+${code.toString(16).toUpperCase().padStart(4, '0')}` };
    }
    if (code >= 0xdc00 && code <= 0xdfff) {
      return { code, line, col, hex: `U+${code.toString(16).toUpperCase().padStart(4, '0')}` };
    }
    if ((code >= 0x20 && code <= 0xd7ff) || (code >= 0xe000 && code <= 0xfffd)) {
      col++;
      continue;
    }
    return { code, line, col, hex: `U+${code.toString(16).toUpperCase().padStart(4, '0')}` };
  }
  return null;
}

function assertValidXml10Text(xml, label = 'XML bundle') {
  const invalid = findInvalidXml10Char(xml);
  if (invalid) {
    throw new Error(
      `Invalid XML 1.0 character ${invalid.hex} at line ${invalid.line}, column ${invalid.col} while building ${label}; refusing to publish unparseable XML without modifying source files.`,
    );
  }
}

function wrapCdataSafe(text) {
  return `<![CDATA[${String(text ?? '').replace(/]]>/g, ']]]]><![CDATA[>')}]]>`;
}

function makeBundleId() {
  const ts = new Date().toISOString().replace(/[-:.TZ]/g, '').slice(0, 14);
  const rand = crypto.randomBytes(3).toString('hex');
  return `bnd_${ts}_${rand}`;
}

/**
 * Reads a validated 64-hex sha256 recorded on a specific delta entry for `rel`,
 * or returns null when the delta lacks per-delta hashes or omits `rel` (G01, G03).
 */
export function getRecordedDeltaHash(delta, rel) {
  const hashes = delta?.file_hashes;
  if (!hashes || typeof hashes !== 'object' || !Object.hasOwn(hashes, rel)) return null;
  const hash = hashes[rel];
  return typeof hash === 'string' && /^[0-9a-f]{64}$/.test(hash) ? hash : null;
}

/**
 * Unified per-path baseline hash classification shared across pack, append_delta, apply, and rollback
 * (fixes F02, F03, and G01 without disabling healthy bundles, delta-free legacy bundles, or Batch 2
 * bundles whose deltas carry complete per-delta hashes):
 * - Any path listed in any delta without a valid recorded hash enters `legacyDeltaPaths` -> `uncertainPaths`.
 * - Never infers baseline trustworthiness from `baselineHash !== fileHash` (G01).
 */
export function resolveBundleHashState(meta) {
  const trustedBaselines = {};
  const uncertainPaths = new Set();
  const legacyDeltaPaths = new Set();

  if (!meta || typeof meta !== 'object') {
    return { trustedBaselines, uncertainPaths, legacyDeltaPaths };
  }

  const rawBaseline =
    meta.baseline_file_hashes && typeof meta.baseline_file_hashes === 'object'
      ? meta.baseline_file_hashes
      : null;
  const rawFileHashes =
    meta.file_hashes && typeof meta.file_hashes === 'object'
      ? meta.file_hashes
      : {};
  const deltas = Array.isArray(meta.deltas) ? meta.deltas : [];
  const baseDeclaredPaths = new Set([
    ...(Array.isArray(meta.target_files) ? meta.target_files : []),
    ...(Array.isArray(meta.skeleton_files) ? meta.skeleton_files : []),
  ]);
  const persistedUncertain = new Set(
    Array.isArray(meta.uncertain_baseline_paths) ? meta.uncertain_baseline_paths : [],
  );

  for (const d of deltas) {
    for (const p of Array.isArray(d?.files) ? d.files : []) {
      if (typeof p === 'string' && p && getRecordedDeltaHash(d, p) === null) {
        legacyDeltaPaths.add(p);
      }
    }
  }

  const allKnownPaths = new Set([
    ...Object.keys(rawBaseline || {}),
    ...Object.keys(rawFileHashes),
    ...baseDeclaredPaths,
    ...legacyDeltaPaths,
    ...persistedUncertain,
  ]);

  for (const p of allKnownPaths) {
    if (persistedUncertain.has(p) || legacyDeltaPaths.has(p)) {
      uncertainPaths.add(p);
      continue;
    }

    const baselineHash = rawBaseline && typeof rawBaseline[p] === 'string' ? rawBaseline[p] : null;
    const fileHash = typeof rawFileHashes[p] === 'string' ? rawFileHashes[p] : null;
    const resolved = baselineHash || fileHash;
    if (resolved) trustedBaselines[p] = resolved;
  }

  return { trustedBaselines, uncertainPaths, legacyDeltaPaths };
}

function normalizeSlicesMap(workspaceRoot, rawSlices) {
  const map = new Map();
  if (!rawSlices || typeof rawSlices !== 'object') return map;
  for (const [k, ranges] of Object.entries(rawSlices)) {
    if (!Array.isArray(ranges) || ranges.length === 0) continue;
    try {
      const abs = resolveInsideWorkspace(workspaceRoot, k);
      const rel = toPosixRel(workspaceRoot, abs);
      map.set(rel, ranges);
    } catch {
      map.set(String(k).replace(/\\/g, '/').replace(/^\.\//, ''), ranges);
    }
  }
  return map;
}

function readSafeSourceFile(workspaceRoot, rawPath, ig) {
  const abs = resolveInsideWorkspace(workspaceRoot, rawPath);
  const rel = toPosixRel(workspaceRoot, abs);
  let st;
  try {
    st = fs.statSync(abs);
  } catch {
    return { ok: false, rel, warning: `File not found: ${rel}` };
  }
  if (!st.isFile()) {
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
  const maxBytes = resolveMaxSourceFileBytes();
  if (st.size > maxBytes) {
    return {
      ok: false,
      rel,
      warning: `Skipped oversized file (${(st.size / 1024 / 1024).toFixed(2)} MB > ${(maxBytes / 1024 / 1024).toFixed(2)} MB limit): ${rel}`,
    };
  }
  const buf = fs.readFileSync(abs);
  if (isLikelyBinaryBuffer(buf)) {
    return { ok: false, rel, warning: `Skipped binary content: ${rel}` };
  }
  const sha256 = sha256Buffer(buf);
  const rawDecoded = buf.toString('utf8');
  const textWithoutBom = rawDecoded.startsWith('\uFEFF') ? rawDecoded.slice(1) : rawDecoded;
  const lineCount = countLogicalLines(textWithoutBom);
  const redactedRes = redactSecrets(textWithoutBom);
  return {
    ok: true,
    abs,
    rel,
    safeText: redactedRes.text,
    redacted: redactedRes.redacted,
    redactedHits: redactedRes.hits,
    redactedLines: [...redactedRes.redactedLines],
    sha256,
    lineCount,
  };
}

function splitLogicalLines(text) {
  const lf = normalizeToLf(String(text ?? ''));
  if (lf.length === 0) return [];
  const body = lf.endsWith('\n') ? lf.slice(0, -1) : lf;
  return body.split('\n');
}

function normalizeExplicitRange(rawRange, lineCount) {
  if (!Array.isArray(rawRange) || rawRange.length < 2) return null;
  const rawStart = Number(rawRange[0]);
  const rawEnd = Number(rawRange[1]);
  if (!Number.isFinite(rawStart) || !Number.isFinite(rawEnd)) return null;
  const startInt = Math.trunc(rawStart);
  const endInt = Math.trunc(rawEnd);
  if (startInt > endInt) return null;
  if (lineCount <= 0 || endInt < 1 || startInt > lineCount) return null;
  const s = Math.max(1, startInt);
  const e = Math.min(lineCount, endInt);
  return s <= e ? [s, e] : null;
}

function formatRequestedRanges(ranges) {
  return (ranges || [])
    .map((r) => (Array.isArray(r) ? `${r[0]}-${r[1]}` : String(r)))
    .join(',');
}

function sliceTextByRanges(text, ranges) {
  const lines = splitLogicalLines(text);
  if (lines.length === 0) return [];
  const out = [];
  for (const rawRange of ranges) {
    const norm = normalizeExplicitRange(rawRange, lines.length);
    if (!norm) continue;
    const [s, e] = norm;
    const sliceLines = lines.slice(s - 1, e);
    out.push({ startLine: s, endLine: e, lines: sliceLines, text: sliceLines.join('\n') });
  }
  return out;
}

function countEffectiveLines(file, ranges) {
  if (!ranges || ranges.length === 0) return file.lineCount;
  let total = 0;
  for (const rawRange of ranges) {
    const norm = normalizeExplicitRange(rawRange, file.lineCount);
    if (norm) total += norm[1] - norm[0] + 1;
  }
  return total > 0 ? total : file.lineCount;
}

/**
 * Parses a need_files item such as:
 *  - "src/foo.ts"
 *  - "src/foo.ts:myFunction"
 *  - "src/foo.ts:10-80"
 */
function parseNeedSpec(spec) {
  const s = String(spec ?? '');
  const drivePrefix = /^[A-Za-z]:[\\/]/.test(s) ? s.slice(0, 2) : '';
  const rest = drivePrefix ? s.slice(2) : s;
  const colonIdx = rest.lastIndexOf(':');
  if (colonIdx <= 0) {
    return { filePath: s, lineRange: null, symbol: null };
  }
  const filePath = drivePrefix + rest.slice(0, colonIdx);
  const qualifier = rest.slice(colonIdx + 1);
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

function bundleGroupKey(fileName) {
  const m = String(fileName).match(/^(bnd_\d+_[0-9a-f]+)/);
  return m ? m[1] : fileName;
}

export function loadBundleMeta(bundleId, pluginDataDir = '') {
  const validId = validateBundleId(bundleId);
  const metaPath = path.join(getBundlesDir(pluginDataDir), `${validId}.meta.json`);
  if (!fs.existsSync(metaPath)) return null;
  return JSON.parse(fs.readFileSync(metaPath, 'utf8'));
}

export function listSavedBundles(pluginDataDir = '', limit = 30, { workspaceRoot = '' } = {}) {
  const dir = getBundlesDir(pluginDataDir);
  const rawFilterRoot = workspaceRoot === undefined || workspaceRoot === null ? '' : String(workspaceRoot);
  const filterRoot = rawFilterRoot.trim().length > 0 ? rawFilterRoot : '';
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
    .filter((m) => {
      if (!m) return false;
      if (!filterRoot) return true;
      return Boolean(m.workspace_root && sameWorkspaceRoot(m.workspace_root, filterRoot));
    })
    .sort((a, b) => String(b.created_at || '').localeCompare(String(a.created_at || '')))
    .slice(0, limit);
  return metas;
}

function buildBundleXml({
  bundleId,
  workspaceRoot,
  editFormat,
  tokenBudget,
  repoMapText,
  renderedTargets,
  renderedSkeletons,
}) {
  const xmlFiles = [];
  for (const item of renderedTargets) {
    const formatAttr = item.tier === 'editable' ? ` format="${xmlAttrEscape(editFormat)}"` : '';
    const foldedAttr = item.tier === 'skeleton' ? ` folded_bodies="${item.foldedCount || 0}"` : '';
    const rangeAttr = item.tier === 'editable' ? item.rangeAttr : '';
    const redactedAttr = item.file.redacted ? ` redacted_lines="${item.file.redactedLines.join(',')}"` : '';
    xmlFiles.push(
      `    <file path="${xmlAttrEscape(item.file.rel)}" tier="${item.tier}" sha256="${item.file.sha256}" total_lines="${item.file.lineCount}"${formatAttr}${foldedAttr}${rangeAttr}${redactedAttr}>${wrapCdataSafe(item.body)}</file>`,
    );
  }
  for (const item of renderedSkeletons) {
    const foldedAttr = item.rangeAttr ? '' : ` folded_bodies="${item.foldedCount}"`;
    const rangeAttr = item.rangeAttr || '';
    const redactedAttr = item.file.redacted ? ` redacted_lines="${item.file.redactedLines.join(',')}"` : '';
    xmlFiles.push(
      `    <file path="${xmlAttrEscape(item.file.rel)}" tier="skeleton" sha256="${item.file.sha256}" total_lines="${item.file.lineCount}"${foldedAttr}${rangeAttr}${redactedAttr}>${wrapCdataSafe(item.body)}</file>`,
    );
  }

  const repoMapBlock = repoMapText
    ? `  <repo_map>${wrapCdataSafe(repoMapText)}</repo_map>\n`
    : '';

  return (
    `<oneshot_bundle bundle_id="${xmlAttrEscape(bundleId)}" workspace="${xmlAttrEscape(workspaceRoot)}" edit_format="${xmlAttrEscape(editFormat)}" token_budget="${tokenBudget}">\n` +
    repoMapBlock +
    `  <files>\n` +
    xmlFiles.join('\n') +
    `\n  </files>\n` +
    `</oneshot_bundle>\n`
  );
}

function buildSliceSuggestion(largestRel, totalLines, actualTokens, capTokens) {
  if (!largestRel) {
    return 'Reduce target files or pass explicit line slices to stay within the token cap.';
  }
  const safeLines = Math.max(1, Number(totalLines) || 1);
  const ratio = actualTokens > 0 ? Math.min(0.8, (capTokens * 0.75) / actualTokens) : 0.5;
  const suggestedEnd = Math.max(1, Math.min(safeLines, Math.floor(safeLines * ratio)));
  return `Pass explicit slices (e.g. slices: { "${largestRel}": [[1, ${suggestedEnd}]] }) or reduce target files.`;
}

export async function packContext(params = {}) {
  const hasExplicitWorkspace =
    params.workspace_root !== undefined &&
    params.workspace_root !== null &&
    String(params.workspace_root).trim() !== '';
  const displayWorkspaceRoot = resolveWorkspaceRoot(params.workspace_root);
  const canonicalWorkspaceRoot = resolveCanonicalWorkspaceRoot(params.workspace_root);
  const mode = params.append_to_bundle_id
    ? 'append_delta'
    : (params.mode || (params.targets?.length ? 'pack' : 'discover'));
  // Bind pack/append_delta permanently to the canonical physical directory (H02);
  // keep resolved display path in discover mode for host/UI compatibility.
  const workspaceRoot = mode === 'discover' ? displayWorkspaceRoot : canonicalWorkspaceRoot;
  const pluginDataDir = resolvePluginDataDir(params.plugin_data_dir);

  const hardCapTokens = resolveEffectiveHardCapTokens(params.hard_cap_tokens);
  const requestedBudget = Number(params.token_budget) > 0 ? Math.floor(Number(params.token_budget)) : DEFAULT_TOKEN_BUDGET;
  const requestedSoftWarn = Number(params.soft_warn_tokens) > 0 ? Math.floor(Number(params.soft_warn_tokens)) : DEFAULT_SOFT_WARN_TOKENS;
  const tokenBudget = Math.min(requestedBudget, hardCapTokens);
  const softWarnTokens = Math.min(requestedSoftWarn, hardCapTokens);
  const include = Array.isArray(params.include) ? params.include : [];
  const exclude = Array.isArray(params.exclude) ? params.exclude : [];
  const warnings = [];

  // ---------------------------------------------------------------------------
  // MODE 1: DISCOVER (0-Token ripgrep pre-filter + PageRank Repo Map)
  // ---------------------------------------------------------------------------
  if (mode === 'discover') {
    const maxDiscover = Number(params.max_discover) > 0 ? Number(params.max_discover) : 40;
    const includeRepoMap = shouldIncludeRepoMap(params);
    const queryStr = String(params.query || '').trim();
    const queriesArr = Array.isArray(params.queries) ? params.queries.filter(Boolean) : [];

    let searchRes;
    let allListedFiles = null;

    if (queriesArr.length > 0) {
      searchRes = await searchFilesMatchingAny(workspaceRoot, queriesArr, {
        include,
        exclude,
        maxFiles: maxDiscover,
      });
    } else if (queryStr) {
      searchRes = await searchFilesWithMatches(workspaceRoot, queryStr, {
        include,
        exclude,
        maxFiles: maxDiscover,
        regex: Boolean(params.regex),
      });
      if (searchRes.files.length === 0 && !params.regex && /\s+/.test(queryStr)) {
        const tokens = queryStr.split(/\s+/).filter((t) => t.length >= 2);
        if (tokens.length > 1) {
          searchRes = await searchFilesMatchingAny(workspaceRoot, tokens, {
            include,
            exclude,
            maxFiles: maxDiscover,
          });
          if (searchRes.files.length > 0) {
            warnings.push(`Literal phrase "${queryStr}" had 0 hits; matched OR tokens [${tokens.join(', ')}].`);
          }
        }
      }
    } else {
      const listed = await listWorkspaceFiles(workspaceRoot, {
        include,
        exclude,
        maxFiles: includeRepoMap ? Math.max(1200, maxDiscover) : maxDiscover,
      });
      allListedFiles = listed.files;
      searchRes = { files: listed.files.slice(0, maxDiscover), engine: listed.engine };
    }

    let graph = null;
    let repoMap = { text: '', tokenCount: 0 };
    if (includeRepoMap) {
      if (!allListedFiles) {
        const listed = await listWorkspaceFiles(workspaceRoot, { include, exclude, maxFiles: 1200 });
        allListedFiles = listed.files;
      }
      graph = await buildDependencyGraphAndRepoMap(workspaceRoot, allListedFiles, {
        maxAnalyzeFiles: 250,
        seedFiles: searchRes.files.slice(0, 12),
      });
      repoMap = graph.formatRepoMap({
        maxTokens: 1400,
        priorityFiles: searchRes.files.slice(0, 20),
      });
    }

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
        rank: Number((graph?.ranks.get(rel) || 0).toFixed(4)),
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
  // MODE 3: APPEND_DELTA (Serialized, Immutable-Baseline, Workspace-Checked, Hard-Cap-Enforced)
  // ---------------------------------------------------------------------------
  if (mode === 'append_delta') {
    const baseId = validateBundleId(params.append_to_bundle_id);

    return await withLocks(
      [makeBundleLockKey(pluginDataDir, baseId)],
      async () => {
        const meta = loadBundleMeta(baseId, pluginDataDir);
        if (!meta) {
          throw new Error(`Base bundle not found for append_to_bundle_id="${baseId}"`);
        }

        // F07 + H02: Verify explicitly provided workspace_root matches parent bundle's canonical root
        if (hasExplicitWorkspace && meta.workspace_root) {
          if (!sameWorkspaceRoot(params.workspace_root, meta.workspace_root)) {
            throw new Error(`Bundle ${baseId} does not belong to workspace "${params.workspace_root}"`);
          }
        }

        const effectiveHardCap = resolveEffectiveHardCapTokens(params.hard_cap_tokens, meta.hard_cap_tokens);
        const effectiveSoftWarn = Math.min(
          Number(params.soft_warn_tokens) > 0
            ? Math.floor(Number(params.soft_warn_tokens))
            : (Number(meta.soft_warn_tokens) > 0 ? Math.floor(Number(meta.soft_warn_tokens)) : DEFAULT_SOFT_WARN_TOKENS),
          effectiveHardCap,
        );

        const baseWorkspace = meta.workspace_root
          ? resolveCanonicalWorkspaceRoot(meta.workspace_root)
          : canonicalWorkspaceRoot;
        const ig = loadWorkspaceIgnore(baseWorkspace, exclude);
        const explicitDeltaTier =
          params.delta_tier === 'editable' || params.delta_tier === 'skeleton'
            ? params.delta_tier
            : null;
        const requestedItems = [
          ...(Array.isArray(params.need_files)
            ? params.need_files.map((rawSpec) => ({
                rawSpec,
                parseQualifier: true,
                tier: explicitDeltaTier || 'editable',
              }))
            : []),
          ...(Array.isArray(params.targets)
            ? params.targets.map((rawSpec) => ({
                rawSpec,
                parseQualifier: false,
                tier: explicitDeltaTier || 'editable',
              }))
            : []),
          ...(Array.isArray(params.skeletons)
            ? params.skeletons.map((rawSpec) => ({
                rawSpec,
                parseQualifier: false,
                tier: explicitDeltaTier || 'skeleton',
              }))
            : []),
        ];
        const editFormat = params.format && params.format !== 'auto' ? params.format : meta.edit_format;

        const deltaXmlParts = [];
        const addedFiles = [];
        const deltaFileHashes = {};
        const slicesMap = normalizeSlicesMap(baseWorkspace, params.slices);
        let largestAdded = null;

        for (const item of requestedItems) {
          const spec = item.parseQualifier
            ? parseNeedSpec(item.rawSpec)
            : { filePath: String(item.rawSpec ?? ''), lineRange: null, symbol: null };
          const itemTier = item.tier;
          const readRes = readSafeSourceFile(baseWorkspace, spec.filePath, ig);
          if (!readRes.ok) {
            warnings.push(readRes.warning);
            continue;
          }
          if (readRes.redacted) {
            warnings.push(`Redacted secrets in ${readRes.rel} (lines: ${readRes.redactedLines.join(',')})`);
          }
          deltaFileHashes[readRes.rel] = readRes.sha256;

          let ranges = slicesMap.get(readRes.rel) || null;
          if (!ranges && spec.lineRange) {
            ranges = [spec.lineRange];
          } else if (!ranges && spec.symbol) {
            const symRange = await findSymbolLineRange(readRes.safeText, readRes.rel, spec.symbol);
            if (symRange) ranges = [symRange];
            else warnings.push(`Symbol "${spec.symbol}" not found in ${readRes.rel}; included full file.`);
          }

          let bodyContent = readRes.safeText;
          let rangeAttr = '';
          let foldedAttr = '';
          if (ranges && ranges.length > 0) {
            const sliced = sliceTextByRanges(readRes.safeText, ranges);
            if (sliced.length === 0) {
              throw new Error(
                `Requested slice range(s) [${formatRequestedRanges(ranges)}] for "${readRes.rel}" are out of bounds (file has ${readRes.lineCount} line(s)).`,
              );
            }
            bodyContent = sliced
              .map((seg) =>
                itemTier === 'editable' && editFormat === 'selective_hashline'
                  ? encodeSelectiveHashlineLines(seg.lines, seg.startLine)
                  : seg.text,
              )
              .join('\n// ... [slice gap] ...\n');
            rangeAttr = ` ranges="${sliced.map((s) => `${s.startLine}-${s.endLine}`).join(',')}"`;
          } else if (itemTier === 'skeleton') {
            const folded = await foldToSkeleton(readRes.safeText, readRes.rel);
            bodyContent = folded.text;
            foldedAttr = ` folded_bodies="${folded.foldedCount}"`;
          } else if (editFormat === 'selective_hashline') {
            bodyContent = encodeSelectiveHashline(readRes.safeText, 1);
          }

          const bodyTokens = estimateTokens(bodyContent);
          if (!largestAdded || bodyTokens > largestAdded.tokens) {
            largestAdded = { rel: readRes.rel, lineCount: readRes.lineCount, tokens: bodyTokens };
          }

          const formatAttr = itemTier === 'editable' ? ` format="${xmlAttrEscape(editFormat)}"` : '';
          const redactedAttr = readRes.redacted ? ` redacted_lines="${readRes.redactedLines.join(',')}"` : '';
          deltaXmlParts.push(
            `  <file path="${xmlAttrEscape(readRes.rel)}" tier="${itemTier}" sha256="${readRes.sha256}" total_lines="${readRes.lineCount}"${formatAttr}${foldedAttr}${rangeAttr}${redactedAttr}>${wrapCdataSafe(bodyContent)}</file>`,
          );
          addedFiles.push(readRes.rel);
        }

        const bundlesDir = getBundlesDir(pluginDataDir);
        const existingDeltas = Array.isArray(meta.deltas) ? meta.deltas : [];
        let nextSeq = existingDeltas.length + 1;
        while (fs.existsSync(path.join(bundlesDir, `${baseId}-delta-${nextSeq}.xml`))) {
          nextSeq++;
        }

        const deltaId = `${baseId}-delta-${nextSeq}`;
        const deltaPath = path.join(bundlesDir, `${deltaId}.xml`);
        const deltaXml =
          `<oneshot_delta parent_bundle_id="${xmlAttrEscape(baseId)}" delta_id="${xmlAttrEscape(deltaId)}" edit_format="${xmlAttrEscape(editFormat)}">\n` +
          deltaXmlParts.join('\n') +
          `\n</oneshot_delta>\n`;

        const deltaTokens = estimateTokens(deltaXml);
        const baseTokens = Number(meta.token_count) || 0;
        const sumExistingDeltas = existingDeltas.reduce((acc, d) => acc + (Number(d?.token_count) || 0), 0);
        const currentCumulativeTokens = Math.max(
          Number(meta.total_token_count) || 0,
          baseTokens + sumExistingDeltas,
        );
        const nextCumulativeTokens = currentCumulativeTokens + deltaTokens;

        if (nextCumulativeTokens > effectiveHardCap) {
          const remainingBudget = Math.max(0, effectiveHardCap - currentCumulativeTokens);
          const suggestion = largestAdded
            ? `Request a narrower line slice or symbol (e.g. need_files: ["${largestAdded.rel}:1-${Math.max(1, Math.floor(largestAdded.lineCount * Math.min(0.8, (Math.max(1, remainingBudget) * 0.75) / Math.max(1, deltaTokens))))}"]) or start a fresh bundle.`
            : 'Request smaller line slices or start a fresh bundle.';
          throw new Error(
            `Cumulative bundle size with delta exceeds hard token cap (${nextCumulativeTokens} > ${effectiveHardCap} tokens; existing=${currentCumulativeTokens}, delta=${deltaTokens}). Refusing to publish oversized delta. ${suggestion}`,
          );
        }

        if (nextCumulativeTokens > effectiveSoftWarn) {
          warnings.push(
            `Cumulative bundle size (~${nextCumulativeTokens} tokens) exceeds soft warning (${effectiveSoftWarn}); consider narrower slices.`,
          );
        }

        // B15 + F02/F03: Resolve legacy/modern baselines safely without promoting uncertain legacy paths
        const { trustedBaselines, uncertainPaths } = resolveBundleHashState(meta);
        const workspaceHashes = {
          ...(meta.workspace_file_hashes || meta.file_hashes || trustedBaselines),
        };
        for (const [rel, sha] of Object.entries(deltaFileHashes)) {
          if (!(rel in trustedBaselines) && !uncertainPaths.has(rel)) {
            trustedBaselines[rel] = sha;
          }
          workspaceHashes[rel] = sha;
        }

        assertValidXml10Text(deltaXml, `delta ${deltaId}`);
        atomicWriteBuffer(deltaPath, deltaXml, { exclusive: true });
        try {
          meta.schema_version = 2;
          meta.baseline_file_hashes = trustedBaselines;
          meta.file_hashes = { ...trustedBaselines };
          meta.workspace_file_hashes = workspaceHashes;
          if (uncertainPaths.size > 0) {
            meta.uncertain_baseline_paths = [...uncertainPaths];
          } else {
            delete meta.uncertain_baseline_paths;
          }
          meta.deltas = [
            ...existingDeltas,
            {
              delta_id: deltaId,
              path: deltaPath,
              files: addedFiles,
              file_hashes: deltaFileHashes,
              token_count: deltaTokens,
              created_at: new Date().toISOString(),
            },
          ];
          meta.total_token_count = nextCumulativeTokens;
          atomicWriteJson(path.join(bundlesDir, `${baseId}.meta.json`), meta);
        } catch (metaErr) {
          try { fs.unlinkSync(deltaPath); } catch {}
          throw metaErr;
        }

        return {
          mode: 'append_delta',
          bundle_id: baseId,
          delta_id: deltaId,
          bundle_path: deltaPath,
          parent_bundle_immutable: true,
          edit_format: editFormat,
          added_files: addedFiles,
          token_count: deltaTokens,
          cumulative_token_count: nextCumulativeTokens,
          file_hashes: deltaFileHashes,
          warnings,
        };
      },
      { pluginDataDir },
    );
  }

  // ---------------------------------------------------------------------------
  // MODE 2: PACK (Tier 1 targets + Tier 2 skeletons + Tier 3 PageRank Repo Map)
  // ---------------------------------------------------------------------------
  const ig = loadWorkspaceIgnore(workspaceRoot, exclude);
  const slicesMap = normalizeSlicesMap(workspaceRoot, params.slices);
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
    if (readRes.redacted) {
      warnings.push(`Redacted secrets in ${readRes.rel} (lines: ${readRes.redactedLines.join(',')})`);
    }
    targetFiles.push(readRes);
  }

  const includeRepoMap = shouldIncludeRepoMap(params);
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

  const explicitSkeletonSet = new Set();
  for (const r of rawSkeletons) {
    try {
      explicitSkeletonSet.add(toPosixRel(workspaceRoot, resolveInsideWorkspace(workspaceRoot, r)));
    } catch {}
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
    if (readRes.redacted) {
      warnings.push(`Redacted secrets in ${readRes.rel} (lines: ${readRes.redactedLines.join(',')})`);
    }
    skeletonFiles.push(readRes);
  }

  const totalTargetLines = targetFiles.reduce(
    (acc, f) => acc + countEffectiveLines(f, slicesMap.get(f.rel) || null),
    0,
  );
  let editFormat = params.format || 'auto';
  if (editFormat === 'auto') {
    editFormat = totalTargetLines > HASHLINE_MAX_TARGET_LINES ? 'search_replace' : 'selective_hashline';
  }
  if (editFormat !== 'selective_hashline' && editFormat !== 'search_replace') {
    editFormat = 'selective_hashline';
  }

  // Render Tier 1 editable entries (F06: encode sliced logical lines directly so trailing blank lines keep anchors)
  const renderedTargets = [];
  let rollingTokens = 0;
  for (const f of targetFiles) {
    const ranges = slicesMap.get(f.rel) || null;
    let body;
    let rangeAttr = '';
    if (ranges && ranges.length > 0) {
      const sliced = sliceTextByRanges(f.safeText, ranges);
      if (sliced.length === 0) {
        throw new Error(
          `Requested slice range(s) [${formatRequestedRanges(ranges)}] for "${f.rel}" are out of bounds (file has ${f.lineCount} line(s)).`,
        );
      }
      body = sliced
        .map((seg) =>
          editFormat === 'selective_hashline'
            ? encodeSelectiveHashlineLines(seg.lines, seg.startLine)
            : seg.text,
        )
        .join('\n// ... [slice gap] ...\n');
      rangeAttr = ` ranges="${sliced.map((s) => `${s.startLine}-${s.endLine}`).join(',')}"`;
    } else {
      body = editFormat === 'selective_hashline' ? encodeSelectiveHashline(f.safeText, 1) : f.safeText;
    }
    const tokens = estimateTokens(body);
    rollingTokens += tokens;
    renderedTargets.push({
      file: f,
      tier: 'editable',
      foldedCount: 0,
      rangeAttr,
      body,
      tokens,
    });
  }

  // Render Tier 2 skeleton entries (NO Hashline anchors to avoid read-only anchor tax!)
  const renderedSkeletons = [];
  for (const f of skeletonFiles) {
    const ranges = slicesMap.get(f.rel) || null;
    let body;
    let foldedCount = 0;
    let rangeAttr = '';
    if (ranges && ranges.length > 0) {
      const sliced = sliceTextByRanges(f.safeText, ranges);
      if (sliced.length === 0) {
        throw new Error(
          `Requested slice range(s) [${formatRequestedRanges(ranges)}] for "${f.rel}" are out of bounds (file has ${f.lineCount} line(s)).`,
        );
      }
      body = sliced.map((seg) => seg.text).join('\n// ... [slice gap] ...\n');
      rangeAttr = ` ranges="${sliced.map((s) => `${s.startLine}-${s.endLine}`).join(',')}"`;
    } else {
      const folded = await foldToSkeleton(f.safeText, f.rel);
      body = folded.text;
      foldedCount = folded.foldedCount;
    }
    const tokens = estimateTokens(body);
    rollingTokens += tokens;
    renderedSkeletons.push({
      file: f,
      tier: 'skeleton',
      foldedCount,
      rangeAttr,
      body,
      tokens,
      rank: graph?.ranks.get(f.rel) || 0,
      explicit: explicitSkeletonSet.has(f.rel),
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
    rollingTokens += repoMapTokens;
  }

  // Rolling Token Budget Trimming (Budget -> Soft Warn -> Hard Cap)
  if (rollingTokens > tokenBudget && renderedSkeletons.length > 0) {
    renderedSkeletons.sort((a, b) => Number(b.explicit) - Number(a.explicit) || b.rank - a.rank);
    while (rollingTokens > tokenBudget && renderedSkeletons.length > 0) {
      const last = renderedSkeletons[renderedSkeletons.length - 1];
      if (last.explicit && rollingTokens <= softWarnTokens) break;
      const dropped = renderedSkeletons.pop();
      rollingTokens -= dropped.tokens;
      warnings.push(`Budget auto-trimmed Tier 2 skeleton: ${dropped.file.rel} (${dropped.tokens} tokens)`);
    }
  }

  if (rollingTokens > softWarnTokens && repoMapTokens > 400) {
    const lines = repoMapText.split('\n').slice(0, 20);
    const nextRepoMap = lines.join('\n');
    const nextRepoTokens = estimateTokens(nextRepoMap);
    rollingTokens -= repoMapTokens - nextRepoTokens;
    repoMapText = nextRepoMap;
    repoMapTokens = nextRepoTokens;
    warnings.push('Budget auto-trimmed Tier 3 repo map to stay below soft warning threshold.');
  }

  if (rollingTokens > hardCapTokens && renderedTargets.length > 1) {
    for (let i = renderedTargets.length - 1; i >= 1 && rollingTokens > hardCapTokens; i--) {
      const item = renderedTargets[i];
      if (item.tier === 'skeleton' || item.rangeAttr) continue;
      const folded = await foldToSkeleton(item.file.safeText, item.file.rel);
      const foldedTokens = estimateTokens(folded.text);
      if (foldedTokens < item.tokens) {
        rollingTokens -= item.tokens - foldedTokens;
        item.tier = 'skeleton';
        item.foldedCount = folded.foldedCount;
        item.body = folded.text;
        item.tokens = foldedTokens;
        warnings.push(
          `Hard cap (${hardCapTokens} tokens) auto-demoted ${item.file.rel} to Tier 2 skeleton; use <need_files> if full source is required.`,
        );
      }
    }
  }

  // Assemble COMPLETE XML in memory and validate final token count BEFORE touching disk (R19)
  const bundleId = makeBundleId();
  let xml = buildBundleXml({
    bundleId,
    workspaceRoot,
    editFormat,
    tokenBudget,
    repoMapText,
    renderedTargets,
    renderedSkeletons,
  });
  let actualTokenCount = estimateTokens(xml);

  if (actualTokenCount > hardCapTokens) {
    while (actualTokenCount > hardCapTokens && renderedSkeletons.length > 0) {
      const dropped = renderedSkeletons.pop();
      rollingTokens -= dropped.tokens;
      warnings.push(`Hard cap auto-trimmed Tier 2 skeleton: ${dropped.file.rel} (${dropped.tokens} tokens)`);
      xml = buildBundleXml({
        bundleId,
        workspaceRoot,
        editFormat,
        tokenBudget,
        repoMapText,
        renderedTargets,
        renderedSkeletons,
      });
      actualTokenCount = estimateTokens(xml);
    }
    if (actualTokenCount > hardCapTokens && repoMapText) {
      rollingTokens -= repoMapTokens;
      repoMapText = '';
      repoMapTokens = 0;
      warnings.push('Hard cap auto-trimmed Tier 3 repo map.');
      xml = buildBundleXml({
        bundleId,
        workspaceRoot,
        editFormat,
        tokenBudget,
        repoMapText,
        renderedTargets,
        renderedSkeletons,
      });
      actualTokenCount = estimateTokens(xml);
    }
    if (actualTokenCount > hardCapTokens && renderedTargets.length > 1) {
      for (let i = renderedTargets.length - 1; i >= 1 && actualTokenCount > hardCapTokens; i--) {
        const item = renderedTargets[i];
        if (item.tier === 'skeleton' || item.rangeAttr) continue;
        const folded = await foldToSkeleton(item.file.safeText, item.file.rel);
        const foldedTokens = estimateTokens(folded.text);
        if (foldedTokens < item.tokens) {
          rollingTokens -= item.tokens - foldedTokens;
          item.tier = 'skeleton';
          item.foldedCount = folded.foldedCount;
          item.body = folded.text;
          item.tokens = foldedTokens;
          warnings.push(
            `Hard cap (${hardCapTokens} tokens) auto-demoted ${item.file.rel} to Tier 2 skeleton; use <need_files> if full source is required.`,
          );
          xml = buildBundleXml({
            bundleId,
            workspaceRoot,
            editFormat,
            tokenBudget,
            repoMapText,
            renderedTargets,
            renderedSkeletons,
          });
          actualTokenCount = estimateTokens(xml);
        }
      }
    }
  }

  if (actualTokenCount > hardCapTokens) {
    const largest = [...renderedTargets].sort((a, b) => b.tokens - a.tokens)[0];
    const suggestion = buildSliceSuggestion(
      largest?.file?.rel,
      largest?.file?.lineCount,
      actualTokenCount,
      hardCapTokens,
    );
    throw new Error(
      `Bundle exceeds hard token cap (${actualTokenCount} > ${hardCapTokens} tokens). Refusing to publish oversized bundle. ${suggestion}`,
    );
  }

  if (actualTokenCount > softWarnTokens) {
    warnings.push(
      `Bundle size (~${actualTokenCount} tokens) exceeds soft warning (${softWarnTokens}); consider passing line slices to prevent context rot.`,
    );
  }

  const fileHashes = {};
  for (const item of renderedTargets) fileHashes[item.file.rel] = item.file.sha256;
  for (const item of renderedSkeletons) fileHashes[item.file.rel] = item.file.sha256;

  const targetPaths = renderedTargets.filter((x) => x.tier === 'editable').map((x) => x.file.rel);
  const skeletonPaths = [
    ...renderedTargets.filter((x) => x.tier === 'skeleton').map((x) => x.file.rel),
    ...renderedSkeletons.map((x) => x.file.rel),
  ];

  const bundlesDir = getBundlesDir(pluginDataDir);
  const bundlePath = path.join(bundlesDir, `${bundleId}.xml`);
  const metaPath = path.join(bundlesDir, `${bundleId}.meta.json`);

  const meta = {
    schema_version: 2,
    bundle_id: bundleId,
    bundle_path: bundlePath,
    workspace_root: workspaceRoot,
    created_at: new Date().toISOString(),
    edit_format: editFormat,
    token_budget: tokenBudget,
    soft_warn_tokens: softWarnTokens,
    hard_cap_tokens: hardCapTokens,
    token_count: actualTokenCount,
    total_token_count: actualTokenCount,
    target_files: targetPaths,
    skeleton_files: skeletonPaths,
    baseline_file_hashes: { ...fileHashes },
    file_hashes: { ...fileHashes },
    workspace_file_hashes: { ...fileHashes },
    deltas: [],
    warnings,
  };

  assertValidXml10Text(xml, `bundle ${bundleId}`);
  atomicWriteBuffer(bundlePath, xml, { exclusive: true });
  try {
    atomicWriteJson(metaPath, meta);
  } catch (metaErr) {
    try { fs.unlinkSync(bundlePath); } catch {}
    throw metaErr;
  }

  pruneOldEntries(bundlesDir, { maxCount: 60, maxAgeMs: 14 * 86400_000, groupKey: bundleGroupKey });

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
