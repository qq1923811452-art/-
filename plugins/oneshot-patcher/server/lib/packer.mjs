import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import {readFile as readBoundFile} from './bound-file.mjs';
import {
  assertNotSymlinkTarget,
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
  sha256Text,
  toPosixRel,
  validateBundleId,
} from './paths.mjs';
import { makeBundleLockKey, withLocks } from './locks.mjs';
import { containsRedactedPlaceholder, isBlockedSecretFile, redactSecrets } from './secrets.mjs';
import {
  GRAPH_PATH_LIMIT, declarationMatches, discoverPools, escapeRegexLiteral,
  listWorkspaceFiles, searchFilesMatchingAny, searchFilesWithMatches,
} from './ripgrep.mjs';
import { encodeSelectiveHashline, encodeSelectiveHashlineLines } from './hashline.mjs';
import { coverageSummary } from './visible-grants.mjs';
import {
  analyzeFileAst,
  sliceNavigation,
  buildDependencyGraphAndRepoMap,
  detectLanguage,
  contractExports,
  contractScope,
  kotlinContractIndex,
  sourceContractIndex,
  extractTestContracts,
  exactSymbolMatches,
  findSymbolLineRange,
  foldToSkeleton,
} from './treesitter.mjs';

const DEFAULT_TOKEN_BUDGET = Number(process.env.DEFAULT_TOKEN_BUDGET || 35000);
const DEFAULT_SOFT_WARN_TOKENS = Number(process.env.SOFT_WARN_TOKENS || 50000);
const DEFAULT_SERVER_HARD_CAP_TOKENS = 85000;
const HASHLINE_MAX_TARGET_LINES = Number(process.env.HASHLINE_MAX_TARGET_LINES || 2000);
const DEFAULT_MAX_SOURCE_FILE_BYTES = 4 * 1024 * 1024; // 4 MB safety guard against huge generated files
const INTEGRITY_VERSION = 1;
const SHA256_HEX_RE = /^[0-9a-f]{64}$/;
const RESUME_ALLOWED_PARAMS = new Set(['mode', 'bundle_id', 'workspace_root', 'plugin_data_dir']);
const REPAIR = Symbol('local repair');
const BOUNDED_RESUME = Symbol('bounded local resume');

// Bound the first read under the bundle lock, not just the adapter's subsequent pin check.
export function resumeRawBundle(params) {
  return packContext({...params, mode:'resume', [BOUNDED_RESUME]:true});
}
const SUPPORTED_EDIT_FORMATS = new Set(['selective_hashline', 'search_replace']);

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

function resolveMaxSourceFileBytes(requested) {
  const envBytes = Number(process.env.ONESHOT_MAX_FILE_BYTES);
  const limit = Number.isFinite(envBytes) && envBytes > 0 ? Math.floor(envBytes) : DEFAULT_MAX_SOURCE_FILE_BYTES;
  if (requested === undefined) return limit;
  if (!Number.isSafeInteger(requested) || requested <= 0) throw new Error('max_file_bytes must be a positive integer');
  return Math.min(limit, requested);
}

function shouldIncludeRepoMap(params) {
  if (params.skip_repo_map === true) return false;
  if (params.include_repo_map === false) return false;
  return true;
}

// Task words are hints about read-only evidence, never paths, symbols or tool arguments.
const BUG_TASK = /修复|修正|排查|故障|回归|崩溃|闪退|报错|异常|缺陷|错误|失败|测试|\b(?:bugs?|bugfix|fix(?:es|ing)?|debug|regressions?|crash(?:es)?|errors?|fail(?:s|ed|ing|ures?)?|tests?)\b/i;
const CROSS_TASK = /跨文件|跨模块|多文件|联动|调用[方链点者]|生产[与和/及]消费|依赖|影响范围|业务流程|重构|\b(?:cross[- ]?(?:file|module)|multi[- ]?file|callers?|call (?:chain|sites?)|consumers?|dependencies|refactor(?:ing)?|workflow|integration)\b/i;

function autoOptions(params, mode, entries, slices) {
  const { task } = params;
  if (params.strategy !== 'auto' || !['pack', 'discover'].includes(mode) || params.append_to_bundle_id !== undefined) {
    throw new Error('strategy:auto is only supported for editor discover and pack');
  }
  if (task !== undefined && (mode !== 'pack' || typeof task !== 'string' || !task.trim() ||
      task.length > 240 || !task.isWellFormed() || /[\p{Cc}\u2028\u2029]/u.test(task))) {
    throw new Error('task requires strategy:auto in pack mode and a short single line');
  }
  for (const key of ['include_repo_map', 'skip_repo_map', 'auto_deps']) {
    if (params[key] !== undefined && typeof params[key] !== 'boolean') throw new Error(`Invalid ${key}`);
  }
  const options = { ...params };
  if (params.include_repo_map === undefined && params.skip_repo_map === undefined) options.skip_repo_map = true;
  if (mode === 'discover') return { options };
  if (!entries.size) throw new Error('Auto pack needs explicit editable targets');
  const bug = params.test_hint !== undefined || BUG_TASK.test(task ?? '');
  const cross = entries.size > 1 || params.mentioned_refs !== undefined || CROSS_TASK.test(task ?? '');
  const scoped = slices.size > 0 || [...entries.values()].some(e => e.symbols.size);
  if (params.auto_deps === undefined) options.auto_deps = cross;
  if (params.include_contracts === undefined) options.include_contracts = cross;
  if (params.include_test_contracts === undefined) options.include_test_contracts = bug;
  if (params.include_navigation === undefined) options.include_navigation = scoped;
  return { options, profile: bug ? (cross ? 'cross_bug' : 'bug') : (cross ? 'cross' : 'local') };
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

// An omitted map asks for the normal target scope. An explicit map is a
// constraint: dropping even one bad key can silently publish an entire file.
function normalizeSlicesMap(workspaceRoot, rawSlices, auto = false) {
  const map = new Map();
  if (rawSlices === undefined) return map;
  if (!rawSlices || typeof rawSlices !== 'object' || Array.isArray(rawSlices) ||
      ![null, Object.prototype].includes(Object.getPrototypeOf(rawSlices)) || !Object.keys(rawSlices).length) {
    throw new Error('slices must be a nonempty map keyed by full project-relative paths. Supply original line pairs or use path:symbol.');
  }
  for (const key of Reflect.ownKeys(rawSlices)) {
    const field = Object.getOwnPropertyDescriptor(rawSlices, key);
    if (typeof key !== 'string' || !field.enumerable || !key || !key.isWellFormed() ||
        ['__proto__', 'constructor', 'prototype'].includes(key) || /\p{Cc}/u.test(key)) {
      throw new Error('Invalid slices key; use the full project-relative file path.');
    }
    let rel;
    try {
      rel = toPosixRel(workspaceRoot, resolveInsideWorkspace(workspaceRoot, key));
    } catch {
      throw new Error('Invalid slices path; use a file inside the active workspace.');
    }
    if (!rel || ['__proto__', 'constructor', 'prototype'].includes(rel) || map.has(rel)) {
      throw new Error('Use one valid full project-relative slices key per file.');
    }
    const ranges = field.value;
    if (!Array.isArray(ranges) || !ranges.length || (auto && ranges.length > 128)) {
      throw new Error('slices requires a nonempty list of line pairs per path (auto: at most 128).');
    }
    const pairs = [];
    for (const pair of ranges) {
      // The manual editor historically clips a zero start to the first line.
      if (!Array.isArray(pair) || pair.length !== 2 || !Number.isSafeInteger(pair[0]) ||
          !Number.isSafeInteger(pair[1]) || pair[0] < (auto ? 1 : 0) || pair[1] < 1 || pair[0] > pair[1]) {
        throw new Error('Invalid slices; use [start, end] pairs of 1-based inclusive original line numbers.');
      }
      pairs.push([pair[0], pair[1]]);
    }
    if (auto) {
      const ordered = [...pairs].sort((a,b) => a[0] - b[0]);
      if (ordered.some(([lo], i) => i && lo <= ordered[i-1][1])) throw new Error('Overlapping auto slices');
    }
    map.set(rel, pairs);
  }
  return map;
}

function checkSliceBounds(file, ranges, strict, warnings) {
  if (!ranges) return;
  let clipped = false;
  for (const [start, end] of ranges) {
    if (!file.lineCount || start > file.lineCount || (strict && (start < 1 || end > file.lineCount))) {
      throw new Error(`slices out of bounds for ${file.rel} (${file.lineCount} lines); confirm the original lines.`);
    }
    if (start < 1 || end > file.lineCount) clipped = true;
  }
  if (clipped) warnings.push(`Clipped slices at the file boundary for ${file.rel} (${file.lineCount} lines); check the actual XML ranges.`);
}

// Bound the read to the checked snapshot without imposing Raw's single-link rule on editor files.
function readEditableSource(abs, st) {
  const same = s => s.isFile() && s.dev === st.dev && s.ino === st.ino &&
    s.size === st.size && s.mtimeNs === st.mtimeNs && s.ctimeNs === st.ctimeNs;
  const fd = fs.openSync(abs, fs.constants.O_RDONLY | fs.constants.O_NOFOLLOW | fs.constants.O_NONBLOCK);
  try {
    if (!same(fs.fstatSync(fd, { bigint: true }))) return null;
    const size = Number(st.size);
    const buf = Buffer.alloc(size + 1); // Probe EOF even when the reported size is zero.
    let offset = 0;
    while (offset < buf.length) {
      const n = fs.readSync(fd, buf, offset, buf.length - offset, null);
      if (!n) break;
      offset += n;
    }
    if (offset !== size || !same(fs.fstatSync(fd, { bigint: true }))) return null;
    return same(fs.lstatSync(abs, { bigint: true })) ? buf.subarray(0, size) : null;
  } finally {
    fs.closeSync(fd);
  }
}

function readSafeSourceFile(
  workspaceRoot, rawPath, ig, { reference = false, rejectSymlinks = reference, maxBytes = resolveMaxSourceFileBytes() } = {},
) {
  const abs = resolveInsideWorkspace(workspaceRoot, rawPath);
  const rel = toPosixRel(workspaceRoot, abs);
  if (rejectSymlinks) {
    try { assertNotSymlinkTarget(workspaceRoot, abs); }
    catch { return { ok: false, rel, warning: `Skipped symlink or unsafe target: ${rel}` }; }
  }
  let st;
  try {
    st = rejectSymlinks ? fs.lstatSync(abs, { bigint: true }) : fs.statSync(abs);
  } catch {
    return { ok: false, rel, warning: `File not found: ${rel}` };
  }
  // A second name for a reference could reintroduce its hidden lines via the graph.
  if (!st.isFile() || (reference && st.nlink !== 1n)) {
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
  if (st.size > maxBytes) {
    return {
      ok: false,
      code: 'OVERSIZED',
      rel,
      warning: `Skipped oversized file (${st.size} bytes > ${maxBytes} byte limit): ${rel}`,
    };
  }
  let buf;
  try {
    buf = rejectSymlinks ? readEditableSource(abs, st) : fs.readFileSync(abs);
  } catch (err) {
    if (!rejectSymlinks || !['ENOENT', 'ENOTDIR', 'ELOOP', 'EMLINK'].includes(err.code)) throw err;
  }
  if (!buf) return { ok: false, rel, warning: `Skipped changed file or symlink: ${rel}` };
  if (isLikelyBinaryBuffer(buf)) {
    return { ok: false, rel, warning: `Skipped binary content: ${rel}` };
  }
  const sha256 = sha256Buffer(buf);
  const rawDecoded = reference
    ? new TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(buf)
    : buf.toString('utf8');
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

function countSlicedLines(sliced) {
  let total = 0;
  for (const seg of sliced) {
    total += seg.lines.length;
  }
  return total;
}

function mergeLineRanges(ranges) {
  if (!Array.isArray(ranges) || ranges.length === 0) return [];
  const sorted = [...ranges].sort((a, b) => a[0] - b[0] || a[1] - b[1]);
  const merged = [[sorted[0][0], sorted[0][1]]];
  for (let i = 1; i < sorted.length; i++) {
    const [s, e] = sorted[i];
    const last = merged[merged.length - 1];
    if (s <= last[1] + 1) {
      last[1] = Math.max(last[1], e);
    } else {
      merged.push([s, e]);
    }
  }
  return merged;
}

const MAX_REFERENCE_TOKENS = 5000;
const DEVICE_NAME = /^(?:con|prn|aux|nul|conin\$|conout\$|(?:com|lpt)[1-9\u00b9\u00b2\u00b3]) *(?:\.|$)/i;
const pathKey = rel => process.platform === 'win32' ? rel.toLowerCase() : rel;

function rejectReference(reason) {
  throw Object.assign(new Error(`reference_slices: ${reason}`), { code: `REF_${reason}` });
}

function validReferencePath(rel) {
  return rel.length <= 512 && rel.isWellFormed() && !/[:\\*?"<>|\p{Cc}]/u.test(rel) &&
    rel !== 'constructor' && rel !== 'prototype' &&
    rel.split('/').every(p => p && !p.startsWith('.') && !/[. ]$/.test(p) && p !== '__proto__' && !DEVICE_NAME.test(p));
}

// Validate the complete request before opening any reference. Never reuse editable slices.
function parseReferences(input) {
  if (!input || typeof input !== 'object' || Array.isArray(input) ||
      ![null, Object.prototype].includes(Object.getPrototypeOf(input))) rejectReference('INVALID');
  const paths = Object.keys(input);
  if (Reflect.ownKeys(input).length !== paths.length) rejectReference('INVALID');
  if (!paths.length || paths.length > 32) rejectReference('LIMIT');
  const specs = new Map();
  let requested = 0;
  for (const rel of paths.sort()) {
    if (!validReferencePath(rel)) rejectReference('PATH');
    const key = pathKey(rel);
    if (specs.has(key)) rejectReference('CONFLICT');
    const raw = Object.getOwnPropertyDescriptor(input, rel).value;
    if (!Array.isArray(raw) || !raw.length || requested + raw.length > 128) rejectReference('LIMIT');
    requested += raw.length;
    const pairs = [];
    for (const pair of raw) {
      if (!Array.isArray(pair) || pair.length !== 2) rejectReference('RANGE');
      const [a, b] = pair;
      if (!Number.isSafeInteger(a) || !Number.isSafeInteger(b) || a < 1 || a > b) rejectReference('RANGE');
      pairs.push([a, b]);
    }
    specs.set(key, { rel, ranges: mergeLineRanges(pairs) });
  }
  return specs;
}

function readReference(root, rel, ig, maxBytes) {
  let source;
  try {
    source = readSafeSourceFile(root, rel, ig, { reference: true, maxBytes });
  } catch {
    rejectReference('UNSAFE');
  }
  if (source.code === 'OVERSIZED') rejectReference('OVERSIZED');
  if (!source.ok || source.rel !== rel || /\r(?!\n)/.test(source.safeText)) rejectReference('UNSAFE');
  const lines = splitLogicalLines(source.safeText);
  if (lines.length !== source.lineCount) rejectReference('UNSAFE');
  if (source.redacted && !source.redactedLines.length) rejectReference('REDACTED');
  const file = { rel, sha256: source.sha256, lineCount: source.lineCount };
  return { file, lines, redacted: new Set(source.redactedLines), safeText: source.safeText };
}

function referenceItem({ file, lines }, ranges) {
  const body = ranges.map(([a, b]) => lines.slice(a - 1, b).join('\n')).join('\n// ... [slice gap] ...\n');
  return { file, body, rangeAttr: ` ranges="${formatRequestedRanges(ranges)}"` };
}

function touchesRedaction(source, ranges) {
  if (!source.redacted.size) return false;
  for (const [a, b] of ranges) {
    for (let i = a; i <= b; i++) if (source.redacted.has(i)) return true;
  }
  return false;
}

function prepareReferences(root, specs, targets, skeletons, ig, maxBytes) {
  const conflicts = abs => specs.has(pathKey(toPosixRel(root, abs)));
  function reserve(abs) {
    if (conflicts(abs) || (fs.existsSync(abs) && conflicts(fs.realpathSync(abs)))) rejectReference('CONFLICT');
  }
  for (const abs of targets.keys()) reserve(abs);
  for (const name of skeletons) reserve(resolveInsideWorkspace(root, name));

  const items = [];
  const stats = { files: specs.size, ranges: 0, tokens: 0, outside_redacted_files: 0 };
  for (const { rel, ranges } of specs.values()) {
    const source = readReference(root, rel, ig, maxBytes);
    if (ranges.at(-1)[1] > source.file.lineCount) rejectReference('RANGE');
    if (touchesRedaction(source, ranges)) rejectReference('REDACTED');
    if (source.redacted.size) stats.outside_redacted_files++;
    const item = referenceItem(source, ranges);
    if (estimateTokens(item.body) > MAX_REFERENCE_TOKENS) rejectReference('TOKEN_LIMIT');
    items.push(item);
    stats.ranges += ranges.length;
  }
  return { items, excluded: specs, stats };
}

const JS_EXT = /\.(?:[cm]?[jt]s|[jt]sx)$/i;
const KT_EXT = /\.kt$/i;
const kotlinTest = rel => KT_EXT.test(rel) && (/(?:^|\/)(?:tests?|androidTest|__tests__|specs?)\//i.test(rel) ||
  /(?:Tests?|Spec)$/.test(rel.slice(0,-3)) || /\.(?:test|spec)\./i.test(path.posix.basename(rel)));
const isTestPath = rel => JS_EXT.test(rel) &&
  (/\.(?:test|spec)\./i.test(path.posix.basename(rel)) || /(?:^|\/)(?:tests?|__tests__|specs?)\//i.test(rel));
const byPath = (a, b) => a < b ? -1 : a > b ? 1 : 0;

async function contractFocus(targets, symbolFiles, entries) {
  const modules = new Map();
  for (const { file, editableRanges, tier } of targets) {
    if (tier !== 'editable' || !JS_EXT.test(file.rel)) continue;
    const visible = editableRanges ? sliceTextByRanges(file.safeText, editableRanges).map(s => s.text).join('\n') : file.safeText;
    const words = new Set(visible.match(/[A-Za-z_$][\w$]{4,}/g));
    const symbols = symbolFiles.has(file.rel) ? entries.get(file.abs)?.symbols : null;
    const wrappers = new Set();
    let names = null;
    if (editableRanges) {
      names = await contractExports(file.safeText, file.rel, editableRanges, symbols, wrappers).catch(() => {
        wrappers.clear();
        return new Set(symbols);
      });
    }
    modules.set(pathKey(file.rel), { names, words, wrappers });
  }
  return modules;
}

const TEST_EXTENSIONS = ['.js', '.ts', '.tsx', '.jsx', '.mjs', '.cjs', '.mts', '.cts'];
const SOURCE_EXTENSIONS = new Map([['.js', ['.ts', '.tsx']], ['.jsx', ['.tsx']], ['.mjs', ['.mts']], ['.cjs', ['.cts']]]);

// Resolve against the enumerated workspace, not just targets: an existing .js
// sibling must win over the corresponding TypeScript fallback.
function importedTarget(rel, spec, modules, workspace) {
  if (!/^\.\.?(?:\/|$)/.test(spec)) return;
  const joined = path.posix.join(path.posix.dirname(rel), spec.split(/[?#]/)[0]).replace(/\/+$/, '');
  if (joined === '..' || joined.startsWith('../')) return;
  const ext = path.posix.extname(joined);
  const candidates = [joined];
  if (JS_EXT.test(joined)) {
    for (const suffix of SOURCE_EXTENSIONS.get(ext) || []) candidates.push(joined.slice(0, -ext.length) + suffix);
  } else {
    for (const base of [joined, path.posix.join(joined, 'index')]) {
      for (const suffix of TEST_EXTENSIONS) candidates.push(base + suffix);
    }
  }
  for (const candidate of candidates) {
    const key = pathKey(candidate);
    if (modules.has(key) || workspace.has(key)) return modules.get(key);
  }
}

export function validContractMentions(refs) {
  if (!Array.isArray(refs) || !refs.length || refs.length > 8) return false;
  const seen = new Set();
  for (const spec of refs) {
    if (typeof spec !== 'string' || spec.length > 641) return false;
    const [rel, name, extra] = spec.split(':');
    if (extra !== undefined || !name || !validReferencePath(rel)) return false;
    if (KT_EXT.test(rel)) {
      if (kotlinTest(rel) || rel.startsWith('--') || !/^[A-Za-z_]\w{0,127}$/.test(name)) return false;
    } else if (!JS_EXT.test(rel) || isTestPath(rel) || !/^[A-Za-z_$][\w$]{0,127}$/.test(name)) return false;
    const key = `${pathKey(rel)}:${name}`;
    if (seen.has(key)) return false;
    seen.add(key);
  }
  return true;
}

function contractOptions(params, mode) {
  const { include_contracts: enabled, mentioned_refs: refs } = params;
  if (enabled === undefined && refs === undefined) return null;
  const reject = () => { throw new Error('Invalid include_contracts or mentioned_refs for pack'); };
  if (mode !== 'pack' || params.append_to_bundle_id !== undefined || typeof enabled !== 'boolean') reject();
  if (refs === undefined) return enabled ? [] : null;
  if (!enabled || !validContractMentions(refs)) reject();
  return refs.map(spec => {
    const [rel, name] = spec.split(':');
    return { key:pathKey(rel), name };
  });
}

function contractBinding(env, name, at = Infinity) {
  const binding = contractScope(env, name)?.names.get(name);
  if (binding?.end > at) return null;
  if (binding?.requireScope && contractScope(binding.requireScope, 'require')) return null;
  return binding;
}

function importedName(binding, member) {
  if (binding.name === '*') return member || (binding.requireScope && 'default');
  return !member && binding.name;
}

// Follow only immutable bindings and unique returns. Carry the requested property
// backwards: for producer().items the other properties are not candidate maps.
async function traceArgument(unit, expr, resolve, findExport) {
  const seen = new Set(), projection = [], bindings = [];
  const caller = unit;
  let depth = 0, map = false, mapUse = Infinity;
  for (let step = 0; expr && step < 32 && !seen.has(expr); step++) {
    seen.add(expr);
    if (expr.kind === 'get') {
      projection.push(expr.key);
      expr = expr.base;
    } else if (expr.kind === 'id') {
      let binding = contractBinding(expr.env, expr.name, expr.at);
      const imported = !!binding?.from;
      if (binding?.from) {
        const name = binding.name === '*' ? projection.pop() : binding.name;
        const result = await findExport(resolve(unit, binding.from), name);
        if (!result) return null;
        ({ unit, binding } = result);
      }
      if (!binding?.expr) return null;
      if (binding.expr.kind === 'map') mapUse = imported ? Infinity : expr.at;
      expr = binding.expr;
      if (!depth && unit === caller && expr.range && expr.kind !== 'map') bindings.push(expr.range);
    } else if (expr.kind === 'call') {
      if (!expr.callee || ++depth > 4) return null;
      const { local, member } = expr.callee;
      let fn = contractBinding(expr.env, local, expr.at);
      if (fn?.from) {
        const result = await findExport(resolve(unit, fn.from), importedName(fn, member));
        if (!result) return null;
        unit = result.unit;
        fn = result.binding;
      } else if (member) return null;
      if (fn?.returns?.length !== 1) return null;
      expr = fn.returns[0];
    } else if (expr.kind === 'map') {
      if (projection.length || expr.sets.length !== 1 || !expr.sets[0] || expr.sets[0].at >= mapUse) return null;
      map = true;
      expr = expr.sets[0];
    } else if (expr.kind === 'object') {
      if (projection.length) expr = expr.fields.get(projection.pop());
      else return expr.range ? { unit, range: expr.range, bindings, map } : null;
    } else return null;
  }
  return null;
}

function kotlinModule(rel) {
  const m = /^(.*\/)?src\/main\//.exec(rel);
  return pathKey(m?.[1] ?? '');
}

async function collectKotlinContracts({files, paths, slices, symbols, entries, mentions, snapshot, allowance,
  groups, stats, excluded, evidence}) {
  const targets = [], others = [];
  const stems = new Set(), dirs = new Set(), modules = new Set(), packages = new Set();
  async function index(unit, target, entry) {
    // C2 annotates its declaration graph in place. Keep B2's facts pristine.
    const facts = entry?.kotlinFacts ? structuredClone(await entry.kotlinFacts()) :
      await kotlinContractIndex(unit.source.lines,unit.rel,target).catch(()=>null);
    if (!facts) {
      if (!target) excluded.add(unit.key);
      return null;
    }
    const module = kotlinModule(unit.key);
    return {...unit,...facts,module,target};
  }
  for (const f of files) {
    if (kotlinTest(f.rel)) continue;
    const source = {lines:splitLogicalLines(f.safeText),redacted:new Set(f.redactedLines)};
    if (containsRedactedPlaceholder(f.safeText)) {
      source.lines.forEach((s,i)=>{ if (containsRedactedPlaceholder(s)) source.redacted.add(i+1); });
    }
    const u = await index({rel:f.rel,key:pathKey(f.rel),source},true,entries.get(f.abs));
    if (!u) continue;
    const ranges = slices.get(f.rel)?.map(r=>normalizeExplicitRange(r,f.lineCount)).filter(Boolean);
    const matches = symbols.has(f.rel) ? entries.get(f.abs)?.kotlinMatches ?? new Map() : null;
    const inside = line => !source.redacted.has(line) && (!ranges || ranges.some(([a,b])=>a<=line && line<=b));
    // Match the locator's unpadded AST result, not the first spelling in the
    // merged ranges. Text fallback may identify only a unique nonlocal declaration.
    const focus = new Map();
    if (matches) for (const d of u.scopesByName) {
      const m = matches.get(d.name);
      if (!m || !inside(d.line)) continue;
      if (m.kind) {
        if (d.depth>4 || d.kind!==m.kind || d.startLine!==m.startLine || d.endLine!==m.endLine || focus.has(d.name)) continue;
      } else if (!d.memberPath || d.line<m.startLine || d.line>m.endLine) continue;
      focus.set(d.name,focus.has(d.name) ? null : d);
    }
    const selected = [...focus.values()].filter(Boolean);
    // A padded symbol slice can contain another declaration on the same line.
    u.visible = ({line,at}) => inside(line) && (!matches || selected.some(d=>d.start<=at && at<d.end));
    targets.push(u);
    dirs.add(path.posix.dirname(u.key));
    modules.add(u.module);
    const addPackage = p => { if (p) packages.add(pathKey(p.replaceAll('.','/'))); };
    addPackage(u.pkg);
    for (const p of u.stars) addPackage(p);
    for (const full of u.imports.values()) if (full) {
      const parts = full.split('.');
      stems.add(pathKey(parts.pop()));
      addPackage(parts.join('.'));
    }
    for (const use of u.uses) if (u.visible(use)) stems.add(pathKey(use.name.split('.').at(-1)));
  }
  const requests = mentions.filter(m=>KT_EXT.test(m.key));
  const wanted = new Set(requests.map(m=>m.key));
  const ordered = [];
  for (const [key,rel] of paths) {
    if (wanted.has(key) || !modules.has(kotlinModule(key))) continue;
    const dir = path.posix.dirname(key);
    const rank = 8*Number(stems.has(key.slice(key.lastIndexOf('/')+1,-3))) + 4*Number(dirs.has(dir)) +
      2*Number(packages.has(dir.replace(/^(?:.*\/)?src\/main\/(?:java|kotlin)\//,'')));
    ordered.push({key,rel,rank});
  }
  ordered.sort((a,b)=>b.rank-a.rank || byPath(a.rel,b.rel));
  const candidates = [...wanted,...ordered.slice(0,allowance).map(o=>o.key)];
  const window = candidates.map(snapshot).filter(Boolean);
  // Skip empty files and unreferenced bare classes only. Even an otherwise
  // inert declaration can make a star import or an inferred subtype ambiguous.
  const bare = new Map(), needed = new Set();
  for (const {key,source} of window) {
    const match = /^(?:\s*package\s+[\w.]+;?)?\s*(?:class|interface|object)\s+(\w+)(?:\s*\{\s*\})?\s*$/.exec(source.safeText);
    if (match && !wanted.has(key)) bare.set(key,match[1]);
  }
  if (bare.size) for (const {key,source} of [...targets,...window]) {
    if (bare.has(key)) continue;
    const text = source.safeText ?? source.lines.join('\n');
    for (const name of bare.values()) if (!needed.has(name) && text.includes(name)) needed.add(name);
  }
  for (const unit of window) {
    const {key,source} = unit;
    if (wanted.has(key)) excluded.add(key);
    else if (!source.safeText.trim() || (bare.has(key) && !needed.has(bare.get(key)))) continue;
    const u = await index(unit,false);
    if (u) others.push(u);
  }
  for (const {key,name} of requests) {
    const u = others.find(x=>x.key===key);
    const hits = u?.declarations.filter(d=>!d.owner && d.name===name);
    const d = hits?.length === 1 && hits[0];
    const range = d?.range && d.range[1]-d.range[0]<10 ? d.range : d?.head;
    if (!range || d.private || range[1]-range[0]>=10) { stats.unresolved++; continue; }
    const ranges = typeParts(u,d,range,[],10);
    groups.push({rank:0,mention:true,pieces:ranges.map(r=>evidence(u,r))});
  }
  if (!targets.length) return;

  // Resolve only after the last snapshot. A later declaration can invalidate
  // an earlier apparent match (including a pair of star imports).
  const table = new Map(), providers = new Map(), targetSlots = new Set(), extensions = [];
  const scalar = /^(?:String|Int|Long|Boolean|Double|Float|Char|Short|Byte)$/;
  const builtin = t=>typeof t==='string' && t.startsWith('kotlin.') && scalar.test(t.slice(7));
  const put = (map,key,d) => map.set(key,map.has(key) ? null : d);
  const qualify = (pkg,name) => pkg ? `${pkg}.${name}` : name;
  const keyOf = (u,full,slot='type') => `${u.module}:${slot}:${full}`;
  const uniqueType = d => table.get(keyOf(d.unit,d.full))===d;
  function register(d,slot,value=d) {
    const u = d.unit;
    if (!d.owner) put(u.locals,`${slot}:${d.name}`,value);
    if (d.private) return;
    const add = full => {
      const key = keyOf(u,full,slot);
      put(table,key,value);
      if (u.target) targetSlots.add(key);
    };
    add(d.full);
    if (d.companion && !d.owner.nested.has(d.companion)) add(`${d.owner.full}.${d.companion}.${d.name}`);
  }
  for (const u of [...targets,...others]) {
    u.locals = new Map();
    for (const d of u.declarations) {
      d.unit = u;
      d.full = qualify(d.owner?.full ?? u.pkg,d.name);
      if (d.isType) {
        const key = keyOf(u,d.full);
        if (!providers.has(key)) providers.set(key,{types:[],fenced:false});
        providers.get(key).types.push(d);
      }
      // Own properties are handled by the lexical walk (including the
      // initializer exception); foreign properties still block a lookup.
      if (d.property) { register(d,'value'); continue; }
      // An interface can coexist with a factory. A concrete constructor
      // competes with functions, but not with receiver-specific extensions.
      if (!d.isFun) register(d,'type');
      if (d.receiver) {
        if (!d.owner) extensions.push(d);
      } else if (!d.isType || d.construct) register(d,'call');
    }
  }
  function extensionSlot(u,name,type) {
    if (type!==undefined) return type?.isType && uniqueType(type) && `ext:${type.full}`;
    const full = externalType(u,name);
    if (full && table.has(keyOf(u,full))) return;
    if (!name.includes('.') && !u.imports.has(name) && u.renamed.has(full)) return;
    return full && `ext:${full}`;
  }
  for (const d of extensions) {
    const type = resolve(d.unit,d.receiver);
    const slot = extensionSlot(d.unit,d.receiver,type);
    if (slot) register(d,slot);
    // An ambiguous receiver can block a slot, never prove an extension.
    else if (type===null) for (const full of candidatesFor(d.unit,d.receiver)) register(d,`ext:${full}`,null);
  }
  function resolve(u,name,slot='type',protect=false,seen) {
    if (!name) return;
    const get = full => {
      const key = keyOf(u,full,slot);
      // Fence even ambiguous or inaccessible type definitions before graph
      // assembly. An unresolved edge is not permission to show a whole file.
      const group = protect && providers.get(key);
      if (group && !group.fenced) {
        for (const d of group.types) if (!d.unit.target) excluded.add(d.unit.key);
        group.fenced = true;
      }
      let d = table.get(key);
      if (slot==='type' || slot==='call') {
        const value = table.get(keyOf(u,full,'value'));
        if (value!==undefined && value?.unit!==u) d = d===undefined ? value : null;
      }
      if (d!==undefined) seen?.add(full);
      for (let p=d?.owner;p;p=p.owner) if (!uniqueType(p)) {
        if (protect) get(p.full);
        return null;
      }
      return d;
    };
    const dot = name.indexOf('.');
    if (dot>=0) {
      const first = name.slice(0,dot);
      const owner = resolve(u,first);
      if (owner===undefined && !u.imports.has(first)) return get(name);
      if (owner===null) {
        if (protect || seen) {
          const owners = new Set();
          resolve(u,first,'type',protect,owners);
          for (const full of owners) get(full+name.slice(dot));
        }
        return null;
      }
      if (!owner?.isType) return;
      const member = get(owner.full+name.slice(dot));
      if (!member) return member;
      for (let p=member.owner;p;p=p.owner) if (p===owner) return member;
      return;
    }
    const local = u.locals.get(`${slot}:${name}`);
    if (local===null) {
      const full = qualify(u.pkg,name);
      if (table.get(keyOf(u,full,slot))===null) get(full);
      return null;
    }
    if (local) return local.private ? local : get(local.full);
    if (u.conflicts.has(name)) {
      if (protect || seen) for (const full of u.conflicts.get(name)) get(full);
      return null;
    }
    if (u.imports.has(name)) return get(u.imports.get(name));
    const implicit = full => u.renamed.has(full) ? undefined : get(full);
    let hit = implicit(qualify(u.pkg,name));
    if (hit !== undefined) return hit;
    for (const pkg of u.stars) {
      const match = implicit(qualify(pkg,name));
      if (match === undefined) continue;
      hit = hit === undefined ? match : null;
    }
    return hit;
  }
  // Trace rejected lookups only against the in-memory index. A shared
  // spelling is not a reason to remove an unrelated dependency from the graph.
  function candidatesFor(u,name,slot) {
    const seen = new Set();
    resolve(u,name,slot,false,seen);
    return seen;
  }
  function targetType(key,accept) {
    return providers.get(key)?.types.some(d=>d.unit.target && !d.private && accept(d));
  }
  function contested(u,name,slot,accept) {
    for (const full of candidatesFor(u,name,slot)) {
      const key = keyOf(u,full,slot);
      if (targetSlots.has(key) && (!accept || targetType(key,accept))) return true;
    }
    return false;
  }
  // Optional siblings must never turn an otherwise usable header or branch
  // into a contiguous range longer than the selector can accept.
  function shortParts(u,candidates,required = [],cap = 12) {
    let ranges = required;
    for (const r of candidates) {
      if (!r || touchesRedaction(u.source,[r])) continue;
      const next = mergeLineRanges([...ranges,r]);
      if (next.length<=4 && next.reduce((n,[a,b])=>n+b-a+1,0)<=cap) ranges = next;
    }
    return ranges;
  }
  function typeParts(u,d,range,priority,cap) {
    if (!d.head || !touchesRedaction(u.source,[range]) || touchesRedaction(u.source,[d.head])) {
      return shortParts(u,priority,[range],cap);
    }
    // Never cut around a secret inside a child. Rebuild from independently
    // delimited declarations of this compact state, referenced variants first.
    const core = shortParts(u,priority,[d.head],cap);
    const children = u.declarations.filter(s=>s.owner===d && (s.entry || s.isType) && !s.private &&
      s.range && range[0]<=s.range[0] && s.range[1]<=range[1]).map(s=>s.range);
    return shortParts(u,children,core,cap);
  }
  const shapes = new Map();
  let remaining = 160;
  for (const u of targets) for (const use of u.uses) {
    let hit = resolve(u,use.name,'type',true);
    if (use.construct && hit?.construct && resolve(u,use.name,'call')!==hit) hit = null;
    if (!hit?.isType || hit.unit.target || (use.construct && !hit.construct) || (use.variant && !hit.owner)) {
      if (hit === null && u.visible(use) && candidatesFor(u,use.name).size) stats.unresolved++;
      continue;
    }
    const d = hit.owner ?? hit;
    excluded.add(d.unit.key);
    const key = `${u.key}:${d.full}`;
    if (!u.visible(use)) continue;
    if (!shapes.has(key)) shapes.set(key,{u,d,refs:new Set()});
    shapes.get(key).refs.add(hit);
  }
  for (const {u,d,refs} of shapes.values()) {
    if (!d.range || remaining<=0) { stats.unresolved++; continue; }
    const extras = [];
    if (d.sealed) {
      for (const sub of d.unit.declarations) {
        if (sub.private || !sub.range || (sub.owner && sub.owner!==d) || refs.has(sub) ||
            !uniqueType(sub) || !sub.bases?.some(base=>resolve(d.unit,base)===d)) continue;
        extras.push(sub.range);
      }
    }
    const priority = [...refs].filter(s=>s!==d).map(s=>s.range);
    const core = typeParts(d.unit,d,d.range,priority);
    if (!refs.has(d) && !priority.some(r=>r && core.some(([a,b])=>a<=r[0] && r[1]<=b))) {
      if (priority.some(r=>r && touchesRedaction(d.unit.source,[r]))) stats.skipped_redacted++;
      else stats.unresolved++;
      continue;
    }
    const ranges = shortParts(d.unit,extras,core);
    remaining--;
    groups.push({target:u.key,rank:1,shape:true,shapeId:`${d.unit.rel}:${d.full}`,
      pieces:ranges.map(r=>evidence(d.unit,r))});
  }
  function externalType(u,name) {
    if (name.includes('.')) return name;
    if (u.imports.has(name)) return u.imports.get(name);
    if (scalar.test(name)) return `kotlin.${name}`;
    if (!u.stars.size) return qualify(u.pkg,name);
  }
  function argumentType(u,name) {
    if (!name) return;
    const d = resolve(u,name);
    return d===undefined ? externalType(u,name) : d?.isType ? d : undefined;
  }
  function parents(u,name) {
    const sub = resolve(u,name);
    if (!sub?.isType || sub.private) return [];
    if (sub.entry) return [sub.owner];
    return sub.families ??= sub.bases.map(base=>resolve(sub.unit,base))
      .filter(d=>d?.sealed && uniqueType(d));
  }
  function contestedFamily(u,name) {
    for (const full of candidatesFor(u,name)) {
      const group = providers.get(keyOf(u,full));
      if (!group) continue;
      group.related ??= group.types.some(sub=>!sub.private && sub.bases.some(base=>contested(sub.unit,base,'type',d=>d.sealed)));
      if (group.related) return true;
    }
    return false;
  }
  function callable(u,path,slot='call') {
    const d = resolve(u,path,slot);
    return d===null && !contested(u,path,slot) ? undefined : d;
  }
  // null means a rejected edge to a target; undefined means no such edge.
  function consumer(u,call) {
    const {parts,receiver} = call;
    if (call.branches) {
      if (!receiver) {
        // Only real type tests may infer a subject. Do not let the first
        // branch win when a later witness points to a different state family.
        let family, invalid = false, related = false;
        for (const name of call.checked) {
          const hits = parents(u,name);
          if (hits.some(d=>d.unit.target) || (!hits.length && contestedFamily(u,name))) related = true;
          if (hits.length!==1 || !hits[0].sealed || (family && family!==hits[0])) invalid = true;
          else family = hits[0];
        }
        if (!related) return;
        if (invalid) return null;
        if (call.initializer) {
          const init = resolve(u,call.initializer,'call');
          if (init===null || (init?.construct && !parents(u,call.initializer).includes(family))) return null;
        }
        return family;
      }
      const d = resolve(u,receiver);
      const state = x=>x?.sealed || x?.enumeration;
      if (d===null && contested(u,receiver,'type',state)) return null;
      if (state(d)) return d;
      return;
    }
    const name = parts.at(-1);
    if (receiver === undefined) {
      const path = parts.join('.');
      const d = callable(u,path);
      if (d===null || d?.isFun) return d;
      if (!d?.construct || !d.unit.target) return;
      return resolve(u,path)===d ? d : null;
    }
    if (!receiver || parts.length!==2) return;
    const type = resolve(u,receiver);
    if (type===null) {
      for (const full of candidatesFor(u,receiver)) {
        if (name==='copy' && targetType(keyOf(u,full),d=>d.data)) return null;
        const ext = callable(u,name,`ext:${full}`);
        if (ext===null || ext?.unit.target) return null;
      }
      return;
    }
    if (call.inferred && !type?.construct) return;
    if (type?.members?.has(name)) return;
    const slot = extensionSlot(u,receiver,type);
    const d = type?.data && name==='copy' ? type : slot ? callable(u,name,slot) : undefined;
    if (d?.unit.target && call.inferred && resolve(u,receiver,'call')!==type) return null;
    if (d?.unit.target && d.args) {
      if (d.args.length!==call.args?.length) return null;
      const known = t=>t?.isType || builtin(t);
      let unknown = false;
      for (const [i,arg] of d.args.entries()) {
        const expected = argumentType(d.unit,arg), actual = argumentType(u,call.args[i]);
        if (expected && expected===actual) continue;
        // Different concrete arguments in an invariant slot are unrelated,
        // unlike a projection, an ambiguous name or an unknown type variable.
        if (builtin(expected) && builtin(actual)) return;
        if (type?.invariant===d.args.length && known(expected) && known(actual)) return;
        unknown = true;
      }
      if (unknown) return null;
    }
    return d;
  }
  for (const u of others) for (const call of u.calls) {
    const d = consumer(u,call);
    // Even an inadmissible caller must not return as a full graph skeleton.
    if (!d?.unit.target) {
      if (d===null) { excluded.add(u.key); stats.unresolved++; }
      continue;
    }
    excluded.add(u.key);
    if (d.private || d.owner?.private || !d.unit.visible(d)) continue;
    let ranges = [call.range];
    if (call.branches) {
      const matches = call.branches.filter(b=>b.conditions.length && b.conditions.every(c=>parents(u,c).includes(d)));
      if (!matches.length) { stats.unresolved++; continue; }
      if (!call.range || matches.length !== call.branches.length || touchesRedaction(u.source,[call.range])) {
        const partial = matches.map(m=>m.range).filter(Boolean);
        ranges = shortParts(u,partial);
        if (!ranges.length && partial.length) { stats.skipped_redacted++; continue; }
        if (ranges.length && call.head) ranges = shortParts(u,[call.head],ranges);
      }
    }
    if (!ranges.length || !ranges.every(Boolean) || remaining<=0) { stats.unresolved++; continue; }
    remaining--;
    groups.push({target:d.unit.key,rank:call.branches ? 1 : 2,callId:`${u.rel}:${call.at}`,
      pieces:ranges.map(r=>evidence(u,r))});
  }
}

async function collectSourceContracts({ root, paths, targetFiles, slices, symbols, entries, mentions, reserved, excluded, ig, maxBytes }) {
  const stats = { scanned: 0, files: 0, ranges: 0, tokens: 0, mentions: 0, calls: 0, shapes: 0,
    unresolved: 0, skipped_redacted: 0, skipped_budget: 0 };
  const snapshots = new Map(targetFiles.map(file => [file.rel, file]));
  const cache = new Map(), groups = [];
  const modules = new Map(), focus = new Map(), kotlin = new Map();
  const ktFiles = targetFiles.filter(file=>KT_EXT.test(file.rel));
  const withKotlin = ktFiles.length>0 || mentions.some(m=>KT_EXT.test(m.key));
  const workspace = new Set(paths.map(pathKey));
  for (const rel of paths.slice().sort()) {
    const key = pathKey(rel);
    if (JS_EXT.test(rel) && !isTestPath(rel) && validReferencePath(rel) && !reserved.has(key) && !excluded.has(key)) modules.set(key, rel);
    if (withKotlin && KT_EXT.test(rel) && !reserved.has(key) && !excluded.has(key)) {
      if (kotlinTest(rel) || !validReferencePath(rel)) excluded.add(key);
      else kotlin.set(key,rel);
    }
  }
  const targets = new Map();
  for (const file of targetFiles) {
    if (!JS_EXT.test(file.rel) || isTestPath(file.rel)) continue;
    const key = pathKey(file.rel), ranges = slices.get(file.rel);
    const selected = symbols.has(file.rel) ? entries.get(file.abs)?.symbols : null;
    const index = await sourceContractIndex(splitLogicalLines(file.safeText), file.rel, new Set(file.redactedLines)).catch(() => null);
    if (!index) continue;
    const names = ranges ? await contractExports(file.safeText, file.rel, ranges, selected).catch(() => new Set()) : null;
    const eligible = [...index.exports].filter(([name, decl]) => decl && (!names || names.has(name)));
    if (index.exports.size) focus.set(key, new Set(eligible.map(([name]) => name)));
    targets.set(key, file.rel);
  }
  const lookup = new Map([...modules, ...targets]);
  const resolve = (unit, spec) => {
    const rel = importedTarget(unit.rel, spec, lookup, workspace);
    return rel && pathKey(rel);
  };
  // Cheap negative filter only. A matching string is never proof of a binding.
  const stems = [...focus.keys()].map(key => path.posix.basename(key).replace(JS_EXT, ''));
  function snapshot(key) {
    if (cache.has(key)) return cache.get(key);
    const rel = modules.get(key) ?? kotlin.get(key);
    if (stats.scanned >= 48 || !rel) return null;
    stats.scanned++;
    cache.set(key, null);
    try {
      const source = readReference(root, rel, ig, Math.min(maxBytes, 256 * 1024));
      if (kotlin.has(key) && containsRedactedPlaceholder(source.safeText)) {
        source.lines.forEach((s,i)=>{ if (containsRedactedPlaceholder(s)) source.redacted.add(i+1); });
      }
      if (source.redacted.size) excluded.add(key);
      snapshots.set(rel, { ...source.file, ok: true, safeText: source.safeText, redacted: false });
      const unit = { rel, key, source };
      cache.set(key, unit);
      return unit;
    } catch {
      excluded.add(key);
      return null;
    }
  }
  async function load(key) {
    if (kotlin.has(key)) return null;
    const unit = snapshot(key);
    if (!unit) return null;
    if (unit.index === undefined) {
      unit.index = await sourceContractIndex(unit.source.lines, unit.rel, unit.source.redacted).catch(() => null);
      if (!unit.index) excluded.add(key);
    }
    return unit.index ? unit : null;
  }
  function evidence(unit, range) {
    return { rel: unit.rel, source: unit.source, range };
  }
  // Resolve explicit export lists only. A barrel must not make us guess which
  // wildcard supplied a name, or turn an unlisted path into a file read.
  async function findExport(key, name) {
    const seen = new Set(), aliases = [];
    for (let i = 0; key && name && i < 4; i++) {
      const id = `${key}:${name}`;
      if (seen.has(id) || reserved.has(key)) return null;
      seen.add(id);
      excluded.add(key);
      const unit = await load(key);
      const out = unit?.index.exports.get(name);
      if (!out) return null;
      const binding = out.from ? { from:out.from, name:out.local } : contractBinding(unit.index.top, out.local);
      if (!binding) return null;
      if (!binding.from) {
        const range = binding.range;
        if (range && out.range && (range[0] !== out.range[0] || range[1] !== out.range[1])) {
          aliases.push(evidence(unit, out.range));
        }
        return { unit, binding, range, aliases };
      }
      if (out.range) aliases.push(evidence(unit, out.range));
      key = resolve(unit, binding.from);
      name = binding.name;
    }
    return null;
  }
  // Give explicit requests first claim on the shared 48-snapshot allowance.
  for (const { key } of mentions) snapshot(key);
  for (const { key, name } of mentions) {
    if (KT_EXT.test(key)) continue;
    const hit = await findExport(key, name);
    if (!hit?.range) { stats.unresolved++; continue; }
    const pieces = [evidence(hit.unit, hit.range), ...hit.aliases];
    if (pieces.reduce((n, p) => n + p.range[1] - p.range[0] + 1, 0) > 10) {
      stats.unresolved++;
      continue;
    }
    groups.push({ rank: 0, pieces, mention: true });
  }
  if (withKotlin) {
    const left = 48-stats.scanned;
    const js = focus.size ? modules.size - [...cache.keys()].filter(key=>modules.has(key)).length : 0;
    await collectKotlinContracts({files:ktFiles,paths:kotlin,slices,symbols,entries,mentions,snapshot,
      allowance:left-Math.min(js,Math.floor(left/2)),groups,stats,excluded,evidence});
  } else if (!focus.size) return { groups, snapshots, stats };
  const dirs = new Set([...targets.keys()].map(p => path.posix.dirname(p)));
  const words = new Set(stems.flatMap(s => s.split(/[._-]/).filter(w => w.length >= 3)));
  const ordered = (focus.size ? [...modules] : []).map(([key,rel]) => {
    const stem = path.posix.basename(key).replace(JS_EXT, '');
    const rank = 2 * Number(dirs.has(path.posix.dirname(key))) + Number(stem.split(/[._-]/).some(w => words.has(w)));
    return { key, rel, rank };
  }).sort((a,b) => b.rank - a.rank || byPath(a.rel, b.rel));
  let remaining = 96;
  for (const { key, rel } of ordered) {
    const unit = snapshot(key);
    if (!unit) continue;
    const text = pathKey(unit.source.safeText);
    if (!stems.some(stem => stem === 'index' || text.includes('/' + stem))) continue;
    const caller = await load(key);
    if (!caller) continue;
    for (const call of caller.index.calls) {
      const { local, member } = call.callee;
      const binding = contractBinding(call.env, local, call.at);
      if (!binding?.from) continue;
      const target = resolve(caller, binding.from);
      if (!focus.has(target)) continue;
      // Fence callers before filtering for focus, line isolation and budget.
      // Otherwise the ordinary reverse graph can undo the rejection.
      excluded.add(caller.key);
      const name = importedName(binding, member);
      if (!focus.get(target).has(name)) continue;
      if (!call.range || !remaining) { stats.unresolved++; continue; }
      remaining--;
      const site = evidence(caller, call.range);
      if (touchesRedaction(caller.source,[call.range])) { stats.skipped_redacted++; continue; }
      const callId = `${rel}:${call.at}`;
      let proven = false;
      for (const arg of call.args) {
        if (!arg) continue;
        const shape = await traceArgument(caller, arg, resolve, findExport);
        if (!shape) continue;
        const pieces = [site, ...shape.bindings.map(r => evidence(caller,r)), evidence(shape.unit,shape.range)];
        groups.push({ rank: shape.map ? 1 : 2, target, callId, pieces, shape: true });
        proven = true;
      }
      if (!proven) stats.unresolved++;
      groups.push({ rank: 3, target, callId, pieces: [site] });
    }
  }
  groups.sort((a,b) => a.rank-b.rank || byPath(a.pieces[0].rel,b.pieces[0].rel) ||
    a.pieces[0].range[0]-b.pieces[0].range[0]);
  return { groups, snapshots, stats, withKotlin };
}

function fitSourceContracts(contracts, prior, editable, baseTokens, tokenBudget, softWarnTokens, render) {
  const { stats, groups } = contracts;
  const limit = Math.min(600, Math.floor(tokenBudget * 0.06), tokenBudget - baseTokens, softWarnTokens - baseTokens,
    MAX_REFERENCE_TOKENS - prior.tokens);
  const calls = new Set(), shapes = new Set();
  let selected = new Map(), items = [];
  for (const group of groups) {
    if (group.target && !editable.has(group.target)) continue;
    if (group.rank === 3 && calls.has(group.callId)) continue;
    const next = new Map(selected);
    let blocked = false;
    for (const { source, rel, range } of group.pieces) {
      if (touchesRedaction(source,[range])) { blocked = true; break; }
      const ranges = mergeLineRanges([...(next.get(rel)?.ranges || []), range]);
      next.set(rel, { source, ranges });
    }
    if (blocked) { stats.skipped_redacted++; continue; }
    const ranges = [...next.values()].reduce((sum,x) => sum+x.ranges.length,0);
    if (limit <= 0 || next.size > 4 || ranges > 12 || next.size + prior.files > 32 || ranges + prior.ranges > 128 ||
        [...next.values()].some(x => x.ranges.some(([a,b]) => b - a >= 12))) {
      stats.skipped_budget++;
      continue;
    }
    const trial = [...next.keys()].sort().map(rel => referenceItem(next.get(rel).source, next.get(rel).ranges));
    if (trial.some(x => estimateTokens(x.body) > limit)) { stats.skipped_budget++; continue; }
    if (trial.some(x => findInvalidXml10Char(x.file.rel) || findInvalidXml10Char(x.body))) continue;
    const delta = estimateTokens(render(trial)) - baseTokens;
    if (delta > limit) { stats.skipped_budget++; continue; }
    selected = next;
    items = trial;
    stats.files = next.size;
    stats.ranges = ranges;
    stats.tokens = delta;
    if (group.mention) stats.mentions++;
    if (group.callId) calls.add(group.callId);
    if (group.shape) {
      const last = group.pieces.at(-1);
      shapes.add(group.shapeId ?? `${last.rel}:${last.range.join('-')}`);
    }
  }
  stats.calls = calls.size;
  stats.shapes = shapes.size;
  return items;
}

function rankTestCases(ast, rel, modules, workspace, hint) {
  const cache = new Map();
  function resolve(from) {
    if (!cache.has(from)) cache.set(from, importedTarget(rel, from, modules, workspace));
    return cache.get(from);
  }
  function usage(block) {
    let hit = false, other = false, passed = false, wrapper = false;
    for (const use of block.uses) {
      const target = resolve(use.from);
      if (!target) continue;
      const name = use.name === '*' ? use.member || 'default' : use.name;
      if (target.wrappers.has(name) && !use.passed) wrapper = true;
      else if (target.names && !target.names.has(name)) other = true;
      else if (use.passed) passed = true;
      else hit = true;
    }
    return { hit, other, passed, wrapper };
  }
  const imported = new Set(ast.imports.map(b => resolve(b.from)).filter(Boolean));
  const helperHits = new Map();
  const ranked = [];
  for (const c of ast.cases) {
    const helpers = [];
    for (const call of c.calls) {
      const helper = c.helpers.get(call);
      if (!helper) continue;
      if (!helperHits.has(helper)) helperHits.set(helper, usage(helper).hit);
      if (helperHits.get(helper)) helpers.push(helper);
    }
    if (helpers.some(h => !h.range) || helpers.length > 4) continue;
    const { hit: direct, other, passed, wrapper } = usage(c);
    const short = helpers.filter(h => h.range[1] - h.range[0] < 40);
    if (short.length !== helpers.length && !direct) continue;
    const named = hint && c.title.toLowerCase().includes(hint);
    // Allow wrapper tests with distinctive assertion literals even for an internal slice.
    // Count two different status codes as stronger evidence than ordinary shared words.
    let overlap = 0;
    for (const target of imported) {
      let hits = 0, codes = 0;
      for (const word of c.evidence) {
        if (!target.words.has(word) || /^(?:const|export|function|return|import|async|await|throw|false|undefined|string|error|value|length|message|object|result)$/i.test(word)) continue;
        hits++;
        if (/^[A-Z][A-Z0-9]*_[A-Z0-9_]+$/.test(word)) codes++;
      }
      overlap = Math.max(overlap, hits + Number(codes >= 2));
    }
    const indirect = c.assertions && (wrapper || (imported.size && !other && (overlap >= 3 || named)));
    if (!direct && !helpers.length && !passed && !indirect) continue;
    const score = (named ? 200 : 0) + (direct ? 36 : helpers.length ? 32 : passed ? 16 : 0) +
      6 * Math.min(overlap, 5) + 2 * Math.min(c.assertions, 10) + (c.mocks ? 28 : 0);
    // Even omitted long helpers must pass the same redaction check.
    ranked.push({ score, line: c.range[0], ranges: [c.range, ...short.map(h => h.range)],
      required: [c.range, ...helpers.map(h => h.range)] });
  }
  return ranked;
}

// An unmarked flat checkout is not the root Gradle module.
const sourceSetFlags = process.platform === 'win32' ? 'i' : '';
const sourceSet = new RegExp('(?:^|/)src/(?:main|test|androidTest)/',sourceSetFlags);
const testRoot = new RegExp('^(?:.*?/)?src/(?:test|androidTest)/(?:java|kotlin)/',sourceSetFlags);
function testModule(rel) {
  const m = sourceSet.exec(rel);
  return m ? 'src:' + pathKey(rel.slice(0,m.index)) : 'flat';
}

async function kotlinTestFocus(targets, entries, symbols) {
  const modules = new Map();
  const covers = (symbol,at) => symbol?.memberPath && symbol.start <= at && at < symbol.end;
  for (const {file, tier, editableRanges} of targets) {
    const entry = entries.get(file.abs);
    if (tier !== 'editable' || !entry?.kotlinFacts) continue;
    const index = await entry.kotlinFacts();
    if (!index) continue;
    const key = testModule(file.rel);
    if (!modules.has(key)) modules.set(key, { slots: new Map(), mirrors: new Set(), packages: new Set() });
    const {slots, mirrors, packages} = modules.get(key);
    const matches = symbols.has(file.rel) && entry.kotlinMatches;
    const picked = new Map();
    if (matches) for (const d of index.scopesByName) {
      const m = matches.get(d.name);
      if (!m) continue;
      if (m.kind) {
        if (m.kind !== d.kind || m.startLine !== d.startLine || m.endLine !== d.endLine || picked.has(d.name)) continue;
      } else if (!d.memberPath || d.line < m.startLine || d.line > m.endLine) continue;
      picked.set(d.name, picked.has(d.name) ? null : d);
    }
    const masked = new Set(file.redactedLines);
    if (containsRedactedPlaceholder(file.safeText)) splitLogicalLines(file.safeText).forEach((line,i) => {
      if (containsRedactedPlaceholder(line)) masked.add(i+1);
    });
    const qualify = name => index.pkg ? `${index.pkg}.${name}` : name;
    for (const d of index.declarations) {
      if (d.private || d.receiver || d.owner?.owner) continue;
      const owner = d.owner && qualify(d.owner.name);
      const full = owner ? `${owner}.${d.name}` : qualify(d.name);
      const visible = !masked.has(d.line) && (!editableRanges || editableRanges.some(([a,b]) => a <= d.line && d.line <= b));
      const container = d.isFun && d.owner && picked.get(d.owner.name);
      const hit = visible && (d.isFun || d.testConstructor) && (!matches || covers(picked.get(d.name),d.at) ||
        (container?.kind === 'object' && covers(container,d.at)));
      // Non-selected declarations still invalidate ambiguous overloads and owners.
      const slot = {hit, owner, type:d.isType, packaged:!!index.pkg};
      const register = name => slots.set(name,slots.has(name) ? null : slot);
      register(full);
      if (owner && d.companion) register(`${owner}.${d.companion}.${d.name}`);
      if (hit) {
        mirrors.add(pathKey(path.posix.basename(file.rel).slice(0,-3)));
        mirrors.add(pathKey(d.owner?.name || d.name));
        if (index.pkg) packages.add(pathKey(index.pkg.replaceAll('.','/')));
      }
    }
  }
  for (const [key,m] of modules) {
    m.focus = new Set();
    for (const [name,d] of m.slots) {
      if (d?.hit && (!d.owner || m.slots.get(d.owner)?.type)) m.focus.add(name);
    }
    if (!m.focus.size) modules.delete(key);
  }
  return modules;
}

async function rankKotlinTests(root, paths, modules, jsCount, hint, ig, maxBytes, stats) {
  const queue = [];
  for (const rel of paths) {
    const mod = modules.get(testModule(rel));
    if (!mod) continue;
    const stem = path.posix.basename(rel).slice(0,-3).replace(/(?:Tests?|Spec)$|\.(?:test|spec)(?:\..*)?$/i,'');
    const dir = path.posix.dirname(rel).replace(testRoot,'');
    const rank = 2 * Number(mod.mirrors.has(pathKey(stem))) + Number(mod.packages.has(pathKey(dir)));
    queue.push({rel,mod,rank});
  }
  queue.sort((a,b) => b.rank-a.rank || byPath(a.rel,b.rel));
  const ranked = [];
  for (const {rel,mod} of queue.slice(0,32-Math.min(16,jsCount))) {
    stats.scanned++;
    try {
      const source = readReference(root,rel,ig,Math.min(maxBytes,256*1024));
      if (containsRedactedPlaceholder(source.safeText)) source.lines.forEach((line,i) => {
        if (containsRedactedPlaceholder(line)) source.redacted.add(i+1);
      });
      const cases = await kotlinContractIndex(source.lines,rel,false,{...mod,redacted:source.redacted});
      for (const c of cases || []) {
        const ranges = c.helper ? [c.range,c.helper] : [c.range];
        if (touchesRedaction(source,ranges)) { stats.skipped_redacted++; continue; }
        const named = hint && c.titles.some(title => title.toLowerCase().includes(hint));
        ranked.push({source,rel,ranges,line:c.range[0],score:(named ? 2 : 0) + Number(!c.helper)});
      }
    } catch {
      // A failed optional read consumes its scan slot and is never retried.
    }
  }
  return ranked.sort((a,b) => b.score-a.score || byPath(a.rel,b.rel) || a.line-b.line);
}

// Charge a turn only for a whole case accepted by fitTestContracts.
function* testOrder(js, kotlin, stats) {
  const queues = [js,kotlin], cursor = [0,0], accepted = [0,0];
  while (cursor[0] < js.length || cursor[1] < kotlin.length) {
    const lang = cursor[0] === js.length || (cursor[1] < kotlin.length && accepted[1] < accepted[0]) ? 1 : 0;
    const before = stats.cases;
    yield queues[lang][cursor[lang]++];
    if (stats.cases > before) accepted[lang]++;
  }
}

async function collectTestContracts(root, paths, modules, workspace, hint, ig, maxBytes, stats, limit) {
  const ranked = [];
  if (!modules.size) return ranked;
  const keys = [...modules.keys()];
  const stems = new Set(keys.map(name => path.posix.basename(name).replace(JS_EXT, '')));
  const dirs = new Set(keys.map(name => path.posix.dirname(name)));
  const words = new Set([...stems].flatMap(s => s.split(/[._-]/).filter(w => w.length >= 3)));
  const affinity = rel => {
    const stem = pathKey(rel.replace(JS_EXT, '').replace(/\.(test|spec)(?:\.[^/]*)?$/i, ''));
    const base = path.posix.basename(stem);
    const similar = stems.has(base) ? 4 : base.split(/[._-]/).some(s => words.has(s)) ? 2 : 0;
    return similar + Number(dirs.has(path.posix.dirname(stem)));
  };
  paths.sort((a, b) => affinity(b) - affinity(a) || byPath(a, b));
  for (const rel of paths.slice(0, limit)) {
    stats.scanned++;
    try {
      const source = readReference(root, rel, ig, Math.min(maxBytes, 256 * 1024));
      const ast = await extractTestContracts(source.lines.join('\n'), rel, [...source.redacted]);
      if (!ast) continue;
      for (const candidate of rankTestCases(ast, rel, modules, workspace, hint)) {
        if (touchesRedaction(source, candidate.required)) {
          stats.skipped_redacted++;
          continue;
        }
        ranked.push({ ...candidate, source, rel });
      }
    } catch {
      // Optional unreadable, unsafe or unparseable candidates are never retried as skeletons.
    }
  }
  return ranked.sort((a, b) => b.score - a.score || byPath(a.rel, b.rel) || a.line - b.line);
}

// Price whole cases against the exact final XML. A failed trial must leave no partial helper.
function fitTestContracts(ranked, stats, refs, tokenBudget, softWarnTokens, baseTokens, render) {
  const manual = refs?.stats;
  const limit = Math.min(Math.floor(tokenBudget * 0.12), MAX_REFERENCE_TOKENS - (manual?.tokens || 0),
    tokenBudget - baseTokens, softWarnTokens - baseTokens);
  const selected = new Map();
  for (const { source, rel, ranges } of ranked) {
    const prev = selected.get(rel);
    if (prev?.cases >= 3 || (!prev && selected.size >= 3)) continue;
    const merged = mergeLineRanges((prev?.ranges || []).concat(ranges));
    const count = stats.ranges + merged.length - (prev?.ranges.length || 0);
    if (limit <= 0 || (!prev && selected.size + (manual?.files || 0) >= 32) || count + (manual?.ranges || 0) > 128) {
      stats.skipped_budget++;
      continue;
    }
    const item = referenceItem(source, merged);
    if (findInvalidXml10Char(item.body) || findInvalidXml10Char(rel)) continue;
    if (estimateTokens(item.body) > limit) {
      stats.skipped_budget++;
      continue;
    }
    const trial = new Map(selected);
    trial.set(rel, { item, ranges: merged, cases: (prev?.cases || 0) + 1 });
    const tokens = estimateTokens(render([...trial.values()].map(v => v.item))) - baseTokens;
    if (tokens > limit) {
      stats.skipped_budget++;
      continue;
    }
    selected.set(rel, trial.get(rel));
    stats.files = selected.size;
    stats.cases++;
    stats.ranges = count;
    stats.tokens = tokens;
  }
  return [...selected.values()].map(v => v.item).sort((a,b) => byPath(a.file.rel, b.file.rel));
}

function graphWindow(root, include, exclude) {
  return listWorkspaceFiles(root, { include, exclude, maxFiles: GRAPH_PATH_LIMIT });
}

function graphCoverage(listed, graph) {
  return { listed: listed.files.length, list_truncated: listed.truncated, ...graph.coverage };
}

const SEARCH_DEPTH = 256;
const QUERY_LIMIT = 4096;
const FRAGMENT_WEIGHT = 0.45;
const SEARCH_STOP = new Set(`a an and are as at be before by can do does for from how if in into is it its
  of on or our out the this that to under up using was when where which with without your
  add build check fix get make read set show find help please improve better more overall whole
  code issue thing process problem project something everything experience feel feels performance heavy load
  here there really any should only wrong work working just some way change use used need want reduce
  feeling elegant delightful friction everywhere smooth smoother intuitive faster cleaner prettier nice
  easy snappier simple easier much looks look great bug optimize quality design
  src lib error typeerror exception stack trace failed failure line node module async function const let var
  js mjs cjs ts tsx jsx py kt java go rs cpp`.split(/\s+/));
const WEAK_WORDS = new Set(['user','users','file','files','fs','system','app','ui','interface','software','application']);
const ABSTRACT_CJK = /\u4f53\u9a8c|\u4e1d\u6ed1|\u8212\u670d|\u597d\u770b|\u6d41\u7545|\u4f18\u96c5|\u6574\u4f53|\u611f\u89c9|\u4f18\u5316|\u95ee\u9898|\u65b9\u6848|\u8d28\u91cf/g;
const GENERIC_CJK = /\u5e2e\u6211|\u4e00\u4e0b|\u8fd9\u4e2a|\u7528\u6237|\u6587\u4ef6|\u7cfb\u7edf|\u68c0\u67e5|\u9879\u76ee|\u770b\u8d77\u6765|\u6709\u6ca1\u6709|\u63d0\u9ad8|[\u8ba9\u66f4\u628a\u8bf7\u7684]/g;
const SEARCH_ALIASES = [
  [/\u6587\u4ef6/, 'file fs'], [/\u76ee\u5f55|\u6587\u4ef6\u5939/, 'directory dir folder'], [/\u5199\u5165|\u5199\u9501|\u843d\u76d8|\u5199\u6587\u4ef6/, 'write writer atomic'],
  [/\u9501/, 'lock mutex acquire'], [/\u8fc7\u671f|\u6b8b\u7559|\u5931\u6548|\u5e9f\u5f03/, 'stale expired orphan orphaned invalidate'],
  [/\u6e05\u7406|\u5220\u9664|\u79fb\u9664|\u6e05\u9664/, 'cleanup remove delete unlink clean clear'], [/\u7a7a\u9501|\u7a7a\u6587\u4ef6/, 'empty zero'],
  [/\u8d85\u65f6/, 'timeout deadline timedout etimedout'], [/\u7f51\u7edc|\u8bf7\u6c42/, 'network fetch request http'],
  [/\u8fde\u63a5/, 'connect connection socket'], [/\u91cd\u8bd5|\u91cd\u8fde/, 'retry retries'], [/\u8fdb\u7a0b|\u5b50\u8fdb\u7a0b/, 'process pid'],
  [/\u6743\u9650|\u62d2\u7edd\u8bbf\u95ee/, 'permission denied access eacces eperm'], [/\u4e0d\u5b58\u5728|\u627e\u4e0d\u5230/, 'missing enoent'],
  [/\u7a7a\u95f4\u4e0d\u8db3|\u78c1\u76d8\u6ee1/, 'enospc disk space'], [/\u5df2\u5b58\u5728/, 'eexist exists'],
  [/\u786c\u94fe/, 'link hardlink'], [/\u8f6f\u94fe|\u7b26\u53f7\u94fe\u63a5/, 'symlink symbolic'], [/\u8def\u5f84/, 'path'],
  [/\u7f13\u5b58|\u5feb\u53d6/, 'cache cached'], [/\u4f9d\u8d56/, 'dependency dependencies import graph'],
  [/\u89e3\u6790|\u5256\u6790/, 'parse parser resolve'], [/\u6d4b\u8bd5|\u7528\u4f8b/, 'test tests spec'], [/\u5951\u7ea6/, 'contract contracts'],
  [/\u8131\u654f|\u63a9\u7801|\u6253\u7801|\u654f\u611f\u4fe1\u606f/, 'redact redaction mask scrub sanitize sensitive'], [/\u5bc6\u94a5|\u79d8\u5bc6|\u5bc6\u7801/, 'secret key password token'],
  [/\u65e5\u5fd7/, 'log output logs'], [/\u8bed\u6cd5/, 'syntax'], [/\u6821\u9a8c|\u9a8c\u8bc1|\u68c0\u67e5/, 'validate verify check'],
  [/\u56de\u6eda|\u64a4\u9500/, 'rollback revert'], [/\u8865\u4e01/, 'patch edit'], [/\u5feb\u7167/, 'snapshot'],
  [/\u641c\u7d22|\u68c0\u7d22/, 'search query match'], [/\u7b26\u53f7/, 'symbol'], [/\u5207\u7247/, 'slice ranges'],
  [/\u5bfc\u5165|\u5f15\u5165/, 'import imports'], [/\u5bfc\u51fa/, 'export exports'], [/\u54c8\u5e0c|\u6563\u5217/, 'hash digest'],
  [/\u914d\u7f6e/, 'config configuration'], [/\u7d22\u5f15/, 'index'], [/\u5e8f\u5217\u5316/, 'serialize json'],
  [/\u538b\u7f29|\u7cbe\u7b80/, 'compress compact'], [/\u6062\u590d/, 'resume restore recovery'], [/\u7ed1\u5b9a/, 'bind binding'],
  [/\u91cd\u547d\u540d/, 'rename'], [/\u66ff\u6362/, 'replace replacement'], [/\u6362\u884c/, 'newline eol crlf'],
  [/\u7f29\u8fdb/, 'indent indentation reindent'], [/\u7f16\u7801|\u5b57\u7b26\u96c6/, 'encode encoding'], [/\u8bf7\u6c42\u5934/, 'header headers'],
  [/\u7f16\u8f91/, 'edit editable editor'], [/\u6743\u9650|\u6388\u6743/, 'grant grants authorize'],
  [/\u9690\u85cf/, 'hidden hide'], [/\u53ef\u89c1/, 'visible visibility'], [/\u53ea\u8bfb/, 'readonly'],
  [/\u9aa8\u67b6/, 'skeleton'], [/\u8fb9\u754c/, 'boundary bounds'], [/\u63d2\u5165/, 'insert insertion'],
  [/\u5408\u5e76/, 'merge join'], [/\u4fee\u8865|\u4fee\u590d\u7a0b\u5e8f/, 'repair fix'], [/\u6267\u884c|\u8fd0\u884c/, 'run execute exec runner'],
  [/\u547d\u4ee4/, 'command shell'], [/\u7ec8\u7aef|\u989c\u8272/, 'terminal ansi color console'], [/\u8f6c\u4e49/, 'escape'],
  [/\u901a\u914d\u7b26/, 'glob wildcard'], [/\u6b63\u5219/, 'regex regexp'], [/\u6a21\u7cca/, 'fuzzy approximate'],
  [/\u5339\u914d/, 'match matching'], [/\u5b57\u7b26\u4e32/, 'string text'], [/\u8ddd\u79bb/, 'distance'],
  [/\u4e0a\u4e0b\u6587/, 'context'], [/\u6307\u7eb9/, 'fingerprint'], [/\u9650\u5236|\u4e0a\u9650/, 'limit cap max budget'],
  [/\u4ee4\u724c/, 'token tokens'], [/\u524d\u7f00/, 'prefix prefixes'], [/\u951a\u70b9/, 'anchor anchors'],
  [/\u8bed\u8a00/, 'language lang'], [/\u5934\u6587\u4ef6/, 'header'], [/\u51fd\u6570/, 'function method'],
  [/\u4ee3\u7406/, 'proxy agent'], [/\u5e76\u53d1/, 'concurrent parallel'], [/\u961f\u5217/, 'queue'],
  [/\u63d0\u4ea4/, 'commit'], [/\u4ed3\u5e93/, 'repo repository'], [/\u5206\u652f/, 'branch'],
  [/\u811a\u672c/, 'script'], [/\u534f\u8bae/, 'protocol'], [/\u526f\u672c/, 'replica copy'], [/\u53c2\u6570/, 'param args'],
  [/\u91ca\u653e|\u89e3\u9501/, 'release unlock'], [/\u6dd8\u6c70|\u9a71\u9010/, 'evict prune invalidate'], [/\u6e05\u7a7a|\u5237\u65b0/, 'flush clear'],
  [/\u5907\u4efd/, 'backup'], [/\u51ed\u636e|\u51ed\u8bc1/, 'credential credentials'], [/\u8bbf\u95ee/, 'access'], [/\u62d2\u7edd/, 'denied deny'],
  [/\u89e3\u7801/, 'decode'], [/\u6e05\u5355/, 'manifest'], [/\u8d85\u9650|\u9884\u7b97/, 'budget limit'], [/\u539f\u5b50/, 'atomic'],
  [/\u8c03\u5ea6/, 'schedule scheduling'], [/\u540e\u53f0/, 'background'], [/\u4efb\u52a1/, 'task tasks job'], [/\u6307\u6807/, 'metrics metric'],
  [/\u5f85\u5904\u7406|\u5f85\u63d0\u4ea4/, 'pending'], [/\u5165\u53e3/, 'entry main'], [/\u8c03\u7528\u65b9/, 'caller callers'], [/\u6e90\u4ee3\u7801|\u6e90\u7801/, 'source'],
  [/\u884c\u53f7|\u884c\u5c3e/, 'line number ending'], [/\u8bca\u65ad/, 'diagnostic diagnostics'], [/\u7247\u6bb5/, 'fragment fragments'],
  [/\u4e8b\u52a1/, 'transaction transactions'], [/\u4e2d\u65ad/, 'interrupt interrupted'], [/\u8865\u507f/, 'compensate compensation'],
  [/\u8bfb\u5199|\u8bfb\u53d6/, 'read reader'], [/\u8fc7\u6ee4/, 'filter'], [/\u622a\u65ad/, 'truncate truncated trim'], [/\u6392\u540d|\u6392\u5e8f/, 'rank sort'],
  [/\u6b67\u4e49/, 'ambiguous ambiguity'], [/\u522b\u540d/, 'alias aliases'], [/\u7c7b\u578b/, 'type'], [/\u8303\u56f4|\u533a\u95f4/, 'range ranges'],
  [/\u539f\u59cb/, 'raw original'], [/\u4e25\u683c/, 'strict'], [/\u56de\u590d/, 'reply response'], [/\u670d\u52a1\u7aef|\u670d\u52a1\u5668/, 'server'],
  [/\u69fd\u4f4d/, 'slot slots'], [/\u589e\u91cf/, 'delta deltas'], [/\u6784\u5efa/, 'build'], [/\u8fdb\u5ea6/, 'progress'], [/\u904d\u5386/, 'walk traverse'],
  [/\u5927\u7eb2/, 'outline'], [/\u53c2\u8003/, 'reference'], [/\u53ef\u7f16\u8f91/, 'editable'], [/\u5757/, 'block blocks'], [/\u5f15\u64ce/, 'engine'],
  [/\beacces\b|\beperm\b/i, 'permission denied access'], [/\benoent\b/i, 'missing file'],
  [/\benospc\b/i, 'disk space'], [/\betimedout\b/i, 'timeout deadline'],
  [/\bpermission denied\b/i, 'eacces eperm'], [/\bno such file\b/i, 'enoent missing'],
  [/\bno space left\b/i, 'enospc'], [/\btimed out\b/i, 'timeout etimedout'],
  [/\bdependencies\b/i, 'dependency'], [/\babandoned\b/i, 'stale orphan'], [/\bcleanup\b/i, 'clean unlink'],
  [/\bcredentials?\b/i, 'secret password'], [/\bmask\b/i, 'redact'], [/\bexpired?\b/i, 'stale ttl'],
  [/\blisting\b/i, 'list enumerate walk'], [/\brecursive\b/i, 'walk traverse'], [/\binsertion\b/i, 'insert'],
  [/\bapproved\b/i, 'reviewed approval'], [/\boverwrite\b/i, 'replace'], [/\bpublish\b/i, 'write'],
  [/\beexist\b/i, 'exists'], [/\beconnrefused\b/i, 'connection refused'],
];
// Keep candidate and scoring expressions in sync. A bare call needs a body
// opener to qualify; a CommonJS property needs assignment, not comparison.
const CONTROL_HEAD = /^(?:if|for|while|switch|catch|with|function|await)$/i;
function declarationPattern(names) {
  const alternatives = ids => ids.map(escapeRegexLiteral).join('|');
  const name = names ? alternatives(names) : '[\\w$]+';
  const boundary = names ? '(?:[^a-zA-Z0-9_$]|$)' : '';
  const start = String.raw`(?:^|[;{}])[ \t]*` +
    String.raw`(?:(?:export|default|async|declare|public|private|protected|static|pub|suspend|inline|internal|override|final|virtual)[ \t]+)*`;
  const keyword = String.raw`(?:function|class|interface|const|let|var|type|enum|def|fn|func|fun|val|struct|trait|object|namespace|#define)[* \t]+` +
    String.raw`(?:\([^\n)]{1,80}\)[ \t]+)?(${name})${boundary}`;
  const commonJs = String.raw`(?:module\.)?exports\.(${name})[ \t]*=(?:[^=>]|$)`;
  const type = String.raw`[A-Za-z_$][A-Za-z0-9_$.:<>,\[\]*&?]*`;
  const heads = names ? alternatives(names.filter(s => !CONTROL_HEAD.test(s))) : name;
  const method = heads && String.raw`(?:${type}[ \t]+)?(?:[A-Za-z0-9_$]+::)*(${heads})[ \t]*\([^();{}\r\n]*\)` +
    String.raw`[ \t]*(?:(?:const|override|noexcept|final|:[ \t]*${type})[ \t]*)?(?:\r?\n[ \t]*)?\{`;
  return `${start}(?:${[keyword,commonJs,method].filter(Boolean).join('|')})`;
}
const SEARCH_WORD = /[a-zA-Z0-9_$]+|\p{Script=Han}+/gu;
const SEARCH_DECL = new RegExp(declarationPattern(), 'gm');

function searchText(text) {
  return redactSecrets(text).text.replace(/\[REDACTED(?:_\w+)?\]/gi, ' ');
}

function searchParts(word) {
  return word.replace(/([A-Z])([A-Z][a-z])/g, '$1 $2')
    .replace(/([a-z0-9])([A-Z])/g, '$1 $2').toLowerCase().split(/[ _$-]+/);
}

function searchStem(word) {
  if (word.length < 5 || !/^[a-z]+$/.test(word)) return word;
  if (/i(?:es|ed)$/.test(word)) return word.slice(0, -3) + 'y';
  if (/(?:ss|sh|ch|[xz])es$/.test(word)) return word.slice(0, -2);
  if (word.endsWith('s') && !word.endsWith('ss')) return word.slice(0, -1);
  if (/ing$|ed$/.test(word)) return word.replace(/(?:ing|ed)$/, '').replace(/([bdgmnprt])\1$/, '$1');
  return word.replace(/(?:ally|ly)$/, '');
}

function pathAnchor(key, hint, absolute) {
  if (hint === key) return 10;
  if (absolute && hint.endsWith('/'+key)) return 8 + key.length / (key.length + 1);
  if (!absolute && key.endsWith('/'+hint)) return hint.includes('/') ? 7 : 6;
  return 0;
}

// Hints are compared only with enumerated names. Never resolve a query against the filesystem.
function searchHints(query, files) {
  const paths = new Map(), frames = new Set();
  let truncated = false;
  function frame(name) {
    if (!name || /^(?:anonymous|Object|main|openSync|readFileSync|processTicksAndRejections)$/.test(name)) return;
    if (frames.size >= 12 && !frames.has(name)) truncated = true;
    else frames.add(name);
  }
  function hint(raw) {
    let file = raw.trim().replace(/[,;]$/, '').replace(/^["'`]|["'`]$/g, '').replaceAll('\\', '/');
    if (/^(?:node|https?|data|ftp):/i.test(file) || /(?:^|\/)node_modules\//.test(file)) return;
    const directory = file.includes('/');
    file = file.replace(/^file:\/\/(?:localhost)?/i, '').replace(/^(?:\.\/)+/, '')
      .replace(/(?:#L\d+|:\d+(?::\d+)?)$/, '');
    const suffix = /^(.+\.[\w-]+):([\w$]+)$/.exec(file);
    if (suffix) { file = suffix[1]; frame(suffix[2]); }
    file = file.replace(/["'`]$/, '');
    const absolute = /^(?:[A-Za-z]:)?\//.test(file);
    file = file.replace(/^\/?(?:[A-Za-z]:)?\/+/, '');
    if (!file || file.split('/').some(s => !s || s === '.' || s === '..')) return;
    if (!directory && !/\.[a-z0-9]{1,12}$/i.test(file)) return;
    const key = pathKey(file);
    if (paths.size >= 16 && !paths.has(key)) truncated = true;
    else paths.set(key, absolute);
    return key;
  }
  const multi = query.includes('\n');
  const whole = !multi && hint(query);
  // A sentence ending in a filename is not itself a path. Conversely, don't
  // turn the tail of a real spaced path into a competing basename.
  if (whole && (!/\s/.test(query) || /^(["'`])[^"'`]+\1$/.test(query) ||
      files.some(rel => pathAnchor(pathKey(rel), whole, paths.get(whole))))) {
    return { paths, frames, truncated, wholePath:true };
  }
  paths.clear();
  for (const line of query.split('\n')) {
    const js = /^\s*at (?:async )?(?:[\w$]+\.)*([\w$]+)\s*\(([^)]+)\)/.exec(line);
    const py = /^\s*File "([^"]+)", line \d+(?:, in ([\w$]+))?/.exec(line);
    if (js || py) {
      const filename = js ? js[2] : py[1];
      if (!/^(?:node:|internal\/)|\bnode_modules[/\\]/.test(filename)) {
        hint(filename);
        frame(js ? js[1] : py[2]);
      }
    } else if (/^\s*at [^\n]+:\d+(?::\d+)?$/.test(line)) {
      hint(line.replace(/^\s*at /,''));
    } else if (multi || /\s/.test(line)) {
      for (const part of line.split(/[\s()"'`]+/)) if (/[/\\]|\.[a-z0-9]{1,12}(?::|[,;]?$)/i.test(part)) hint(part);
    }
  }
  return { paths, frames, truncated, wholePath:false };
}

function searchPlan(raw, files) {
  const query = searchText(raw.slice(0, QUERY_LIMIT).toWellFormed()).replace(/\r\n?|\0/g, '\n').trim();
  const hints = searchHints(query, files);
  const { paths, frames } = hints;
  const multi = query.includes('\n');
  const phrase = (multi ? query.split('\n',1)[0] : query).toLowerCase();
  const identifier = !multi && /^[a-z_$][\w$]*$/i.test(query);
  const codeLiteral = !multi && !/\s/.test(query) &&
    (/[*+?^()[\]{}|./\\]/.test(query) || query.startsWith('--'));
  const verbatim = codeLiteral || hints.wholePath;
  const prose = verbatim ? '' : multi ? query.split('\n').filter(line =>
    !/^\s*(?:at |File "|Traceback )/.test(line)).join(' ') : query;
  // Keep technical subjects outside the dictionary, but don't expand a
  // generic request to "check this file" into several unrelated concepts.
  let words = prose.replace(ABSTRACT_CJK, ' ');
  if (!/\p{Script=Han}/u.test(words.replace(GENERIC_CJK, ' '))) words = words.replace(/\p{Script=Han}+/gu,' ');
  const ids = new Set(), terms = new Map();
  let truncated = hints.truncated || raw.length > QUERY_LIMIT;
  let expanded = 0;
  function add(term, group = term, weight = 1) {
    if (term.length < 2 || /^\d+$/.test(term) || (weight === 1 && SEARCH_STOP.has(term))) return;
    const prev = terms.get(term);
    if (prev && prev.weight >= weight) return;
    if (term.length > 96 || (!prev && (terms.size >= 72 || (weight < 1 && expanded >= 48)))) {
      truncated = true;
      return;
    }
    if (weight < 1 && !prev) expanded++;
    terms.set(term,{ term, group, weight });
  }
  function symbol(word) {
    const key = word.toLowerCase();
    add(key);
    if (terms.has(key)) ids.add(key);
  }
  for (const name of frames) symbol(name);
  for (const [word] of words.matchAll(SEARCH_WORD)) {
    if (word.length > 96) { truncated = true; continue; }
    if (identifier || /[a-z][A-Z]|^E[A-Z]{3,}$|[_$]/.test(word)) symbol(word);
    for (const part of searchParts(word)) add(part);
  }
  for (const term of [...terms.keys()]) {
    const stem = searchStem(term);
    if (stem !== term) {
      add(stem, term, 0.8);
      if (/ing$|ed$/.test(term)) add(stem+'e', term, 0.65);
    }
  }
  for (const [rx, aliases] of SEARCH_ALIASES) {
    const hit = rx.exec(words);
    if (!hit) continue;
    const group = hit[0].toLowerCase();
    if (/\p{Script=Han}/u.test(group)) add(group);
    for (const term of aliases.split(' ')) add(term, group, 0.65);
  }
  // Retain native fragments for Chinese comments even outside the dictionary.
  for (const [run] of words.matchAll(/\p{Script=Han}{3,}/gu)) {
    for (let i=0; i<run.length-1; i++) add(run.slice(i,i+2), run, FRAGMENT_WEIGHT);
  }
  const weakProse = !verbatim && !ids.size && !paths.size &&
    ![...terms.keys()].some(t => !WEAK_WORDS.has(t));
  if (weakProse || /^\[?redacted(?:_\w+)?\]?$/i.test(query)) {
    terms.clear();
    ids.clear();
  }
  let literal = null;
  const batches = [];
  if (ids.size) batches.push({ declarations:true, pattern:declarationPattern([...ids]) });
  if (phrase.length >= 2 && (terms.size || (verbatim && /[\p{L}\d]/u.test(phrase)))) {
    let pattern = escapeRegexLiteral(phrase);
    if (!verbatim && /\s/.test(phrase)) {
      if (/^[a-z0-9]/.test(phrase)) pattern = '(?:^|[^a-z0-9])' + pattern;
      if (/[a-z0-9]$/.test(phrase)) pattern += '(?:$|[^a-z0-9])';
    }
    batches.push({ pattern });
    literal = new RegExp(pattern, 'imu');
  }
  // Share a third batch when declaration and literal searches need their own.
  const original = [], aliases = [];
  for (const [term, entry] of terms) (entry.weight === 1 ? original : aliases).push(term);
  const lanes = batches.length === 2 ? [[...original,...aliases]] : [original, aliases];
  for (const lane of lanes) {
    const pattern = lane.map(escapeRegexLiteral).join('|');
    if (pattern && !batches.some(b => b.pattern === pattern)) batches.push({ pattern });
  }
  const compound = !multi && !verbatim && /^[\w -]+$/.test(query) && /[ -]/.test(query)
    ? phrase.replace(/[ _-]/g,'') : '';
  return { phrase, terms, ids, paths, batches, truncated, literal, identifier, compound,
    or: !multi && !verbatim && /\s/.test(query) && terms.size > 1,
    cjk: [...terms.keys()].filter(t => /\p{Script=Han}/u.test(t)) };
}

// Count only query terms. No source text or unbounded per-document vocabulary
// survives into ranking, even for a 2 MiB generated file.
function searchField(text, plan, declarationFile = '') {
  const tf = new Map();
  let length = 0, exact = false, compound = false;
  function count(key) {
    // Keep keys from the query, not substrings backed by a large source buffer.
    const entry = plan.terms.get(key);
    if (entry) tf.set(entry.term, (tf.get(entry.term) || 0) + 1);
  }
  const matches = declarationFile ? declarationMatches(text,SEARCH_DECL,declarationFile) : text.matchAll(SEARCH_WORD);
  for (const match of matches) {
    if (match[3] && CONTROL_HEAD.test(match[3])) continue;
    const word = declarationFile ? match[1] || match[2] || match[3] : match[0];
    length++;
    if (plan.cjk.length && word.charCodeAt(0) > 127) {
      for (const t of plan.cjk) if (word.includes(t)) count(t);
      continue;
    }
    if (word.length > 256) continue;
    const whole = word.toLowerCase();
    if (plan.ids.has(whole)) exact = true;
    if (plan.compound && whole.replace(/_/g,'') === plan.compound) compound = true;
    count(whole);
    if (/[_$]|[a-z0-9][A-Z]|[A-Z]{2}[a-z]/.test(word)) {
      for (const part of searchParts(word)) if (part !== whole) count(part);
    }
  }
  return {tf, length, exact, compound};
}

function pathEvidence(rel, plan) {
  const key = pathKey(rel);
  const field = searchField(rel, plan);
  let anchor = 0;
  for (const [hint, absolute] of plan.paths) {
    anchor = Math.max(anchor, pathAnchor(key, hint, absolute));
  }
  const score = anchor ? anchor*100 : field.exact ? 90 :
    [...field.tf.keys()].reduce((s,t) => s + plan.terms.get(t).weight, 0);
  return { rel, anchor, score, field };
}

function searchDocument(root, item, plan, maxBytes) {
  const abs = resolveInsideWorkspace(root, item.rel);
  assertNotSymlinkTarget(root, abs);
  const bytes = readBoundFile(abs, maxBytes);
  if (isLikelyBinaryBuffer(bytes) || bytes.includes(0)) return null;
  const text = searchText(new TextDecoder('utf-8', { fatal:true }).decode(bytes));
  const symbols = searchField(text, plan, item.rel), body = searchField(text, plan);
  const fields = [item.field, symbols, body];
  const hits = new Set(fields.flatMap(f => [...f.tf.keys()]));
  const literal = !!plan.literal && (plan.identifier ? body.exact : plan.literal.test(text));
  const anchor = item.anchor || (symbols.compound || (plan.identifier && symbols.exact) ? 5 :
    literal ? 4 : symbols.exact ? 3 : body.exact || item.field.exact ? 2 : 0);
  if (!anchor && !hits.size) return null;
  return { rel:item.rel, bytes:bytes.length, anchor, literal, fields, hits, score:0 };
}

function rankSearch(docs, plan) {
  const n = docs.length;
  if (!n) return [];
  const averages = [0,1,2].map(i => docs.reduce((s,d) => s+d.fields[i].length, 0) / n || 1);
  const df = new Map();
  for (const d of docs) for (const t of d.hits) df.set(t, (df.get(t) || 0) + 1);
  let best = 0;
  for (const d of docs) {
    // Saturate fields separately; dozens of repetitions cannot turn prose into
    // a declaration. Synonyms of a single query concept share one vote.
    const groups = new Map();
    for (const t of d.hits) {
      const {group,weight} = plan.terms.get(t);
      const idf = Math.log((n+1) / (df.get(t)+0.5));
      let all = 0, structure = 0;
      for (let i=0; i<3; i++) {
        const {length,tf} = d.fields[i];
        const count = tf.get(t) || 0;
        if (!count) continue;
        const norm = 0.45 + 0.55 * length / averages[i];
        const value = [3,3.5,1][i] * weight * idf * count / (count + 1.2 * norm);
        all += value;
        if (i < 2) structure += value;
      }
      const prev = groups.get(group);
      groups.set(group, {all:Math.max(all,prev?.all || 0), structure:Math.max(structure,prev?.structure || 0)});
    }
    d.bm = 0;
    d.structure = 0;
    for (const g of groups.values()) { d.bm += g.all; d.structure += g.structure; }
    d.groups = groups.size;
    best = Math.max(best,d.bm);
  }
  docs = docs.filter(d => {
    if (d.anchor) return true;
    if (d.bm < best * 0.10) return false;
    if (d.groups > 1) return true;
    const term = d.hits.values().next().value;
    const {weight} = plan.terms.get(term);
    if (d.hits.size === 1 && weight === FRAGMENT_WEIGHT) return false;
    if (plan.identifier && plan.terms.size > 1 && term !== plan.phrase && weight === 1) return false;
    if (WEAK_WORDS.has(term)) return false;
    return d.structure || plan.terms.size < 3 || n < 8 || df.get(term) < n * 0.8;
  });
  // Weighted reciprocal rank fusion; tied evidence receives the same rank.
  for (const [field, weight, k] of [['anchor',2.2,8], ['bm',1,60], ['structure',0.7,40]]) {
    docs.sort((a,b) => b[field] - a[field]);
    let rank;
    docs.forEach((d,i) => {
      if (!i || d[field] !== docs[i-1][field]) rank = i + 1;
      if (d[field] > 0) d.score += weight / (k + rank);
    });
  }
  // An explicit path or verified declaration is not negotiable by rank fusion.
  return docs.sort((a,b) => Math.max(3,b.anchor)-Math.max(3,a.anchor) ||
    b.score-a.score || byPath(a.rel,b.rel));
}

function searchLane(pool) {
  const ordered = pool.sort(byPath);
  if (ordered.length <= SEARCH_DEPTH) return ordered;
  // Keep representatives from both ends when the lexical prefilter is noisy.
  const result = [];
  for (let i=0, j=ordered.length-1; i<=j; i++, j--) {
    result.push(ordered[i]);
    if (j !== i) result.push(ordered[j]);
  }
  return result;
}

async function discoverHybrid(root, listed, query, options, limit, warnings) {
  const plan = searchPlan(query, listed.files);
  const maxBytes = Math.min(2 * 1024 * 1024, resolveMaxSourceFileBytes());
  const { pools, engine } = await discoverPools(root, listed, plan.batches, options, maxBytes);
  const paths = listed.files.map(rel => pathEvidence(rel, plan)).filter(p => p.score)
    .sort((a,b) => b.score - a.score || byPath(a.rel,b.rel)).map(p => p.rel);
  const lanes = [paths, ...pools.map((pool,i) => {
    const lane = searchLane(pool);
    if (plan.batches[i].declarations) lane.sort((a,b) => Number(!!detectLanguage(b))-Number(!!detectLanguage(a)));
    return lane;
  })];
  // Only a distinct 257th name proves that a candidate was lost to this budget.
  const selected = new Set();
  for (let i=0; selected.size <= SEARCH_DEPTH && lanes.some(l => i < l.length); i++) {
    for (const lane of lanes) if (i < lane.length) selected.add(lane[i]);
  }
  const verified = [];
  let examined = 0;
  for (const rel of selected) {
    if (examined === SEARCH_DEPTH) break;
    examined++;
    try {
      const doc = searchDocument(root, pathEvidence(rel, plan), plan, maxBytes);
      if (doc) verified.push(doc);
    } catch { /* Never trust a prefilter hit without a stable, safe snapshot. */ }
  }
  const docs = rankSearch(verified, plan);
  const orFallback = docs.length > 0 && plan.or && !docs.some(d => d.literal || d.anchor >= 6);
  if (orFallback) {
    warnings.push('Literal phrase had 0 hits; matched OR tokens.');
  }
  return {
    files: docs.slice(0,limit).map(d => d.rel), engine, orFallback,
    sizes: new Map(docs.map(d => [d.rel, d.bytes])),
    stats: { listed:listed.files.length, examined, matched:docs.length, list_truncated:listed.truncated,
      search_truncated:plan.truncated || selected.size > SEARCH_DEPTH, result_truncated:docs.length > limit,
      low_confidence:!docs.length, static_only:true },
  };
}

function resolveEditableFileFormat(formatMode, shownLineCount, fallbackFormat = 'selective_hashline') {
  if (formatMode === 'auto') {
    return shownLineCount > HASHLINE_MAX_TARGET_LINES ? 'search_replace' : 'selective_hashline';
  }
  if (isSupportedEditFormat(formatMode)) {
    return formatMode;
  }
  return isSupportedEditFormat(fallbackFormat) ? fallbackFormat : 'selective_hashline';
}

function summarizeEditableFormats(formatsIterable, fallbackFormat = 'selective_hashline') {
  const seen = new Set();
  for (const fmt of formatsIterable) {
    if (isSupportedEditFormat(fmt)) {
      seen.add(fmt);
    }
  }
  if (seen.size === 0) {
    return {
      editFormat: isSupportedEditFormat(fallbackFormat) ? fallbackFormat : 'selective_hashline',
      mixed: false,
    };
  }
  if (seen.size === 1) {
    return {
      editFormat: [...seen][0],
      mixed: false,
    };
  }
  return {
    editFormat: 'search_replace',
    mixed: true,
  };
}

function summarizeRenderedTargetFormats(renderedTargets, fallbackFormat = 'selective_hashline') {
  return summarizeEditableFormats(
    renderedTargets
      .filter((item) => item.tier === 'editable')
      .map((item) => item.editFormat),
    fallbackFormat,
  );
}

function buildMixedFormatWarning(scope = 'bundle') {
  return `Mixed editable formats in ${scope} (selective_hashline and search_replace); root edit_format defaults to "search_replace". Specify edits[].format matching each <file> tag's format attribute.`;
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

// Resolve once: two symbols in one file are not a cross-file task.
function groupTargets(root, targets, scoutGuard, auto = false) {
  const entries = new Map();
  for (const t of targets) {
    const spec = parseNeedSpec(t);
    let abs = resolveInsideWorkspace(root, scoutGuard ? spec.filePath : t);
    const bySymbol = spec.symbol && (!!scoutGuard || !fs.statSync(abs, { throwIfNoEntry: false })?.isFile());
    if (auto && (spec.lineRange || (spec.symbol && !bySymbol))) {
      throw new Error('Ambiguous auto target; use a path and explicit slices for line ranges');
    }
    if (bySymbol && !scoutGuard) abs = resolveInsideWorkspace(root, spec.filePath);
    let entry = entries.get(abs);
    if (!entry) {
      entry = { wholeFile: false, symbols: new Set() };
      entries.set(abs, entry);
    }
    if (bySymbol) entry.symbols.add(spec.symbol);
    else entry.wholeFile = true;
  }
  return entries;
}

function checkTargetScope(root, entries, slices, auto = false) {
  if (!auto && !slices.size) return;
  const paths = new Set();
  let matched = 0;
  for (const [abs, entry] of entries) {
    const rel = toPosixRel(root, abs);
    if (paths.has(pathKey(rel)) || (auto && entry.wholeFile && entry.symbols.size && !slices.has(rel))) {
      throw new Error('Ambiguous target; use one spelling and explicit slices');
    }
    paths.add(pathKey(rel));
    if (slices.has(rel)) matched++;
  }
  if (matched !== slices.size) {
    throw new Error('Each slices key must match an explicit editable target. Copy its full project-relative path without :symbol; use reference_slices for read-only evidence.');
  }
}

// The scout cannot inspect the XML itself. Never silently widen a named
// selection to a whole file or resolve the same path into two different tiers.
function checkScoutSelection(targets, skeletons, slices) {
  const seen = new Map();
  const reject = () => { throw new Error('Invalid scout selection'); };
  if (!targets.length || new Set(targets).size !== targets.length) reject();
  for (const raw of targets) {
    const { filePath, symbol, lineRange } = parseNeedSpec(raw);
    if (!validReferencePath(filePath) || lineRange || symbol?.length > 128) reject();
    const key = pathKey(filePath);
    if (seen.has(key) && (seen.get(key) !== filePath || targets.includes(filePath))) reject();
    seen.set(key, filePath);
  }
  for (const rel of skeletons) {
    if (!validReferencePath(rel) || seen.has(pathKey(rel))) reject();
    seen.set(pathKey(rel), rel);
  }
  for (const rel of Object.keys(slices ?? {})) {
    if (!validReferencePath(rel) || !targets.includes(rel)) reject();
  }
}

function resolveBundlesDirPath(pluginDataDir = '') {
  return path.resolve(path.join(resolvePluginDataDir(pluginDataDir), 'bundles'));
}

export function getBundlesDir(pluginDataDir = '') {
  const dir = resolveBundlesDirPath(pluginDataDir);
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

function xmlAttrUnescape(str) {
  return String(str ?? '').replace(
    /&(?:#(\d+)|#x([0-9a-fA-F]+)|(quot|apos|lt|gt|amp));/g,
    (match, dec, hex, named) => {
      if (dec !== undefined) {
        const cp = Number(dec);
        return Number.isInteger(cp) && cp >= 0 && cp <= 0x10ffff ? String.fromCodePoint(cp) : match;
      }
      if (hex !== undefined) {
        const cp = parseInt(hex, 16);
        return Number.isInteger(cp) && cp >= 0 && cp <= 0x10ffff ? String.fromCodePoint(cp) : match;
      }
      if (named === 'quot') return '"';
      if (named === 'apos') return "'";
      if (named === 'lt') return '<';
      if (named === 'gt') return '>';
      if (named === 'amp') return '&';
      return match;
    },
  );
}

function parseXmlRootStartTag(xmlText, expectedTag, label) {
  const trimmed = String(xmlText ?? '').trim();
  const openMatch = trimmed.match(/^<([A-Za-z_][A-Za-z0-9_.:-]*)(\s(?:[^>"']|"[^"]*"|'[^']*')*)?>/);
  if (!openMatch) {
    throw new Error(`Invalid XML root element in ${label}: expected <${expectedTag}>`);
  }
  const tagName = openMatch[1];
  if (tagName !== expectedTag) {
    throw new Error(`Unexpected XML root <${tagName}> in ${label}: expected <${expectedTag}>`);
  }
  const rawAttrStr = openMatch[2] || '';
  if (rawAttrStr.trim().endsWith('/')) {
    throw new Error(`Invalid self-closing root <${expectedTag}/> in ${label}`);
  }
  const closeTag = `</${expectedTag}>`;
  if (!trimmed.endsWith(closeTag)) {
    throw new Error(`Truncated or mismatched closing tag in ${label}: expected ${closeTag}`);
  }
  const attrs = Object.create(null);
  const attrRe = /\s+([A-Za-z_][A-Za-z0-9_.:-]*)\s*=\s*(?:"([^"]*)"|'([^']*)')/g;
  let lastIndex = 0;
  let m;
  while ((m = attrRe.exec(rawAttrStr)) !== null) {
    if (rawAttrStr.slice(lastIndex, m.index).trim() !== '') {
      throw new Error(`Malformed attribute syntax in <${expectedTag}> of ${label}`);
    }
    const key = m[1];
    if (Object.prototype.hasOwnProperty.call(attrs, key)) {
      throw new Error(`Duplicate attribute "${key}" in <${expectedTag}> of ${label}`);
    }
    attrs[key] = xmlAttrUnescape(m[2] !== undefined ? m[2] : m[3]);
    lastIndex = attrRe.lastIndex;
  }
  if (rawAttrStr.slice(lastIndex).trim() !== '') {
    throw new Error(`Malformed trailing attribute syntax in <${expectedTag}> of ${label}`);
  }
  return attrs;
}

function appendFramedField(chunks, value) {
  const buf = Buffer.from(String(value), 'utf8');
  chunks.push(Buffer.from(`${buf.length}:`, 'ascii'));
  chunks.push(buf);
  chunks.push(Buffer.from('\n', 'ascii'));
}

export function computeContextFingerprint({
  bundleId,
  bundleXmlSha256,
  deltas = [],
  integrityVersion = INTEGRITY_VERSION,
}) {
  if (!Number.isSafeInteger(integrityVersion) || integrityVersion < 1) {
    throw new Error(`Invalid integrity_version: ${integrityVersion}`);
  }
  if (typeof bundleId !== 'string' || !bundleId) {
    throw new Error('Cannot compute context_fingerprint without bundleId');
  }
  if (typeof bundleXmlSha256 !== 'string' || !SHA256_HEX_RE.test(bundleXmlSha256)) {
    throw new Error(`Invalid bundle_xml_sha256 for bundle ${bundleId}`);
  }
  if (!Array.isArray(deltas)) {
    throw new Error(`Invalid deltas array while computing context_fingerprint for ${bundleId}`);
  }

  const chunks = [];
  appendFramedField(chunks, 'oneshot-context-fingerprint');
  appendFramedField(chunks, String(integrityVersion));
  appendFramedField(chunks, String(deltas.length));
  appendFramedField(chunks, 'bundle');
  appendFramedField(chunks, '0');
  appendFramedField(chunks, bundleId);
  appendFramedField(chunks, bundleXmlSha256);

  for (let i = 0; i < deltas.length; i++) {
    const delta = deltas[i];
    const deltaId = delta?.delta_id;
    const deltaXmlSha256 = delta?.xml_sha256;
    if (typeof deltaId !== 'string' || !deltaId) {
      throw new Error(`Invalid delta_id at index ${i} while computing context_fingerprint for ${bundleId}`);
    }
    if (typeof deltaXmlSha256 !== 'string' || !SHA256_HEX_RE.test(deltaXmlSha256)) {
      throw new Error(`Invalid xml_sha256 for delta ${deltaId}`);
    }
    appendFramedField(chunks, 'delta');
    appendFramedField(chunks, String(i + 1));
    appendFramedField(chunks, deltaId);
    appendFramedField(chunks, deltaXmlSha256);
  }

  return sha256Buffer(Buffer.concat(chunks));
}

function readRegularNonSymlinkBuffer(
  filePath,
  label,
  { notFoundMessage = '', allowMissing = false, maxBytes } = {},
) {
  let st;
  try {
    st = fs.lstatSync(filePath);
  } catch (err) {
    if (err && err.code === 'ENOENT') {
      if (allowMissing) return null;
      throw new Error(notFoundMessage || `Missing ${label}: ${filePath}`);
    }
    throw new Error(`Unable to stat ${label}: ${err?.message || err}`);
  }
  if (st.isSymbolicLink()) {
    throw new Error(`Refusing symlink for ${label}: ${filePath}`);
  }
  if (!st.isFile()) {
    throw new Error(`Expected regular file for ${label}: ${filePath}`);
  }
  try {
    return readBoundFile(filePath, maxBytes ?? st.size);
  } catch (err) {
    if (err && (err.code === 'ELOOP' || err.code === 'EMLINK')) {
      throw new Error(`Refusing symlink for ${label}: ${filePath}`);
    }
    if (err && err.code === 'ENOENT') {
      if (allowMissing) return null;
      throw new Error(notFoundMessage || `Missing ${label}: ${filePath}`);
    }
    throw err;
  }
}

function validateOrderedDeltaRecords(baseId, rawDeltas) {
  if (rawDeltas !== undefined && !Array.isArray(rawDeltas)) {
    throw new Error(`Invalid deltas metadata for bundle ${baseId}: expected an array`);
  }
  const existingDeltas = rawDeltas === undefined ? [] : rawDeltas;
  let lastSeq = 0;
  if (existingDeltas.length > 0) {
    const deltaPrefix = `${baseId}-delta-`;
    for (let i = 0; i < existingDeltas.length; i++) {
      if (!Object.prototype.hasOwnProperty.call(existingDeltas, i)) {
        throw new Error(`Invalid delta record at index ${i} for bundle ${baseId}`);
      }
      const record = existingDeltas[i];
      if (
        record === null ||
        typeof record !== 'object' ||
        Array.isArray(record) ||
        !Object.prototype.hasOwnProperty.call(record, 'delta_id') ||
        typeof record.delta_id !== 'string'
      ) {
        throw new Error(`Invalid delta record at index ${i} for bundle ${baseId}`);
      }
      const rawDeltaId = record.delta_id;
      if (!rawDeltaId.startsWith(deltaPrefix)) {
        throw new Error(`Invalid delta_id "${rawDeltaId}" at index ${i} for bundle ${baseId}`);
      }
      const seqStr = rawDeltaId.slice(deltaPrefix.length);
      if (!/^[1-9][0-9]*$/.test(seqStr)) {
        throw new Error(`Invalid delta_id "${rawDeltaId}" at index ${i} for bundle ${baseId}`);
      }
      const seq = Number(seqStr);
      if (!Number.isSafeInteger(seq) || seq < 1 || `${deltaPrefix}${seq}` !== rawDeltaId) {
        throw new Error(`Invalid delta_id "${rawDeltaId}" at index ${i} for bundle ${baseId}`);
      }
      if (seq <= lastSeq) {
        throw new Error(
          `Out-of-order or duplicate delta_id "${rawDeltaId}" at index ${i} for bundle ${baseId}`,
        );
      }
      lastSeq = seq;
    }
  }
  return { deltas: existingDeltas, lastSeq };
}

function isSupportedEditFormat(value) {
  return typeof value === 'string' && SUPPORTED_EDIT_FORMATS.has(value);
}

function assertValidBoundWorkspaceRoot(rawRoot, label, attrName = 'workspace_root') {
  if (typeof rawRoot !== 'string' || rawRoot.trim().length === 0) {
    throw new Error(`Missing or blank ${attrName} in ${label}`);
  }
  if (rawRoot.includes('\0') || !path.isAbsolute(rawRoot)) {
    throw new Error(`Invalid non-absolute ${attrName} "${rawRoot}" in ${label}`);
  }
  return rawRoot;
}

export function validateBundleMainBinding({
  bundleId,
  maxBytes,
  pluginDataDir = '',
  workspaceRoot = null,
  requireWorkspaceOwnership = false,
  checkExplicitWorkspace = false,
  allowMissingLegacyXml = false,
  notFoundMessage = '',
}) {
  const validId = validateBundleId(bundleId);
  const missingBundleMsg = notFoundMessage || `Bundle not found for bundle_id="${validId}"`;
  const bundlesDir = resolveBundlesDirPath(pluginDataDir);

  let dirStat;
  try {
    dirStat = fs.lstatSync(bundlesDir);
  } catch (err) {
    if (err && err.code === 'ENOENT') {
      throw new Error(missingBundleMsg);
    }
    throw new Error(`Unable to stat bundles directory: ${err?.message || err}`);
  }
  if (dirStat.isSymbolicLink() || !dirStat.isDirectory()) {
    throw new Error(`Refusing symlink or non-directory bundles path: ${bundlesDir}`);
  }

  const metaPath = path.join(bundlesDir, `${validId}.meta.json`);
  if (path.dirname(metaPath) !== bundlesDir) {
    throw new Error(`Derived metadata path escapes bundles directory for ${validId}`);
  }
  const metaBuf = readRegularNonSymlinkBuffer(metaPath, `bundle metadata for ${validId}`, {
    maxBytes,
    notFoundMessage: missingBundleMsg,
  });

  let meta;
  try {
    meta = JSON.parse(metaBuf.toString('utf8'));
  } catch (err) {
    throw new Error(`Invalid JSON metadata for bundle ${validId}: ${err?.message || err}`);
  }
  if (!meta || typeof meta !== 'object' || Array.isArray(meta)) {
    throw new Error(`Invalid metadata object for bundle ${validId}`);
  }
  if (meta.bundle_id !== validId) {
    throw new Error(
      `Bundle metadata bundle_id "${meta.bundle_id}" does not match requested bundle_id "${validId}"`,
    );
  }

  const metaWorkspaceRoot = assertValidBoundWorkspaceRoot(
    meta.workspace_root,
    `metadata for bundle ${validId}`,
    'workspace_root',
  );

  if (meta.edit_format !== undefined && !isSupportedEditFormat(meta.edit_format)) {
    throw new Error(`Invalid edit_format "${String(meta.edit_format)}" in metadata for bundle ${validId}`);
  }

  const hasIntegrityVersion = meta.integrity_version !== undefined;
  const hasMainXmlSha = meta.bundle_xml_sha256 !== undefined;
  const hasFingerprint = meta.context_fingerprint !== undefined;
  const isIntegrityTracked = hasIntegrityVersion || hasMainXmlSha || hasFingerprint;

  if (isIntegrityTracked) {
    if (meta.integrity_version !== INTEGRITY_VERSION) {
      throw new Error(
        `Invalid or unsupported integrity_version (${String(meta.integrity_version)}) for bundle ${validId}`,
      );
    }
    if (typeof meta.bundle_xml_sha256 !== 'string' || !SHA256_HEX_RE.test(meta.bundle_xml_sha256)) {
      throw new Error(`Invalid or missing bundle_xml_sha256 for bundle ${validId}`);
    }
    if (typeof meta.context_fingerprint !== 'string' || !SHA256_HEX_RE.test(meta.context_fingerprint)) {
      throw new Error(`Invalid or missing context_fingerprint for bundle ${validId}`);
    }
  }

  const hasAnyDeltaXmlDigest =
    Array.isArray(meta.deltas) &&
    meta.deltas.some((d) => d && typeof d === 'object' && d.xml_sha256 !== undefined);

  // Derive main XML path strictly from validated ID under bundlesDir (never trust meta paths)
  const mainXmlPath = path.join(bundlesDir, `${validId}.xml`);
  if (path.dirname(mainXmlPath) !== bundlesDir) {
    throw new Error(`Derived bundle XML path escapes bundles directory for ${validId}`);
  }
  const allowMissingMainXml =
    Boolean(allowMissingLegacyXml) && !isIntegrityTracked && !hasAnyDeltaXmlDigest;
  const mainXmlBuf = readRegularNonSymlinkBuffer(mainXmlPath, `main bundle XML for ${validId}`, {
    maxBytes,
    allowMissing: allowMissingMainXml,
  });

  let mainXmlText = null;
  let mainAttrs = null;
  let boundWorkspaceRoot = metaWorkspaceRoot;

  if (mainXmlBuf !== null) {
    mainXmlText = mainXmlBuf.toString('utf8');
    mainAttrs = parseXmlRootStartTag(mainXmlText, 'oneshot_bundle', `main bundle XML for ${validId}`);
    if (mainAttrs.bundle_id !== validId) {
      throw new Error(
        `Main bundle XML root bundle_id "${mainAttrs.bundle_id || ''}" does not match "${validId}"`,
      );
    }
    if (
      meta.edit_format &&
      mainAttrs.edit_format !== undefined &&
      meta.edit_format !== mainAttrs.edit_format
    ) {
      throw new Error(
        `Main bundle XML edit_format "${mainAttrs.edit_format}" does not match metadata "${meta.edit_format}" for ${validId}`,
      );
    }
    if (isIntegrityTracked) {
      const actualMainSha = sha256Buffer(mainXmlBuf);
      if (actualMainSha !== meta.bundle_xml_sha256) {
        throw new Error(
          `Main bundle XML integrity check failed for ${validId}: expected sha256 ${meta.bundle_xml_sha256}, got ${actualMainSha}`,
        );
      }
    }
    const xmlWorkspaceRoot = assertValidBoundWorkspaceRoot(
      mainAttrs.workspace,
      `main bundle XML for ${validId}`,
      'workspace',
    );
    if (!sameWorkspaceRoot(metaWorkspaceRoot, xmlWorkspaceRoot)) {
      throw new Error(
        `Bundle ${validId} workspace binding mismatch: metadata workspace_root "${metaWorkspaceRoot}" does not match main XML workspace "${xmlWorkspaceRoot}"`,
      );
    }
    boundWorkspaceRoot = xmlWorkspaceRoot;
  }

  const canonicalWorkspaceRoot = resolveCanonicalWorkspaceRoot(boundWorkspaceRoot);
  if (isIntegrityTracked && path.relative(boundWorkspaceRoot,canonicalWorkspaceRoot) !== '') {
    throw new Error('Canonical bundle workspace moved or redirected; repack from a trusted root');
  }

  if (requireWorkspaceOwnership) {
    if (
      typeof workspaceRoot !== 'string' ||
      workspaceRoot.trim().length === 0 ||
      !sameWorkspaceRoot(workspaceRoot, canonicalWorkspaceRoot)
    ) {
      throw new Error(`Bundle ${validId} does not belong to workspace "${workspaceRoot}"`);
    }
  } else if (checkExplicitWorkspace) {
    if (!sameWorkspaceRoot(workspaceRoot, canonicalWorkspaceRoot)) {
      throw new Error(`Bundle ${validId} does not belong to workspace "${workspaceRoot}"`);
    }
  }

  const mainEditFormat =
    meta.edit_format ||
    (mainAttrs && isSupportedEditFormat(mainAttrs.edit_format)
      ? mainAttrs.edit_format
      : 'selective_hashline');

  return {
    validId,
    meta,
    bundlesDir,
    canonicalWorkspaceRoot,
    mainXmlPath,
    mainXmlPresent: mainXmlBuf !== null,
    mainXmlText,
    mainAttrs,
    mainEditFormat,
    isIntegrityTracked,
  };
}

export function validateBundleChainLocked({
  bundleId,
  maxBytes,
  pluginDataDir = '',
  workspaceRoot = null,
  requireWorkspaceOwnership = false,
  checkExplicitWorkspace = false,
  notFoundMessage = '',
}) {
  const main = validateBundleMainBinding({
    bundleId,
    maxBytes,
    pluginDataDir,
    workspaceRoot,
    requireWorkspaceOwnership,
    checkExplicitWorkspace,
    allowMissingLegacyXml: false,
    notFoundMessage,
  });
  const {
    validId,
    meta,
    bundlesDir,
    canonicalWorkspaceRoot,
    mainXmlPath,
    mainXmlText,
    mainEditFormat,
    isIntegrityTracked,
  } = main;

  const { deltas: existingDeltas, lastSeq } = validateOrderedDeltaRecords(validId, meta.deltas);
  const mainTokenCount = estimateTokens(mainXmlText);
  const validationWarnings = [];
  const deltaPointers = [];
  let sawLegacyDeltaWithDigest = false;

  for (let i = 0; i < existingDeltas.length; i++) {
    const record = existingDeltas[i];
    const deltaId = record.delta_id;
    const deltaXmlPath = path.join(bundlesDir, `${deltaId}.xml`);
    if (path.dirname(deltaXmlPath) !== bundlesDir) {
      throw new Error(`Derived delta XML path escapes bundles directory for ${deltaId}`);
    }
    const deltaXmlBuf = readRegularNonSymlinkBuffer(deltaXmlPath, `delta XML ${deltaId}`, {maxBytes});
    const deltaXmlText = deltaXmlBuf.toString('utf8');
    const deltaAttrs = parseXmlRootStartTag(deltaXmlText, 'oneshot_delta', `delta XML ${deltaId}`);
    if (deltaAttrs.parent_bundle_id !== validId) {
      throw new Error(
        `Delta XML ${deltaId} root parent_bundle_id "${deltaAttrs.parent_bundle_id || ''}" does not match "${validId}"`,
      );
    }
    if (deltaAttrs.delta_id !== deltaId) {
      throw new Error(
        `Delta XML ${deltaId} root delta_id "${deltaAttrs.delta_id || ''}" does not match "${deltaId}"`,
      );
    }

    let deltaEditFormat = null;
    if (record.edit_format !== undefined) {
      if (!isSupportedEditFormat(record.edit_format)) {
        throw new Error(`Invalid edit_format "${String(record.edit_format)}" in delta metadata for ${deltaId}`);
      }
      if (deltaAttrs.edit_format !== undefined && record.edit_format !== deltaAttrs.edit_format) {
        throw new Error(
          `Delta XML edit_format "${deltaAttrs.edit_format}" does not match metadata "${record.edit_format}" for ${deltaId}`,
        );
      }
      deltaEditFormat = record.edit_format;
    } else if (isSupportedEditFormat(deltaAttrs.edit_format)) {
      deltaEditFormat = deltaAttrs.edit_format;
    } else {
      deltaEditFormat = null;
      if (deltaAttrs.edit_format === undefined || deltaAttrs.edit_format.trim() === '') {
        validationWarnings.push(
          `Delta ${deltaId} has no recorded edit_format in metadata and is missing edit_format on its XML root; returning null edit_format.`,
        );
      } else {
        validationWarnings.push(
          `Delta ${deltaId} has no recorded edit_format in metadata and has unsupported XML root edit_format "${deltaAttrs.edit_format}"; returning null edit_format.`,
        );
      }
    }

    const hasDeltaDigest = record.xml_sha256 !== undefined;
    if (isIntegrityTracked) {
      if (!hasDeltaDigest) {
        throw new Error(`Missing xml_sha256 in metadata for delta ${deltaId}`);
      }
      if (typeof record.xml_sha256 !== 'string' || !SHA256_HEX_RE.test(record.xml_sha256)) {
        throw new Error(`Invalid xml_sha256 in metadata for delta ${deltaId}`);
      }
      const actualDeltaSha = sha256Buffer(deltaXmlBuf);
      if (actualDeltaSha !== record.xml_sha256) {
        throw new Error(
          `Delta XML integrity check failed for ${deltaId}: expected sha256 ${record.xml_sha256}, got ${actualDeltaSha}`,
        );
      }
    } else if (hasDeltaDigest) {
      sawLegacyDeltaWithDigest = true;
      if (typeof record.xml_sha256 !== 'string' || !SHA256_HEX_RE.test(record.xml_sha256)) {
        throw new Error(`Invalid xml_sha256 in metadata for delta ${deltaId}`);
      }
      const actualDeltaSha = sha256Buffer(deltaXmlBuf);
      if (actualDeltaSha !== record.xml_sha256) {
        throw new Error(
          `Delta XML integrity check failed for ${deltaId}: expected sha256 ${record.xml_sha256}, got ${actualDeltaSha}`,
        );
      }
    } else if (sawLegacyDeltaWithDigest) {
      throw new Error(
        `Mixed delta integrity metadata at ${deltaId} for bundle ${validId}: delta without xml_sha256 follows a digest-recorded delta`,
      );
    }

    const repair = deltaAttrs.repair_ticket;
    if (repair !== undefined || record.repair_ticket !== undefined || record.repair_sha256 !== undefined) {
      const start = deltaXmlText.indexOf('\n') + 1;
      const head = '  <repair readonly="true"><![CDATA[';
      const tail = ']]></repair>\n</oneshot_delta>\n';
      const payload = deltaXmlText.slice(start+head.length,-tail.length).replaceAll(']]]]><![CDATA[>',']]>');
      if (!isIntegrityTracked || !SHA256_HEX_RE.test(repair || '') || record.repair_ticket !== repair ||
          !Array.isArray(record.files) || record.files.length || Object.keys(record.file_hashes || {}).length ||
          !start || !deltaXmlText.startsWith(head,start) || !deltaXmlText.endsWith(tail) ||
          deltaXmlText.slice(start) !== `  <repair readonly="true">${wrapCdataSafe(payload)}</repair>\n</oneshot_delta>\n` ||
          !payload.startsWith(`<oneshot_repair_delta parent_bundle_id="${validId}" parent_sha256="${meta.bundle_xml_sha256}" version="1">\n`) ||
          !payload.includes(`\n@@REPAIR ${repair}\n`) || record.repair_sha256 !== sha256Text(payload)) {
        throw new Error('Invalid read-only repair delta');
      }
    }
    const deltaTokenCount = estimateTokens(deltaXmlText);

    deltaPointers.push({
      ...(repair ? {repair_ticket: repair} : {}),
      delta_id: deltaId,
      path: deltaXmlPath,
      edit_format: deltaEditFormat,
      token_count: deltaTokenCount,
      xml_sha256: hasDeltaDigest ? record.xml_sha256 : null,
    });
  }

  let integrityStatus;
  let integrityVersion = null;
  let contextFingerprint = null;

  if (isIntegrityTracked) {
    const expectedFingerprint = computeContextFingerprint({
      bundleId: validId,
      bundleXmlSha256: meta.bundle_xml_sha256,
      deltas: existingDeltas,
      integrityVersion: meta.integrity_version,
    });
    if (expectedFingerprint !== meta.context_fingerprint) {
      throw new Error(
        `Context fingerprint mismatch for bundle ${validId}: expected ${meta.context_fingerprint}, got ${expectedFingerprint}`,
      );
    }
    integrityStatus = 'verified';
    integrityVersion = meta.integrity_version;
    contextFingerprint = meta.context_fingerprint;
  } else {
    integrityStatus = 'unverified_legacy';
    validationWarnings.push(
      sawLegacyDeltaWithDigest
        ? `Legacy bundle ${validId} lacks original main bundle XML digest and context_fingerprint (unverified legacy chain; only newly recorded delta XML digests were verified).`
        : `Legacy bundle ${validId} has no recorded XML digests or context_fingerprint (unverified legacy metadata).`,
    );
  }

  const totalTokenCount =
    mainTokenCount + deltaPointers.reduce((acc, d) => acc + d.token_count, 0);

  return {
    meta,
    bundlesDir,
    canonicalWorkspaceRoot,
    mainXmlPath,
    mainEditFormat,
    mainTokenCount,
    mainXmlSha256: isIntegrityTracked ? meta.bundle_xml_sha256 : null,
    existingDeltas,
    lastSeq,
    deltaPointers,
    totalTokenCount,
    isIntegrityTracked,
    integrityStatus,
    integrityVersion,
    contextFingerprint,
    warnings: validationWarnings,
  };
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

const MAX_OUTLINE_ENTRIES = 24;

function isSymbolOutsideRanges(startLine, endLine, ranges) {
  for (const [rangeStart, rangeEnd] of ranges) {
    if (startLine <= rangeEnd && endLine >= rangeStart) {
      return false;
    }
  }
  return true;
}

async function buildSymbolSliceOutline(file, editableRanges) {
  if (!file || !file.rel || typeof file.safeText !== 'string' || file.lineCount <= 0) {
    return null;
  }
  if (!Array.isArray(editableRanges) || editableRanges.length === 0) {
    return null;
  }
  if (findInvalidXml10Char(file.rel)) {
    return null;
  }

  let info;
  try {
    info = await analyzeFileAst(file.safeText, file.rel);
  } catch {
    return null;
  }
  if (!info || !Array.isArray(info.symbols) || info.symbols.length === 0) {
    return null;
  }

  const outside = [];
  for (const sym of info.symbols) {
    if (!sym || typeof sym !== 'object') continue;
    const startLine = Number(sym.startLine);
    const rawEndLine = Number(sym.endLine);
    if (
      !Number.isSafeInteger(startLine) ||
      !Number.isSafeInteger(rawEndLine) ||
      startLine < 1 ||
      rawEndLine < startLine ||
      startLine > file.lineCount ||
      rawEndLine > file.lineCount + 1
    ) {
      continue;
    }
    const endLine = Math.min(file.lineCount, rawEndLine);
    const kind = typeof sym.kind === 'string' ? sym.kind.replace(/\s+/g, ' ').trim() : '';
    // A computed method's AST name can contain an entire expression, even a function body.
    const name = sym.name;
    if (!kind || typeof name !== 'string' || !/^#?[$_\p{ID_Start}][$\p{ID_Continue}]*$/u.test(name)) continue;
    if (!isSymbolOutsideRanges(startLine, endLine, editableRanges)) continue;
    const line = `L${startLine}-${endLine} ${kind} ${name}`;
    if (findInvalidXml10Char(line)) continue;
    outside.push({ startLine, line });
  }

  if (outside.length === 0) {
    return null;
  }

  outside.sort((a, b) => a.startLine - b.startLine);

  const lines = [];
  const seen = new Set();
  for (const entry of outside) {
    if (seen.has(entry.line)) continue;
    seen.add(entry.line);
    lines.push(entry.line);
    if (lines.length >= MAX_OUTLINE_ENTRIES) break;
  }

  if (lines.length === 0) {
    return null;
  }

  return {
    path: file.rel,
    body: lines.join('\n'),
  };
}

function outlineXml(outline) {
  return `  <outline path="${xmlAttrEscape(outline.path)}" readonly="true">${wrapCdataSafe(outline.body)}</outline>\n`;
}

// Selection, permissions and reference prices are already final. Only replace
// a legacy outline if this same path gets at least one complete new record.
async function addNavigation({targets, legacy, symbols, render, limit}) {
  const ordered = [...legacy].sort((a,b) => byPath(a.path,b.path));
  function fit(outlines) {
    const xml = render(outlines);
    return estimateTokens(xml) <= limit ? { xml, outlines } : null;
  }
  const fallback = fit(ordered);
  if (!fallback && !ordered.length) return null;
  const credit = new Map(ordered.map(o => [o.path,estimateTokens(outlineXml(o))]));
  const candidates = targets.filter(t => t.tier === 'editable' && t.rangeAttr && t.editableRanges?.length &&
    !t.file.redacted && !findInvalidXml10Char(t.file.rel) && t.editableRanges.length <= 128)
    .sort((a, b) => byPath(a.file.rel, b.file.rel));
  const queue = [];
  let bytes = 2 * 1024 * 1024;
  for (const {file, editableRanges} of candidates.slice(0, 16)) {
    const ranges = mergeLineRanges(editableRanges);
    if (ranges.length === 1 && ranges[0][0] === 1 && ranges[0][1] === file.lineCount) continue;
    const size = Buffer.byteLength(file.safeText);
    if (size > Math.min(bytes, 1024 * 1024)) continue;
    bytes -= size;
    const path = file.rel;
    const rows = await sliceNavigation(file.safeText, path, ranges, symbols.get(path)).catch(() => []);
    const turns = new Map();
    rows.forEach((row,i) => {
      const cheaper = i === 0 && credit.has(path) &&
        estimateTokens(outlineXml({path,body:row.text})) < credit.get(path);
      const turn = turns.get(row.priority) ?? 0;
      turns.set(row.priority, turn + 1);
      queue.push({...row,path,turn,cheaper});
    });
  }
  if (!queue.length) return fallback;
  // Apply all cost-saving replacements before the growing prefix. A file
  // with only outside records may still fund another file's focus evidence.
  queue.sort((a,b) => Number(b.cheaper) - Number(a.cheaper) ||
    a.priority - b.priority || a.turn - b.turn || byPath(a.path,b.path));
  function assemble(count, compact = false) {
    const grouped = new Map();
    for (const row of queue.slice(0,count)) {
      if (!grouped.has(row.path)) grouped.set(row.path, []);
      grouped.get(row.path).push(row);
    }
    const result = new Map(ordered.map(o => [o.path,o]));
    for (const [path,rows] of grouped) {
      rows.sort((a,b) => a.category - b.category || a.start - b.start || byPath(a.text,b.text));
      const body = rows.map(r => compact && r.short ? r.short : r.text).join('\n');
      result.set(path,{path,body});
    }
    return fit([...result.values()].sort((a,b) => byPath(a.path,b.path)));
  }
  // At most 16 x 32 records. Only the full serialization decides acceptance.
  const all = assemble(queue.length);
  if (all) return all;
  let best = fallback, lo = queue.filter(r => r.cheaper).length, hi = queue.length - 1;
  if (lo > 0) {
    best = assemble(lo);
    if (!best) return fallback;
  }
  while (lo < hi) {
    const mid = Math.ceil((lo + hi) / 2);
    const candidate = assemble(mid);
    if (candidate) { lo = mid; best = candidate; }
    else hi = mid - 1;
  }
  if (!lo && queue[0].short) {
    const compact = assemble(1,true);
    if (compact) return compact;
  }
  return best;
}

function buildBundleXml({
  bundleId,
  workspaceRoot,
  editFormat,
  mixedFormats = false,
  tokenBudget,
  repoMapText,
  renderedTargets,
  renderedSkeletons,
  renderedOutlines = [],
  coverage = '',
}) {
  const xmlFiles = [];
  for (const item of renderedTargets) {
    const itemFormat = item.editFormat || editFormat;
    const formatAttr = item.tier === 'editable' ? ` format="${xmlAttrEscape(itemFormat)}"` : '';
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

  const outlineBlock = renderedOutlines.map(outlineXml).join('');

  const mixedAttr = mixedFormats ? ' mixed_formats="true"' : '';

  return (
    `<oneshot_bundle bundle_id="${xmlAttrEscape(bundleId)}" workspace="${xmlAttrEscape(workspaceRoot)}" edit_format="${xmlAttrEscape(editFormat)}" token_budget="${tokenBudget}"${mixedAttr}>\n` +
    repoMapBlock +
    outlineBlock +
    `  <files>\n` +
    xmlFiles.join('\n') +
    `\n  </files>\n` +
    (coverage ? `  <coverage readonly="true">${wrapCdataSafe(coverage)}</coverage>\n` : '') +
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

// Internal entry point only. No MCP field, arbitrary XML path or extra file grant.
export function appendRepairDelta({workspace, data, id, pin}, ticket, xml) {
  if (!SHA256_HEX_RE.test(ticket) || !SHA256_HEX_RE.test(pin) || typeof xml !== 'string' ||
      !xml.startsWith(`<oneshot_repair_delta parent_bundle_id="${id}" parent_sha256="${pin}" version="1">\n`) ||
      !xml.includes(`\n@@REPAIR ${ticket}\n`) || estimateTokens(xml) > 3500 || redactSecrets(xml).redacted) {
    throw new Error('Invalid repair context');
  }
  return packContext({mode:'append_delta', workspace_root:workspace, plugin_data_dir:data,
    append_to_bundle_id:id, [REPAIR]:{ticket, xml, pin}});
}

// The guard is supplied by the fixed scout process, never by tool arguments.
export async function packContext(params = {}, { scoutGuard } = {}) {
  const safeParams = params && typeof params === 'object' ? params : {};
  if (scoutGuard && (!['discover', 'pack'].includes(safeParams.mode) || safeParams.append_to_bundle_id !== undefined)) {
    throw new Error('Invalid scout mode');
  }
  if (safeParams.mode === 'resume') {
    const disallowedKeys = Object.keys(safeParams).filter(
      (k) => safeParams[k] !== undefined && !RESUME_ALLOWED_PARAMS.has(k),
    );
    if (disallowedKeys.length > 0) {
      throw new Error(
        `Mode "resume" only accepts mode, bundle_id, and optional workspace_root; disallowed parameter(s): ${disallowedKeys.join(', ')}`,
      );
    }
    if (typeof safeParams.bundle_id !== 'string' || !safeParams.bundle_id.trim()) {
      throw new Error('Mode "resume" requires a valid bundle_id');
    }
    if (safeParams.workspace_root !== undefined && typeof safeParams.workspace_root !== 'string') {
      throw new Error('Mode "resume" requires workspace_root to be a string when provided');
    }
    const bundleId = validateBundleId(safeParams.bundle_id);
    const pluginDataDir = resolvePluginDataDir(safeParams.plugin_data_dir);
    const hasExplicitResumeWorkspace =
      typeof safeParams.workspace_root === 'string' && safeParams.workspace_root.trim().length > 0;
    const requestedWorkspace = hasExplicitResumeWorkspace
      ? safeParams.workspace_root
      : resolveCanonicalWorkspaceRoot();

    return await withLocks(
      [makeBundleLockKey(pluginDataDir, bundleId)],
      async () => {
        const validated = validateBundleChainLocked({
          bundleId,
          maxBytes: safeParams[BOUNDED_RESUME] ? 4 * 1024 * 1024 : undefined,
          pluginDataDir,
          workspaceRoot: requestedWorkspace,
          requireWorkspaceOwnership: true,
          checkExplicitWorkspace: true,
          notFoundMessage: `Bundle not found for bundle_id="${bundleId}"`,
        });

        return {
          mode: 'resume',
          bundle_id: bundleId,
          workspace_root: validated.canonicalWorkspaceRoot,
          bundle_path: validated.mainXmlPath,
          edit_format: validated.mainEditFormat,
          token_count: validated.mainTokenCount,
          bundle: {
            bundle_id: bundleId,
            path: validated.mainXmlPath,
            edit_format: validated.mainEditFormat,
            token_count: validated.mainTokenCount,
            xml_sha256: validated.mainXmlSha256,
          },
          deltas: validated.deltaPointers,
          total_token_count: validated.totalTokenCount,
          integrity_version: validated.integrityVersion,
          integrity_status: validated.integrityStatus,
          context_fingerprint: validated.contextFingerprint,
          warnings: validated.warnings,
        };
      },
      { pluginDataDir },
    );
  }

  if (safeParams.bundle_id !== undefined) {
    throw new Error(
      'Parameter "bundle_id" is only supported when mode is "resume" (use "append_to_bundle_id" for append_delta).',
    );
  }

  const hasExplicitWorkspace =
    params.workspace_root !== undefined &&
    params.workspace_root !== null &&
    String(params.workspace_root).trim() !== '';
  const displayWorkspaceRoot = resolveWorkspaceRoot(params.workspace_root);
  const canonicalWorkspaceRoot = resolveCanonicalWorkspaceRoot(params.workspace_root);
  const mode = params.append_to_bundle_id
    ? 'append_delta'
    : (params.mode || (params.targets?.length ? 'pack' : 'discover'));
  let auto, targetEntries, slicesMap;
  if (params.strategy !== undefined || params.task !== undefined) {
    if (scoutGuard) throw new Error('Auto selection is editor only');
    if (mode === 'pack') {
      targetEntries = groupTargets(canonicalWorkspaceRoot, Array.isArray(params.targets) ? params.targets : [], null, true);
      slicesMap = normalizeSlicesMap(canonicalWorkspaceRoot, params.slices, true);
      checkTargetScope(canonicalWorkspaceRoot, targetEntries, slicesMap, true);
    }
    auto = autoOptions(params, mode, targetEntries, slicesMap);
    params = auto.options;
  }
  if (params.include_navigation !== undefined && (mode !== 'pack' ||
      params.append_to_bundle_id !== undefined || typeof params.include_navigation !== 'boolean')) {
    throw new Error('include_navigation requires a boolean in pack mode');
  }
  if (params.reference_slices !== undefined && (mode !== 'pack' || params.append_to_bundle_id !== undefined)) {
    rejectReference('MODE');
  }
  const mentions = contractOptions(params, mode);
  const { include_test_contracts: withTests = false, test_hint: hint } = params;
  if (params.include_test_contracts !== undefined || hint !== undefined) {
    if (mode !== 'pack' || params.append_to_bundle_id !== undefined || typeof withTests !== 'boolean') {
      throw new Error('include_test_contracts requires a boolean in pack mode');
    }
    if (hint !== undefined && (!withTests || typeof hint !== 'string' || !hint.trim() ||
        hint.length > 160 || !hint.isWellFormed() || /[\p{Cc}\u2028\u2029]/u.test(hint))) {
      throw Object.assign(new Error('Invalid test_hint or missing include_test_contracts'), { code: 'TEST_CONTRACT_HINT' });
    }
  }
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
  const graphOptions = {
    cacheDir: !scoutGuard && process.env.ONESHOT_REPO_CACHE === '1' ? pluginDataDir : undefined,
    gitHints: !scoutGuard && process.env.ONESHOT_GIT_HINTS === '1',
    include, exclude,
  };
  const warnings = [];

  // ---------------------------------------------------------------------------
  // MODE 1: DISCOVER (0-Token ripgrep pre-filter + PageRank Repo Map)
  // ---------------------------------------------------------------------------
  if (mode === 'discover') {
    if (params.slices !== undefined) throw new Error('Use slices with pack targets or explicit Delta files, not discover.');
    const requested = Number(params.max_discover);
    const maxDiscover = Number.isSafeInteger(requested) && requested > 0 ? requested : 40;
    const includeRepoMap = shouldIncludeRepoMap(params);
    const queryStr = String(params.query || '').trim();
    const queriesArr = Array.isArray(params.queries) ? params.queries.map(q => String(q || '').trim()).filter(Boolean) : [];
    const hasQuery = Boolean(queryStr || queriesArr.length);

    let searchRes;
    let listed;

    if (queriesArr.length > 0) {
      searchRes = await searchFilesMatchingAny(workspaceRoot, queriesArr, {
        include,
        exclude,
        maxFiles: maxDiscover,
      });
    } else if (queryStr && !params.regex) {
      listed = await graphWindow(workspaceRoot, include, exclude);
      searchRes = await discoverHybrid(canonicalWorkspaceRoot, listed, queryStr, graphOptions, maxDiscover, warnings);
    } else if (queryStr) {
      searchRes = await searchFilesWithMatches(workspaceRoot, queryStr, {
        include,
        exclude,
        maxFiles: maxDiscover,
        regex: Boolean(params.regex),
      });
    } else {
      const maxFiles = includeRepoMap ? Math.max(maxDiscover, GRAPH_PATH_LIMIT) : maxDiscover;
      const result = await listWorkspaceFiles(workspaceRoot, { include, exclude, maxFiles });
      searchRes = { files: result.files.slice(0, maxDiscover), engine: result.engine };
      if (includeRepoMap) {
        listed = result.files.length > GRAPH_PATH_LIMIT
          ? { files: result.files.slice(0, GRAPH_PATH_LIMIT), truncated: true } : result;
      }
    }

    let graph = null;
    let repoMap = { text: '', tokenCount: 0 };
    if (includeRepoMap) {
      listed ??= await graphWindow(workspaceRoot, include, exclude);
      graph = await buildDependencyGraphAndRepoMap(workspaceRoot, listed.files, {
        ...graphOptions, maxAnalyzeFiles: 250,
        seedFiles: hasQuery ? searchRes.files.slice(0, 12) : [],
      });
      repoMap = graph.formatRepoMap({
        maxTokens: 1400,
        priorityFiles: hasQuery ? searchRes.files.slice(0, 20) : [],
      });
    }

    const candidates = searchRes.files.map((rel) => {
      const abs = path.join(workspaceRoot, rel);
      let bytes = 0;
      try {
        bytes = searchRes.sizes?.get(rel) ?? fs.statSync(abs).size;
      } catch {}
      return {
        path: rel,
        language: detectLanguage(rel),
        est_tokens: Math.ceil(bytes / 3.6),
        rank: Number((graph?.ranks.get(rel) || 0).toFixed(4)),
      };
    });

    if (auto && hasQuery) {
      const stats = searchRes.stats;
      if (!candidates.length || stats?.low_confidence || searchRes.orFallback) {
        warnings.push('Low confidence: retry discover with another symbol, filename or narrower scope before packing.');
      } else if (stats?.list_truncated || stats?.search_truncated || stats?.result_truncated) {
        warnings.push('Truncated search: refine discover or check likely paths; results do not prove absence.');
      }
    }
    return {
      mode: 'discover',
      ...(searchRes.stats && { search_stats:searchRes.stats }),
      ...(graph && { coverage: graphCoverage(listed, graph) }),
      workspace_root: workspaceRoot,
      search_engine: searchRes.engine,
      matched_count: candidates.length,
      candidates,
      repo_map: repoMap.text,
      repo_map_tokens: repoMap.tokenCount,
      warnings,
    };
  }

  const maxBytes = resolveMaxSourceFileBytes(params.max_file_bytes);

  // ---------------------------------------------------------------------------
  // MODE 3: APPEND_DELTA (Serialized, Immutable-Baseline, Workspace-Checked, Hard-Cap-Enforced)
  // ---------------------------------------------------------------------------
  if (mode === 'append_delta') {
    const baseId = validateBundleId(params.append_to_bundle_id);

    return await withLocks(
      [makeBundleLockKey(pluginDataDir, baseId)],
      async () => {
        const validated = validateBundleChainLocked({
          bundleId: baseId,
          pluginDataDir,
          workspaceRoot: hasExplicitWorkspace ? params.workspace_root : null,
          requireWorkspaceOwnership: false,
          checkExplicitWorkspace: hasExplicitWorkspace,
          notFoundMessage: `Base bundle not found for append_to_bundle_id="${baseId}"`,
        });
        const { meta, bundlesDir, existingDeltas, lastSeq } = validated;
        const repair = params[REPAIR];
        if (repair) {
          if (!validated.isIntegrityTracked || validated.mainXmlSha256 !== repair.pin ||
              validated.deltaPointers.some(d => !d.repair_ticket)) throw new Error('Repack before repair');
          const prior = validated.deltaPointers.find(d => d.repair_ticket === repair.ticket);
          if (prior) {
            if (sha256Text(repair.xml) !== existingDeltas.find(d => d.delta_id === prior.delta_id).repair_sha256) {
              throw new Error('Repair ticket conflict');
            }
            return {...prior, bundle_path:prior.path, context_fingerprint:validated.contextFingerprint};
          }
        }
        warnings.push(...validated.warnings);

        const effectiveHardCap = resolveEffectiveHardCapTokens(params.hard_cap_tokens, meta.hard_cap_tokens);
        const effectiveSoftWarn = Math.min(
          Number(params.soft_warn_tokens) > 0
            ? Math.floor(Number(params.soft_warn_tokens))
            : (Number(meta.soft_warn_tokens) > 0 ? Math.floor(Number(meta.soft_warn_tokens)) : DEFAULT_SOFT_WARN_TOKENS),
          effectiveHardCap,
        );

        const baseWorkspace = validated.canonicalWorkspaceRoot;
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
        const inheritedEditFormat = validated.mainEditFormat === 'search_replace' ? 'search_replace' : 'selective_hashline';
        const formatMode =
          params.format === 'auto'
            ? 'auto'
            : (isSupportedEditFormat(params.format) ? params.format : inheritedEditFormat);
        const fallbackEditFormat = isSupportedEditFormat(formatMode) ? formatMode : inheritedEditFormat;

        const deltaXmlParts = [];
        if (repair) deltaXmlParts.push(`  <repair readonly="true">${wrapCdataSafe(repair.xml)}</repair>`);
        const addedFiles = [];
        const emittedEditableFormats = new Set();
        const deltaFileHashes = {};
        const slicesMap = normalizeSlicesMap(baseWorkspace, params.slices);
        const unmatched = new Set(slicesMap.keys());
        let largestAdded = null;

        for (const item of requestedItems) {
          const spec = item.parseQualifier
            ? parseNeedSpec(item.rawSpec)
            : { filePath: String(item.rawSpec ?? ''), lineRange: null, symbol: null };
          const itemTier = item.tier;
          const readRes = readSafeSourceFile(baseWorkspace, spec.filePath, ig, {
            rejectSymlinks: itemTier === 'editable', maxBytes,
          });
          if (!readRes.ok) {
            warnings.push(readRes.warning);
            continue;
          }
          if (readRes.redacted) {
            warnings.push(`Redacted secrets in ${readRes.rel} (lines: ${readRes.redactedLines.join(',')})`);
          }
          deltaFileHashes[readRes.rel] = readRes.sha256;

          let ranges = slicesMap.get(readRes.rel) || null;
          checkSliceBounds(readRes, ranges, false, warnings);
          unmatched.delete(readRes.rel);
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
          let itemEditFormat = null;
          if (ranges && ranges.length > 0) {
            const sliced = sliceTextByRanges(readRes.safeText, ranges);
            if (sliced.length === 0) {
              throw new Error(
                `Requested slice range(s) [${formatRequestedRanges(ranges)}] for "${readRes.rel}" are out of bounds (file has ${readRes.lineCount} line(s)).`,
              );
            }
            if (itemTier === 'editable') {
              itemEditFormat = resolveEditableFileFormat(
                formatMode,
                countSlicedLines(sliced),
                fallbackEditFormat,
              );
              emittedEditableFormats.add(itemEditFormat);
            }
            bodyContent = sliced
              .map((seg) =>
                itemTier === 'editable' && itemEditFormat === 'selective_hashline'
                  ? encodeSelectiveHashlineLines(seg.lines, seg.startLine)
                  : seg.text,
              )
              .join('\n// ... [slice gap] ...\n');
            rangeAttr = ` ranges="${sliced.map((s) => `${s.startLine}-${s.endLine}`).join(',')}"`;
          } else if (itemTier === 'skeleton') {
            const folded = await foldToSkeleton(readRes.safeText, readRes.rel);
            bodyContent = folded.text;
            foldedAttr = ` folded_bodies="${folded.foldedCount}"`;
          } else {
            itemEditFormat = resolveEditableFileFormat(formatMode, readRes.lineCount, fallbackEditFormat);
            emittedEditableFormats.add(itemEditFormat);
            if (itemEditFormat === 'selective_hashline') {
              bodyContent = encodeSelectiveHashline(readRes.safeText, 1);
            }
          }

          const bodyTokens = estimateTokens(bodyContent);
          if (!largestAdded || bodyTokens > largestAdded.tokens) {
            largestAdded = { rel: readRes.rel, lineCount: readRes.lineCount, tokens: bodyTokens };
          }

          const formatAttr = itemTier === 'editable' ? ` format="${xmlAttrEscape(itemEditFormat)}"` : '';
          const redactedAttr = readRes.redacted ? ` redacted_lines="${readRes.redactedLines.join(',')}"` : '';
          deltaXmlParts.push(
            `  <file path="${xmlAttrEscape(readRes.rel)}" tier="${itemTier}" sha256="${readRes.sha256}" total_lines="${readRes.lineCount}"${formatAttr}${foldedAttr}${rangeAttr}${redactedAttr}>${wrapCdataSafe(bodyContent)}</file>`,
          );
          addedFiles.push(readRes.rel);
        }
        if (unmatched.size) {
          throw new Error('Each slices key must match an available Delta file. Copy its full project-relative path without the qualifier.');
        }

        let nextSeq = 1;
        if (existingDeltas.length > 0) {
          if (lastSeq >= Number.MAX_SAFE_INTEGER) {
            throw new Error(`Delta sequence overflow for bundle ${baseId}`);
          }
          nextSeq = lastSeq + 1;
        }
        while (fs.existsSync(path.join(bundlesDir, `${baseId}-delta-${nextSeq}.xml`))) {
          if (nextSeq >= Number.MAX_SAFE_INTEGER) {
            throw new Error(`Delta sequence overflow for bundle ${baseId}`);
          }
          nextSeq++;
        }

        const { editFormat, mixed: mixedFormats } = summarizeEditableFormats(
          emittedEditableFormats,
          fallbackEditFormat,
        );
        const mixedAttr = mixedFormats ? ' mixed_formats="true"' : '';
        const deltaId = `${baseId}-delta-${nextSeq}`;
        const deltaPath = path.join(bundlesDir, `${deltaId}.xml`);
        const repairAttr = repair ? ` repair_ticket="${repair.ticket}"` : '';
        const deltaXml =
          `<oneshot_delta parent_bundle_id="${xmlAttrEscape(baseId)}" delta_id="${xmlAttrEscape(deltaId)}" edit_format="${xmlAttrEscape(editFormat)}"${mixedAttr}${repairAttr}>\n` +
          deltaXmlParts.join('\n') +
          `\n</oneshot_delta>\n`;

        const deltaTokens = estimateTokens(deltaXml);
        const currentCumulativeTokens = validated.totalTokenCount;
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

        if (mixedFormats) {
          warnings.push(buildMixedFormatWarning('delta'));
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
        const deltaXmlBuffer = Buffer.from(deltaXml, 'utf8');
        const deltaXmlSha256 = sha256Buffer(deltaXmlBuffer);
        const newDeltaRecord = {
          ...(repair ? {repair_ticket:repair.ticket, repair_sha256:sha256Text(repair.xml)} : {}),
          delta_id: deltaId,
          path: deltaPath,
          edit_format: editFormat,
          files: addedFiles,
          file_hashes: deltaFileHashes,
          xml_sha256: deltaXmlSha256,
          token_count: deltaTokens,
          created_at: new Date().toISOString(),
        };
        const nextDeltas = [...existingDeltas, newDeltaRecord];
        const nextContextFingerprint = validated.isIntegrityTracked
          ? computeContextFingerprint({
              bundleId: baseId,
              bundleXmlSha256: meta.bundle_xml_sha256,
              deltas: nextDeltas,
              integrityVersion: meta.integrity_version,
            })
          : null;

        atomicWriteBuffer(deltaPath, deltaXmlBuffer, { exclusive: true });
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
          meta.deltas = nextDeltas;
          if (validated.isIntegrityTracked) {
            meta.context_fingerprint = nextContextFingerprint;
          }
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
          xml_sha256: deltaXmlSha256,
          context_fingerprint: nextContextFingerprint,
          integrity_status: validated.integrityStatus,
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
  const rawTargets = Array.isArray(params.targets) ? params.targets : [];
  const rawSkeletons = Array.isArray(params.skeletons) ? params.skeletons : [];
  if (scoutGuard) checkScoutSelection(rawTargets, rawSkeletons, params.slices);
  if (!auto) {
    targetEntries = groupTargets(workspaceRoot, rawTargets, scoutGuard);
    slicesMap = normalizeSlicesMap(workspaceRoot, params.slices);
    checkTargetScope(workspaceRoot, targetEntries, slicesMap);
  }

  const refs = params.reference_slices === undefined ? null :
    prepareReferences(workspaceRoot, parseReferences(params.reference_slices), targetEntries, rawSkeletons, ig, maxBytes);
  const targetFiles = [];
  const targetSeen = new Set();
  const symbolSlicedFiles = new Set();
  const navigationSymbols = new Map();
  for (const [abs, { wholeFile, symbols }] of targetEntries) {
    const readRes = readSafeSourceFile(workspaceRoot, abs, ig, { rejectSymlinks: true, maxBytes });
    if (!readRes.ok) {
      if (auto) throw new Error('Auto target unavailable; confirm the selected paths before packing');
      if (slicesMap.has(readRes.rel)) throw new Error('Unavailable slices target; confirm the selected file before packing.');
      warnings.push(readRes.warning);
      continue;
    }
    checkSliceBounds(readRes, slicesMap.get(readRes.rel), Boolean(auto || scoutGuard), warnings);
    if (!slicesMap.has(readRes.rel) && !wholeFile) {
      const ranges = [];
      const matched = params.include_navigation ? new Set() : null;
      const kotlinMatches = (mentions || withTests) && KT_EXT.test(readRes.rel) ? new Map() : null;
      if (kotlinMatches) targetEntries.get(abs).kotlinMatches = kotlinMatches;
      const exact = auto && await exactSymbolMatches(readRes.safeText, readRes.rel, symbols);
      if (auto && !exact) throw new Error('Auto needs unique declarations; refine discover or supply explicit slices');
      for (const symbol of symbols) {
        const decl = exact && exact.get(symbol);
        if (auto) kotlinMatches?.set(symbol, decl);
        const found = auto ? [decl.startLine, decl.endLine] :
          await findSymbolLineRange(readRes.safeText, readRes.rel, symbol, kotlinMatches);
        const range = normalizeExplicitRange(found, readRes.lineCount);
        if (range) { ranges.push(range); matched?.add(symbol); }
        else warnings.push(`Symbol "${symbol}" not found in ${readRes.rel}; skipped.`);
      }
      if (auto && ranges.length !== symbols.size) throw new Error('Incomplete auto scope; supply explicit slices');
      if (scoutGuard && ranges.length !== symbols.size) throw new Error('Missing scout symbol');
      if (!ranges.length) continue;
      slicesMap.set(readRes.rel, mergeLineRanges(ranges));
      symbolSlicedFiles.add(readRes.rel);
      if (matched) navigationSymbols.set(readRes.rel, matched);
    }
    targetSeen.add(readRes.rel);
    if (readRes.redacted) {
      warnings.push(`Redacted secrets in ${readRes.rel} (lines: ${readRes.redactedLines.join(',')})`);
    }
    if (withTests && KT_EXT.test(readRes.rel) && !kotlinTest(readRes.rel)) {
      let parsed;
      targetEntries.get(abs).kotlinFacts = () => parsed ??=
        kotlinContractIndex(splitLogicalLines(readRes.safeText), readRes.rel, true).catch(() => null);
    }
    targetFiles.push(readRes);
  }

  const includeRepoMap = shouldIncludeRepoMap(params);
  let graph = null;
  let autoDeps = [];
  // The graph reads root alias configs independently of its file list.
  const reservedConfig = refs && ['tsconfig.json', 'jsconfig.json'].some(p => refs.excluded.has(p));
  const needGraph = !reservedConfig && (params.auto_deps !== false || includeRepoMap);
  const listed = needGraph ? await graphWindow(workspaceRoot, include, exclude)
    : withTests || mentions ? await listWorkspaceFiles(workspaceRoot, { include, exclude, maxFiles: 2500 }) : null;
  const excluded = new Set(refs?.excluded.keys());
  const testPaths = [], kotlinPaths = [];
  const isolateKotlin = withTests && [...targetEntries.keys()].some(abs => KT_EXT.test(abs));
  const testPath = isolateKotlin ? rel => isTestPath(rel) || kotlinTest(rel) : isTestPath;
  const reserved = new Set();
  if (withTests || mentions) {
    function reserve(abs) {
      reserved.add(pathKey(toPosixRel(workspaceRoot, abs)));
      try { reserved.add(pathKey(toPosixRel(workspaceRoot, fs.realpathSync(abs)))); } catch {}
    }
    for (const abs of targetEntries.keys()) reserve(abs);
    for (const name of rawSkeletons) reserve(resolveInsideWorkspace(workspaceRoot, name));
    const editable = new Set(targetFiles.map(f => pathKey(f.rel)));
    // Partition before the scan cap: even unselected or failed tests cannot re-enter via the graph.
    for (const rel of listed.files.filter(testPath).sort()) {
      const key = pathKey(rel);
      if (editable.has(key)) continue;
      if (withTests && !excluded.has(key) && !reserved.has(key) && validReferencePath(rel)) {
        (kotlinTest(rel) ? kotlinPaths : testPaths).push(rel);
      }
      excluded.add(key);
    }
  }
  const contracts = mentions ? await collectSourceContracts({
    root: workspaceRoot, paths: listed.files, targetFiles, slices: slicesMap, symbols: symbolSlicedFiles,
    entries: targetEntries, mentions, reserved, excluded, ig, maxBytes,
  }) : null;
  if (needGraph) {
    // A workspace-wide text search would read protected files even if its hits were filtered.
    const isolated = Boolean(refs || withTests || contracts);
    const candidates = isolated ? listed.files.filter(p => !excluded.has(pathKey(p))) : listed.files;
    graph = await buildDependencyGraphAndRepoMap(workspaceRoot, candidates, {
      ...graphOptions, maxAnalyzeFiles: 260, allowReverseSearch: !isolated,
      isTestPath: isolateKotlin || contracts?.withKotlin ? rel=>isTestPath(rel) || kotlinTest(rel) : isTestPath,
      snapshots: contracts?.snapshots ?? new Map(targetFiles.map(f => [f.rel, f])),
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
    if (refs?.excluded.has(pathKey(s)) || (withTests && testPath(s) && !rawSkeletons.includes(s))) continue;
    if (contracts && !rawSkeletons.includes(s) && excluded.has(pathKey(s))) continue;
    const readRes = contracts?.snapshots.get(s) ?? readSafeSourceFile(workspaceRoot, s, ig, {
      rejectSymlinks: !!scoutGuard || !!refs || ((withTests || !!contracts) && !rawSkeletons.includes(s)), maxBytes,
    });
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

  const formatMode = params.format || 'auto';
  const fallbackEditFormat = isSupportedEditFormat(formatMode) ? formatMode : 'selective_hashline';

  // Render Tier 1 editable entries (F06: encode sliced logical lines directly so trailing blank lines keep anchors)
  const renderedTargets = [];
  let rollingTokens = 0;
  for (const f of targetFiles) {
    const ranges = slicesMap.get(f.rel) || null;
    let body;
    let rangeAttr = '';
    let itemEditFormat;
    let editableRanges = null;
    if (ranges && ranges.length > 0) {
      const sliced = sliceTextByRanges(f.safeText, ranges);
      if (scoutGuard && (sliced.length !== ranges.length || sliced.some((s, i) => s.endLine !== ranges[i][1]))) {
        throw new Error('Incomplete scout slice');
      }
      if (sliced.length === 0) {
        throw new Error(
          `Requested slice range(s) [${formatRequestedRanges(ranges)}] for "${f.rel}" are out of bounds (file has ${f.lineCount} line(s)).`,
        );
      }
      itemEditFormat = resolveEditableFileFormat(
        formatMode,
        countSlicedLines(sliced),
        fallbackEditFormat,
      );
      if (auto && itemEditFormat !== 'selective_hashline') {
        throw new Error('Auto slices require selective_hashline; narrow the selected ranges or choose Hashline');
      }
      body = sliced
        .map((seg) =>
          itemEditFormat === 'selective_hashline'
            ? encodeSelectiveHashlineLines(seg.lines, seg.startLine)
            : seg.text,
        )
        .join('\n// ... [slice gap] ...\n');
      rangeAttr = ` ranges="${sliced.map((s) => `${s.startLine}-${s.endLine}`).join(',')}"`;
      editableRanges = sliced.map((s) => [s.startLine, s.endLine]);
    } else {
      itemEditFormat = resolveEditableFileFormat(formatMode, f.lineCount, fallbackEditFormat);
      body = itemEditFormat === 'selective_hashline' ? encodeSelectiveHashline(f.safeText, 1) : f.safeText;
    }
    const tokens = estimateTokens(body);
    rollingTokens += tokens;
    renderedTargets.push({
      file: f,
      tier: 'editable',
      editFormat: itemEditFormat,
      foldedCount: 0,
      rangeAttr,
      editableRanges,
      body,
      tokens,
    });
  }

  // Render Tier 2 skeleton entries (NO Hashline anchors to avoid read-only anchor tax!)
  const renderedSkeletons = [], deferredSkeletons = [];
  for (const f of skeletonFiles) {
    const { text: body, foldedCount } = await foldToSkeleton(f.safeText, f.rel);
    const tokens = estimateTokens(body);
    const explicit = explicitSkeletonSet.has(f.rel);
    // In auto mode, tests, production excerpts and navigation get first claim
    // on spare budget. A graph neighbor must not displace any of them.
    const defer = auto && !explicit;
    if (!defer) rollingTokens += tokens;
    (defer ? deferredSkeletons : renderedSkeletons).push({
      file: f,
      tier: 'skeleton',
      foldedCount,
      body,
      tokens,
      rank: graph?.ranks.get(f.rel) || 0,
      explicit,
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

  if (!refs && rollingTokens > hardCapTokens && renderedTargets.length > 1) {
    for (let i = renderedTargets.length - 1; i >= 1 && rollingTokens > hardCapTokens; i--) {
      const item = renderedTargets[i];
      if (item.tier === 'skeleton' || item.rangeAttr) continue;
      const folded = await foldToSkeleton(item.file.safeText, item.file.rel);
      const foldedTokens = estimateTokens(folded.text);
      if (foldedTokens < item.tokens) {
        rollingTokens -= item.tokens - foldedTokens;
        item.tier = 'skeleton';
        item.editFormat = null;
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
  let formatSummary = summarizeRenderedTargetFormats(renderedTargets, fallbackEditFormat);
  const rebuildBundleXml = (renderedOutlines = [], skeletons = renderedSkeletons, coverage = '') => {
    formatSummary = summarizeRenderedTargetFormats(renderedTargets, fallbackEditFormat);
    return buildBundleXml({
      bundleId,
      workspaceRoot,
      editFormat: formatSummary.editFormat,
      mixedFormats: formatSummary.mixed,
      tokenBudget,
      repoMapText,
      renderedTargets,
      renderedSkeletons: skeletons,
      renderedOutlines,
      coverage,
    });
  };
  let xml = rebuildBundleXml();
  let actualTokenCount = estimateTokens(xml);

  if (actualTokenCount > hardCapTokens) {
    while (actualTokenCount > hardCapTokens && renderedSkeletons.length > 0) {
      const dropped = renderedSkeletons.pop();
      rollingTokens -= dropped.tokens;
      warnings.push(`Hard cap auto-trimmed Tier 2 skeleton: ${dropped.file.rel} (${dropped.tokens} tokens)`);
      xml = rebuildBundleXml();
      actualTokenCount = estimateTokens(xml);
    }
    if (actualTokenCount > hardCapTokens && repoMapText) {
      rollingTokens -= repoMapTokens;
      repoMapText = '';
      repoMapTokens = 0;
      warnings.push('Hard cap auto-trimmed Tier 3 repo map.');
      xml = rebuildBundleXml();
      actualTokenCount = estimateTokens(xml);
    }
    if (!refs && actualTokenCount > hardCapTokens && renderedTargets.length > 1) {
      for (let i = renderedTargets.length - 1; i >= 1 && actualTokenCount > hardCapTokens; i--) {
        const item = renderedTargets[i];
        if (item.tier === 'skeleton' || item.rangeAttr) continue;
        const folded = await foldToSkeleton(item.file.safeText, item.file.rel);
        const foldedTokens = estimateTokens(folded.text);
        if (foldedTokens < item.tokens) {
          rollingTokens -= item.tokens - foldedTokens;
          item.tier = 'skeleton';
          item.editFormat = null;
          item.foldedCount = folded.foldedCount;
          item.body = folded.text;
          item.tokens = foldedTokens;
          warnings.push(
            `Hard cap (${hardCapTokens} tokens) auto-demoted ${item.file.rel} to Tier 2 skeleton; use <need_files> if full source is required.`,
          );
          xml = rebuildBundleXml();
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

  const renderedOutlines = [];
  for (const item of renderedTargets) {
    if (
      auto ||
      item.tier !== 'editable' ||
      !item.rangeAttr ||
      !symbolSlicedFiles.has(item.file.rel) ||
      !item.editableRanges?.length
    ) {
      continue;
    }
    const outline = await buildSymbolSliceOutline(item.file, item.editableRanges);
    if (outline) renderedOutlines.push(outline);
  }
  let publishedSkeletons = renderedSkeletons;
  if (refs) {
    const withRefs = items => rebuildBundleXml(renderedOutlines, items.concat(refs.items));
    xml = withRefs(renderedSkeletons);
    actualTokenCount = estimateTokens(xml);
    if (actualTokenCount > tokenBudget) {
      // Keep the longest ranked prefix of automatic dependencies that fits, never trim references.
      const required = renderedSkeletons.filter(s => s.explicit);
      const optional = renderedSkeletons.filter(s => !s.explicit).sort((a, b) => b.rank - a.rank);
      let lo = 0, hi = optional.length;
      while (lo < hi) {
        const mid = Math.ceil((lo + hi) / 2);
        if (estimateTokens(withRefs(required.concat(optional.slice(0, mid)))) <= tokenBudget) lo = mid;
        else hi = mid - 1;
      }
      publishedSkeletons = required.concat(optional.slice(0, lo));
      xml = withRefs(publishedSkeletons);
      actualTokenCount = estimateTokens(xml);
      if (actualTokenCount > tokenBudget) rejectReference('BUDGET');
      for (const item of optional.slice(lo)) {
        warnings.push(`Budget auto-trimmed Tier 2 skeleton: ${item.file.rel} (${item.tokens} tokens)`);
      }
    }
    // Compare identical XML assemblies, including outlines and the final dependency set.
    refs.stats.tokens = actualTokenCount - estimateTokens(rebuildBundleXml(renderedOutlines, publishedSkeletons));
    if (refs.stats.tokens > MAX_REFERENCE_TOKENS) rejectReference('TOKEN_LIMIT');
    publishedSkeletons = publishedSkeletons.concat(refs.items);
  } else if (renderedOutlines.length > 0) {
    const xmlWithOutlines = rebuildBundleXml(renderedOutlines);
    const tokensWithOutlines = estimateTokens(xmlWithOutlines);
    if (tokensWithOutlines <= hardCapTokens) {
      xml = xmlWithOutlines;
      actualTokenCount = tokensWithOutlines;
    } else {
      renderedOutlines.length = 0;
    }
  }

  let testStats;
  if (withTests) {
    testStats = { scanned: 0, files: 0, cases: 0, ranges: 0, tokens: 0, skipped_redacted: 0, skipped_budget: 0 };
    const focus = await contractFocus(renderedTargets, symbolSlicedFiles, targetEntries);
    const workspace = new Set(listed.files.map(pathKey));
    const title = hint?.trim().toLowerCase();
    const modules = kotlinPaths.length ? await kotlinTestFocus(renderedTargets,targetEntries,symbolSlicedFiles) : new Map();
    const kotlin = await rankKotlinTests(workspaceRoot,kotlinPaths,modules,focus.size ? testPaths.length : 0,
      title,ig,maxBytes,testStats);
    const js = await collectTestContracts(workspaceRoot,testPaths,focus,workspace,title,ig,maxBytes,testStats,32-testStats.scanned);
    const ranked = kotlin.length && js.length ? testOrder(js,kotlin,testStats) : kotlin.length ? kotlin : js;
    const render = items => rebuildBundleXml(renderedOutlines, publishedSkeletons.concat(items));
    const items = fitTestContracts(ranked, testStats, refs, tokenBudget, softWarnTokens, actualTokenCount, render);
    if (items.length) {
      xml = render(items);
      actualTokenCount = estimateTokens(xml);
      publishedSkeletons = publishedSkeletons.concat(items);
    }
  }
  if (contracts) {
    const prior = { files: 0, ranges: 0, tokens: 0 };
    for (const stats of [refs?.stats, testStats]) {
      if (stats) for (const key of Object.keys(prior)) prior[key] += stats[key];
    }
    const editable = new Set(renderedTargets.filter(t => t.tier === 'editable').map(t => pathKey(t.file.rel)));
    const render = items => rebuildBundleXml(renderedOutlines, publishedSkeletons.concat(items));
    const items = fitSourceContracts(contracts, prior, editable, actualTokenCount, tokenBudget, softWarnTokens, render);
    if (items.length) {
      xml = render(items);
      actualTokenCount = estimateTokens(xml);
      publishedSkeletons = publishedSkeletons.concat(items);
    }
  }
  const limit = Math.min(tokenBudget, softWarnTokens, hardCapTokens);
  let navigation;
  const coverage = params.include_navigation ? coverageSummary(graph && graphCoverage(listed, graph)) : '';
  if (params.include_navigation && actualTokenCount < limit) {
    navigation = await addNavigation({
      targets: renderedTargets, legacy: renderedOutlines, symbols: navigationSymbols,
      render: outlines => rebuildBundleXml(outlines, publishedSkeletons, coverage),
      limit: Math.min(tokenBudget, softWarnTokens, hardCapTokens,
        actualTokenCount + Math.min(1800, Math.floor(tokenBudget * 0.12))),
    });
    if (navigation) {
      xml = navigation.xml;
      actualTokenCount = estimateTokens(xml);
    }
  }
  let autoSkeletons = 0;
  for (const item of deferredSkeletons) {
    if (actualTokenCount >= limit) break;
    if (item.tokens > limit - actualTokenCount) continue;
    const next = publishedSkeletons.concat(item);
    const candidate = rebuildBundleXml(navigation?.outlines, next, navigation ? coverage : '');
    const cost = estimateTokens(candidate);
    if (cost > limit) continue;
    xml = candidate;
    actualTokenCount = cost;
    publishedSkeletons = next;
    autoSkeletons++;
  }
  if (auto && withTests && !testStats.cases) {
    warnings.push('No test case included; check the test paths or budget. This does not imply no tests exist.');
  }
  const { editFormat, mixed: mixedFormats } = formatSummary;

  if (actualTokenCount > softWarnTokens) {
    warnings.push(
      `Bundle size (~${actualTokenCount} tokens) exceeds soft warning (${softWarnTokens}); consider passing line slices to prevent context rot.`,
    );
  }

  if (mixedFormats) {
    warnings.push(buildMixedFormatWarning('bundle'));
  }

  const fileHashes = {};
  for (const item of renderedTargets) fileHashes[item.file.rel] = item.file.sha256;
  for (const item of publishedSkeletons) fileHashes[item.file.rel] = item.file.sha256;

  // Count the final editable rows, not the request. Hard-cap folding can
  // demote targets, and repeated manual ranges cost space on every occurrence.
  const targetStats = [];
  let hashlineRows = 0;
  for (const {file, tier, editableRanges, editFormat} of renderedTargets) {
    if (tier !== 'editable') continue;
    const shown = editableRanges
      ? editableRanges.reduce((n, [start,end]) => n + end - start + 1, 0)
      : file.lineCount;
    if (editFormat === 'selective_hashline') hashlineRows += shown;
    targetStats.push({path:file.rel, total_lines:file.lineCount, shown_lines:shown,
      sliced:Boolean(editableRanges), format:editFormat});
    if (!scoutGuard && !editableRanges && file.lineCount >= 300) {
      warnings.push(`Large target ${file.rel} kept whole (${shown} lines). Reuse after verified resume; avoid parallel repacks. For local work use path:symbol or slices.`);
    }
  }
  const targetPaths = targetStats.map(x => x.path);
  const skeletonPaths = [
    ...renderedTargets.filter((x) => x.tier === 'skeleton').map((x) => x.file.rel),
    ...publishedSkeletons.map((x) => x.file.rel),
  ];

  if (scoutGuard) {
    // Do not publish partial selections or write through a relocated directory
    // after waiting for discovery and parsing.
    scoutGuard();
    if (targetPaths.length !== targetEntries.size || rawSkeletons.some(s => !skeletonPaths.includes(s))) {
      throw new Error('Incomplete scout selection');
    }
  }
  const bundlesDir = getBundlesDir(pluginDataDir);
  scoutGuard?.(); // Pin a newly created bundles directory before staging any bytes.
  const bundlePath = path.join(bundlesDir, `${bundleId}.xml`);
  const metaPath = path.join(bundlesDir, `${bundleId}.meta.json`);

  assertValidXml10Text(xml, `bundle ${bundleId}`);
  const xmlBuffer = Buffer.from(xml, 'utf8');
  const bundleXmlSha256 = sha256Buffer(xmlBuffer);
  const contextFingerprint = computeContextFingerprint({
    bundleId,
    bundleXmlSha256,
    deltas: [],
    integrityVersion: INTEGRITY_VERSION,
  });

  const meta = {
    schema_version: 2,
    integrity_version: INTEGRITY_VERSION,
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
    bundle_xml_sha256: bundleXmlSha256,
    context_fingerprint: contextFingerprint,
    target_files: targetPaths,
    skeleton_files: skeletonPaths,
    baseline_file_hashes: { ...fileHashes },
    file_hashes: { ...fileHashes },
    workspace_file_hashes: { ...fileHashes },
    deltas: [],
    warnings,
  };

  const createOnly = scoutGuard ? { exclusive: true, beforePublish: scoutGuard, mode: 0o600 } : undefined;
  atomicWriteBuffer(bundlePath, xmlBuffer, createOnly ?? { exclusive: true });
  try {
    atomicWriteJson(metaPath, meta, createOnly);
  } catch (metaErr) {
    try { scoutGuard?.(); fs.unlinkSync(bundlePath); } catch {}
    throw metaErr;
  }

  // Only the editor does retention maintenance on the shared history.
  if (!scoutGuard) pruneOldEntries(bundlesDir, { maxCount: 60, maxAgeMs: 14 * 86400_000, groupKey: bundleGroupKey });

  const advisoryTokens = actualTokenCount + 2 * hashlineRows;
  return {
    mode: 'pack',
    ...(auto && { selection_plan: {
      profile: auto.profile, auto_deps: params.auto_deps, include_repo_map: includeRepoMap,
      include_test_contracts: withTests, include_contracts: Boolean(mentions), include_navigation: params.include_navigation,
      sliced_targets: targetStats.filter(t => t.sliced).length,
      auto_skeletons: autoSkeletons, skipped_auto_skeletons: deferredSkeletons.length - autoSkeletons,
    } }),
    ...(graph && { coverage: graphCoverage(listed, graph) }),
    ...(refs && { reference_stats: refs.stats }),
    ...(testStats && { test_contract_stats: testStats }),
    ...(contracts && { contract_stats: contracts.stats }),
    bundle_id: bundleId,
    bundle_path: bundlePath,
    token_count: actualTokenCount,
    token_advisory: {
      hashline_rows: hashlineRows,
      estimated_tokens: advisoryTokens,
      over_budget: advisoryTokens > tokenBudget,
      over_soft_limit: advisoryTokens > softWarnTokens,
    },
    edit_format: editFormat,
    target_files: targetPaths,
    target_stats: targetStats,
    skeleton_files: skeletonPaths,
    file_hashes: fileHashes,
    integrity_version: INTEGRITY_VERSION,
    bundle_xml_sha256: bundleXmlSha256,
    context_fingerprint: contextFingerprint,
    warnings,
  };
}
