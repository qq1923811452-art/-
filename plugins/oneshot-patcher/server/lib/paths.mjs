import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import crypto from 'node:crypto';
import { fileURLToPath } from 'node:url';
import ignore from 'ignore';

export const DEFAULT_EXCLUDE_DIRS = [
  '.git',
  'node_modules',
  'dist',
  'build',
  'out',
  'target',
  '.gradle',
  '.cxx',
  '.idea',
  '.vscode',
  '.next',
  '.nuxt',
  '.cache',
  '.turbo',
  'coverage',
  '__pycache__',
  '.pytest_cache',
  '.mypy_cache',
  '.venv',
  'venv',
  'Pods',
  'DerivedData',
  'bin',
  'obj',
];

export const BINARY_EXTENSIONS = new Set([
  '.png', '.jpg', '.jpeg', '.gif', '.webp', '.ico', '.bmp', '.tiff', '.psd',
  '.mp3', '.wav', '.ogg', '.flac', '.mp4', '.webm', '.mov', '.avi', '.mkv',
  '.zip', '.tar', '.gz', '.tgz', '.7z', '.rar', '.bz2', '.xz',
  '.pdf', '.doc', '.docx', '.xls', '.xlsx', '.ppt', '.pptx',
  '.exe', '.dll', '.so', '.dylib', '.a', '.lib', '.o', '.obj', '.class',
  '.jar', '.war', '.ear', '.apk', '.aab', '.ipa', '.dex', '.wasm',
  '.onnx', '.tflite', '.pt', '.pth', '.safetensors', '.gguf', '.bin', '.dat',
  '.ttf', '.otf', '.woff', '.woff2', '.eot',
  '.sqlite', '.sqlite3', '.db', '.lockb',
]);

const BUNDLE_ID_RE = /^bnd_\d{14}_[0-9a-f]{6}$/;
const BATCH_ID_RE = /^bat_\d{14}_[0-9a-f]{6}$/;

export function validateBundleId(rawId) {
  const id = String(rawId || '').trim();
  if (!BUNDLE_ID_RE.test(id)) {
    throw new Error(`Invalid bundle_id: "${id}"`);
  }
  return id;
}

export function validateBatchId(rawId) {
  const id = String(rawId || '').trim();
  if (!BATCH_ID_RE.test(id)) {
    throw new Error(`Invalid batch_id: "${id}"`);
  }
  return id;
}

export function safeRealpath(p) {
  try {
    return fs.realpathSync(p);
  } catch {
    return path.resolve(p);
  }
}

/**
 * Symlink/alias-safe ESM entrypoint check (handles Android /data/user/0 vs /data/data,
 * macOS /tmp vs /private/tmp, symlinked plugin directories, pnpm/npm links).
 */
export function isMainModule(metaUrl, argv1 = process.argv[1]) {
  if (!argv1) return false;
  const modulePath = fileURLToPath(metaUrl);
  const entryPath = path.resolve(argv1);
  try {
    return fs.realpathSync(entryPath) === fs.realpathSync(modulePath);
  } catch {
    return entryPath === path.resolve(modulePath);
  }
}

export function resolvePluginDataDir(explicitDir = '') {
  const candidates = [
    explicitDir,
    process.env.PLUGIN_DATA_DIR,
    process.env.PLUGIN_DATA,
    path.join(os.homedir(), '.gemini', 'antigravity', 'sidecar_data', 'oneshot-patcher'),
  ];
  for (const raw of candidates) {
    if (raw === undefined || raw === null) continue;
    const str = String(raw);
    if (str.trim().length > 0 && !str.includes('${PLUGIN_DATA}')) {
      const resolved = path.resolve(str);
      fs.mkdirSync(resolved, { recursive: true });
      return resolved;
    }
  }
  const fallback = path.join(os.tmpdir(), 'oneshot-patcher-data');
  fs.mkdirSync(fallback, { recursive: true });
  return fallback;
}

// A fixed editor pins a physical directory at process startup, not just a default path.
function pinWorkspace() {
  const policy = process.env.ONESHOT_WORKSPACE_POLICY || 'dynamic';
  if (policy === 'dynamic') return null;
  const root = process.env.ONESHOT_WORKSPACE_ROOT;
  if (policy !== 'fixed' || !root || !path.isAbsolute(root)) {
    throw new Error('Fixed workspace requires an absolute ONESHOT_WORKSPACE_ROOT and a valid policy');
  }
  const real = fs.realpathSync(root);
  const st = fs.statSync(real, { bigint: true });
  if (!st.isDirectory()) throw new Error('Fixed workspace must be a directory');
  return { real, dev: st.dev, ino: st.ino };
}

const fixed = pinWorkspace();

function checkWorkspace(request) {
  const real = fs.realpathSync(request);
  const st = fs.statSync(real, { bigint: true });
  if (path.relative(fixed.real, real) || !st.isDirectory() || st.dev !== fixed.dev || st.ino !== fixed.ino) {
    throw new Error('Request is outside the fixed physical workspace or the directory was replaced');
  }
  return fixed.real;
}

export function resolveWorkspaceRoot(explicitRoot = '') {
  if (fixed) return checkWorkspace(explicitRoot?.trim() ? explicitRoot : fixed.real);
  const candidates = [explicitRoot, process.env.ONESHOT_WORKSPACE_ROOT, process.cwd()];
  for (const raw of candidates) {
    if (raw === undefined || raw === null) continue;
    const str = String(raw);
    if (str.trim().length > 0) {
      return path.resolve(str);
    }
  }
  return path.resolve(process.cwd());
}

/**
 * Resolves a workspace root to its canonical physical directory so bundles and snapshots
 * stay bound to the original directory even if a switchable symlink root later repoints (H02).
 */
export function resolveCanonicalWorkspaceRoot(explicitRoot = '') {
  return safeRealpath(resolveWorkspaceRoot(explicitRoot));
}

export function sameWorkspaceRoot(a, b) {
  const sa = a === undefined || a === null ? '' : String(a);
  const sb = b === undefined || b === null ? '' : String(b);
  if (sa.trim().length === 0 || sb.trim().length === 0) return false;
  // Filtering mixed history must skip (not resolve or adopt) foreign entries.
  if (fixed) {
    try { return checkWorkspace(sa) === checkWorkspace(sb); } catch { return false; }
  }
  const ra = resolveCanonicalWorkspaceRoot(sa);
  const rb = resolveCanonicalWorkspaceRoot(sb);
  return process.platform === 'win32'
    ? ra.toLowerCase() === rb.toLowerCase()
    : ra === rb;
}

// Call on canonical paths. Also block common Android aliases in Linux guests.
export function isPrivateStoragePath(dir) {
  if (process.platform === 'android') return !/^\/(?:storage|sdcard|mnt)(?:\/|$)/.test(dir);
  return !/^\/(?:sdcard|storage|mnt\/(?:sdcard|runtime|user|media_rw|pass_through|installer|androidwritable))(?:\/|$)/.test(dir);
}

export function disjointRoots(a, b) {
  return !isInsideRoot(a, b) && !isInsideRoot(b, a);
}

function isInsideRoot(root, target) {
  const cmpRoot = process.platform === 'win32' ? root.toLowerCase() : root;
  const cmpCand = process.platform === 'win32' ? target.toLowerCase() : target;
  const prefix = cmpRoot.endsWith(path.sep) ? cmpRoot : cmpRoot + path.sep;
  return cmpCand === cmpRoot || cmpCand.startsWith(prefix);
}

function findNearestExistingAncestor(targetPath) {
  let cur = path.resolve(targetPath);
  while (true) {
    try {
      fs.lstatSync(cur);
      return cur;
    } catch (err) {
      if (err?.code !== 'ENOENT') return cur;
    }
    const parent = path.dirname(cur);
    if (parent === cur) return null;
    cur = parent;
  }
}

function isExactPath(a, b) {
  return process.platform === 'win32' ? a.toLowerCase() === b.toLowerCase() : a === b;
}

/**
 * Maps an aliased absolute path (e.g. Android `/data/user/0/.../ws/new.txt` or a symlinked
 * workspace root `current/link.txt`) onto `realRoot` by walking prefixes TOP-DOWN and stopping
 * at the FIRST prefix whose realpath equals `realRoot`, keeping all remaining segments verbatim.
 * - Preserves internal file symlinks (`link.txt -> real.txt`) and internal dir symlinks (`loop -> A`)
 *   for downstream `assertNotSymlinkTarget` rejection (I03, I04).
 * - Allows non-existent new files under a valid workspace root alias (I14).
 * - Conservatively returns null for external aliases that point directly to a file without traversing
 *   a prefix matching `realRoot`.
 */
function mapAliasedAbsolutePathToRealRoot(realRoot, absCand) {
  const parsed = path.parse(absCand);
  const rootPrefix = parsed.root;
  const tail = absCand.slice(rootPrefix.length);
  const segments = tail.split(path.sep).filter(Boolean);

  try {
    if (isExactPath(fs.realpathSync(rootPrefix), realRoot)) {
      return path.join(realRoot, ...segments);
    }
  } catch {}

  let cur = rootPrefix;
  for (let i = 0; i < segments.length; i++) {
    cur = path.join(cur, segments[i]);
    let realCur;
    try {
      realCur = fs.realpathSync(cur);
    } catch {
      // Stop as soon as a prefix does not exist; deeper prefixes cannot exist either
      return null;
    }
    if (isExactPath(realCur, realRoot)) {
      // Stop at the FIRST (shallowest) matching root prefix so deeper internal symlinks (e.g. loop -> A) stay intact
      return path.join(realRoot, ...segments.slice(i + 1));
    }
  }
  return null;
}

export function toPosixRel(workspaceRoot, absOrRelPath) {
  const absRoot = path.resolve(workspaceRoot);
  const realRoot = safeRealpath(absRoot);
  let abs;
  if (path.isAbsolute(absOrRelPath)) {
    const rawAbs = path.resolve(absOrRelPath);
    if (isInsideRoot(realRoot, rawAbs)) {
      abs = rawAbs;
    } else if (isInsideRoot(absRoot, rawAbs)) {
      abs = path.resolve(realRoot, path.relative(absRoot, rawAbs));
    } else {
      abs = mapAliasedAbsolutePathToRealRoot(realRoot, rawAbs) || rawAbs;
    }
  } else {
    abs = path.resolve(realRoot, absOrRelPath);
  }
  const rel = path.relative(realRoot, abs);
  return rel.split(path.sep).join('/');
}

export function resolveInsideWorkspace(workspaceRoot, filePath) {
  if (fixed) checkWorkspace(workspaceRoot);
  const absRoot = path.resolve(workspaceRoot);
  const realRoot = safeRealpath(absRoot);

  let candidate;
  if (path.isAbsolute(filePath)) {
    const absCand = path.resolve(filePath);
    if (isInsideRoot(realRoot, absCand)) {
      candidate = absCand;
    } else if (isInsideRoot(absRoot, absCand)) {
      candidate = path.resolve(realRoot, path.relative(absRoot, absCand));
    } else {
      const mapped = mapAliasedAbsolutePathToRealRoot(realRoot, absCand);
      if (!mapped || !isInsideRoot(realRoot, mapped)) {
        throw new Error(`Path escapes workspace root: ${filePath}`);
      }
      candidate = mapped;
    }
  } else {
    candidate = path.resolve(realRoot, filePath);
  }

  if (!isInsideRoot(realRoot, candidate)) {
    throw new Error(`Path escapes workspace root: ${filePath}`);
  }

  // Symlink escape guard for both existing files and new files inside symlinked parent directories
  const ancestor = findNearestExistingAncestor(candidate);
  if (ancestor) {
    const realAncestor = safeRealpath(ancestor);
    if (!isInsideRoot(realRoot, realAncestor)) {
      throw new Error(`Symlink escapes workspace root: ${filePath}`);
    }
  }
  return candidate;
}

/**
 * Refuses mutating/deleting any symbolic link inside the workspace (including dangling symlinks
 * and paths traversing an internal symlinked directory) so symlinks are never silently replaced
 * or followed unexpectedly.
 */
export function assertNotSymlinkTarget(workspaceRoot, absTarget) {
  if (fixed) checkWorkspace(workspaceRoot);
  const realRoot = safeRealpath(path.resolve(workspaceRoot));
  const rel = path.relative(realRoot, absTarget);
  if (!rel || rel.startsWith('..') || path.isAbsolute(rel)) {
    throw new Error(`Path escapes workspace root: ${absTarget}`);
  }
  const segments = rel.split(path.sep).filter(Boolean);
  let cur = realRoot;
  for (const seg of segments) {
    cur = path.join(cur, seg);
    let lst;
    try {
      lst = fs.lstatSync(cur);
    } catch (err) {
      if (err?.code === 'ENOENT') break;
      throw err;
    }
    if (lst.isSymbolicLink()) {
      throw new Error(`Refusing operation on symbolic link path: ${toPosixRel(realRoot, cur)}`);
    }
  }
}

function writeTempFileClosed(tmpPath, buf, mode = null) {
  let fd = null;
  let created = false;
  try {
    fd = fs.openSync(tmpPath, 'wx', mode ?? 0o666);
    created = true;
    fs.writeFileSync(fd, buf);
    if (mode !== null && process.platform !== 'win32') {
      // fchmod on open fd bypasses umask (e.g. 0077 on Android/Termux) without path-based chmod after close
      fs.fchmodSync(fd, mode);
    }
    const fdToClose = fd;
    fd = null;
    fs.closeSync(fdToClose);
  } catch (err) {
    if (fd !== null) {
      try { fs.closeSync(fd); } catch {}
    }
    if (created) {
      try { fs.unlinkSync(tmpPath); } catch {}
    }
    throw err;
  }
}

/**
 * Verifies that `targetPath` still refers to the exact regular file created by our `wx` open
 * (matching dev/ino identity and written byte ownership) before unlinking on failure (C12).
 * Never unlinks a file replaced or modified externally.
 */
function safeCleanupCreatedExclusiveFile(targetPath, { createdStat, expectedBuf, writeCompleted }) {
  let curStat;
  try {
    curStat = fs.lstatSync(targetPath, { bigint: true });
  } catch (err) {
    if (err?.code === 'ENOENT') return { status: 'already_gone' };
    return { status: 'cleanup_failed', reason: err.message };
  }

  if (!curStat.isFile()) {
    return {
      status: 'externally_replaced',
      reason: 'Target path is no longer a regular file before cleanup; preserved target.',
    };
  }

  if (
    !createdStat ||
    createdStat.ino <= 0n ||
    curStat.dev !== createdStat.dev ||
    curStat.ino !== createdStat.ino
  ) {
    return {
      status: 'externally_replaced',
      reason: 'Target path was replaced externally before cleanup; preserved replacement file.',
    };
  }

  let curBuf;
  try {
    curBuf = fs.readFileSync(targetPath);
  } catch (err) {
    return { status: 'cleanup_failed', reason: `Failed reading target before cleanup: ${err.message}` };
  }

  const contentOwned = writeCompleted
    ? curBuf.equals(expectedBuf)
    : curBuf.length <= expectedBuf.length && expectedBuf.subarray(0, curBuf.length).equals(curBuf);

  if (!contentOwned) {
    return {
      status: 'externally_replaced',
      reason: 'Target content changed externally before cleanup; preserved external file.',
    };
  }

  try {
    fs.unlinkSync(targetPath);
    return { status: 'removed' };
  } catch (err) {
    if (err?.code === 'ENOENT') return { status: 'already_gone' };
    return { status: 'cleanup_failed', reason: err.message };
  }
}

const LINK_UNAVAILABLE = new Set(['EPERM','EACCES','EXDEV','ENOTSUP','ENOSYS','EROFS']);
const linkSupport = new Map();

function rememberLinkSupport(dir, supported) {
  linkSupport.delete(dir);
  linkSupport.set(dir, supported);
  if (linkSupport.size > 128) linkSupport.delete(linkSupport.keys().next().value);
  return supported;
}

function canLinkHere(dir, beforePublish) {
  const cached = linkSupport.get(dir);
  if (cached !== undefined) return rememberLinkSupport(dir, cached);
  if (beforePublish) return true; // Preserve the guarded publish path on a cold cache.
  // Short, independent names: a failed unlink must not block payload staging.
  const tmpPath = path.join(dir, `.oneshot.link-${process.pid}-${crypto.randomBytes(6).toString('hex')}`);
  const probe = `${tmpPath}.probe`;
  writeTempFileClosed(tmpPath, Buffer.alloc(0), 0o600);
  try {
    fs.linkSync(tmpPath,probe);
  } catch (err) {
    if (LINK_UNAVAILABLE.has(err.code)) return rememberLinkSupport(dir, false);
    throw err;
  } finally {
    try { fs.unlinkSync(tmpPath); } catch {}
  }
  try { fs.unlinkSync(probe); } catch {}
  return rememberLinkSupport(dir, true);
}

export function atomicWriteBuffer(
  targetPath,
  data,
  { mode = null, exclusive = false, beforePublish = null } = {},
) {
  const buf = Buffer.isBuffer(data) ? data : Buffer.from(String(data ?? ''), 'utf8');
  fs.mkdirSync(path.dirname(targetPath), { recursive: true });

  const tmpPath = `${targetPath}.oneshot.tmp-${process.pid}-${crypto.randomBytes(3).toString('hex')}`;

  if (exclusive) {
    // Fast pre-check so existing target fails immediately without creating a temp file
    try {
      fs.lstatSync(targetPath);
      throw Object.assign(new Error(`File already exists: ${targetPath}`), { code: 'EEXIST' });
    } catch (err) {
      if (err?.code !== 'ENOENT') throw err;
    }

    // Strategy 1 (preferred): stage complete file in same-dir temp file, fchmod + close cleanly,
    // verify beforePublish right before linkSync, then publish atomically without overwriting.
    const dir = process.platform === 'android' ? safeRealpath(path.dirname(targetPath)) : null;
    if (!dir || canLinkHere(dir, beforePublish)) {
      writeTempFileClosed(tmpPath, buf, mode);
      try {
        if (typeof beforePublish === 'function') beforePublish();
        try {
          fs.linkSync(tmpPath, targetPath);
          if (dir && beforePublish) rememberLinkSupport(dir, true);
          return;
        } catch (err) {
          if (!LINK_UNAVAILABLE.has(err.code)) throw err;
          if (dir) rememberLinkSupport(dir, false);
        }
      } finally {
        try { fs.unlinkSync(tmpPath); } catch {}
      }
    }

    {
      // Strategy 2 (fallback when hard links are blocked, e.g. Android SELinux/FUSE):
      // O_CREAT | O_EXCL ('wx'), verifying beforePublish right before open, recording (dev, ino),
      // setting exact mode via fchmodSync BEFORE closing fd (D10), and verifying identity on cleanup (C12).
      if (typeof beforePublish === 'function') {
        beforePublish();
      }
      let fd = null;
      let createdByUs = false;
      let createdStat = null;
      let writeCompleted = false;
      try {
        fd = fs.openSync(targetPath, 'wx', mode ?? 0o666);
        createdByUs = true;
        try {
          createdStat = fs.fstatSync(fd, { bigint: true });
        } catch {
          createdStat = null;
        }
        fs.writeFileSync(fd, buf);
        writeCompleted = true;
        if (mode !== null && process.platform !== 'win32') {
          fs.fchmodSync(fd, mode);
        }
        const fdToClose = fd;
        fd = null;
        fs.closeSync(fdToClose);
        return;
      } catch (wxErr) {
        if (fd !== null) {
          try { fs.closeSync(fd); } catch {}
        }
        if (createdByUs) {
          const cleanup = safeCleanupCreatedExclusiveFile(targetPath, {
            createdStat,
            expectedBuf: buf,
            writeCompleted,
          });
          if (cleanup.status === 'externally_replaced') {
            wxErr.targetExternallyReplaced = true;
            wxErr.cleanupSkippedReason = cleanup.reason;
          } else if (cleanup.status === 'cleanup_failed') {
            wxErr.targetPossiblyCreated = true;
            wxErr.cleanupError = cleanup.reason;
          }
        }
        throw wxErr;
      }
    }
  }

  // The temp file is a sibling. If atomic rename is unavailable (even EXDEV),
  // never copy over the live target: a failed copy can already have published bytes.
  writeTempFileClosed(tmpPath, buf, mode);
  try {
    for (let attempt = 0; attempt < 3; attempt++) {
      if (typeof beforePublish === 'function') {
        beforePublish();
      }
      try {
        fs.renameSync(tmpPath, targetPath);
        return;
      } catch (err) {
        if (attempt === 2 || (err?.code !== 'EPERM' && err?.code !== 'EBUSY')) throw err;
        Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, 35 * (attempt + 1));
      }
    }
  } catch (err) {
    try {
      if (fs.existsSync(tmpPath)) fs.unlinkSync(tmpPath);
    } catch {}
    throw err;
  }
}

export function atomicWriteJson(targetPath, value, opts = {}) {
  return atomicWriteBuffer(targetPath, JSON.stringify(value, null, 2), opts);
}

export function isBinaryPath(filePath) {
  const ext = path.extname(filePath).toLowerCase();
  return BINARY_EXTENSIONS.has(ext);
}

export function isLikelyBinaryBuffer(buf) {
  const sampleLen = Math.min(buf.length, 4096);
  let suspicious = 0;
  for (let i = 0; i < sampleLen; i++) {
    const b = buf[i];
    if (b === 0) return true;
    if (b < 7 || (b > 13 && b < 32)) suspicious++;
  }
  return sampleLen > 0 && suspicious / sampleLen > 0.15;
}

export function loadWorkspaceIgnore(workspaceRoot, extraExcludes = []) {
  const ig = ignore();
  for (const d of DEFAULT_EXCLUDE_DIRS) {
    ig.add(`${d}/`);
    ig.add(`**/${d}/`);
  }
  ig.add('package-lock.json');
  ig.add('yarn.lock');
  ig.add('pnpm-lock.yaml');
  ig.add('Cargo.lock');
  ig.add('*.min.js');
  ig.add('*.min.css');
  ig.add('*.map');

  const rootGitignore = path.join(workspaceRoot, '.gitignore');
  if (fs.existsSync(rootGitignore)) {
    try {
      const content = fs.readFileSync(rootGitignore, 'utf8');
      ig.add(content);
    } catch {}
  }

  for (const pat of extraExcludes || []) {
    if (typeof pat === 'string' && pat.trim()) {
      ig.add(pat.trim());
    }
  }
  return ig;
}

export function sha256Text(text) {
  return crypto.createHash('sha256').update(text, 'utf8').digest('hex');
}

export function sha256Buffer(buf) {
  return crypto.createHash('sha256').update(buf).digest('hex');
}

/**
 * Counts logical lines consistently with Selective Hashline:
 * a single trailing newline terminates the final line and does NOT create a phantom extra line.
 */
export function countLogicalLines(text) {
  const lf = normalizeToLf(String(text ?? ''));
  if (lf.length === 0) return 0;
  const body = lf.endsWith('\n') ? lf.slice(0, -1) : lf;
  return body.split('\n').length;
}

/**
 * Fast, code-calibrated token estimator.
 * ASCII/code averages ~3.6 chars/token; CJK/emoji averages ~1.5 chars/token.
 */
export function estimateTokens(text) {
  if (!text) return 0;
  let asciiCount = 0;
  let nonAsciiCount = 0;
  for (let i = 0; i < text.length; i++) {
    if (text.charCodeAt(i) <= 0x7f) asciiCount++;
    else nonAsciiCount++;
  }
  return Math.ceil(asciiCount / 3.6 + nonAsciiCount / 1.5);
}

export function detectLineEnding(text) {
  const crlf = (text.match(/\r\n/g) || []).length;
  const lf = (text.match(/(?<!\r)\n/g) || []).length;
  return crlf > lf ? '\r\n' : '\n';
}

export function normalizeToLf(text) {
  return text.replace(/\r\n/g, '\n');
}

export function restoreLineEnding(text, eol) {
  const lf = normalizeToLf(text);
  return eol === '\r\n' ? lf.replace(/\n/g, '\r\n') : lf;
}

/**
 * Lightweight best-effort retention GC for ${PLUGIN_DATA} subdirectories (bundles, snapshots, logs).
 * Supports grouping related files (e.g., bundle xml + meta.json + delta-*.xml) by a shared key
 * and an optional `shouldSkip(item)` predicate to protect active or unsettled batches.
 */
export function pruneOldEntries(
  dir,
  { maxCount = 60, maxAgeMs = 14 * 24 * 60 * 60 * 1000, groupKey = null, shouldSkip = null } = {},
) {
  try {
    if (!fs.existsSync(dir)) return;
    const names = fs.readdirSync(dir);
    if (names.length === 0) return;

    const now = Date.now();
    const groups = new Map();

    for (const name of names) {
      const fullPath = path.join(dir, name);
      let mtimeMs = 0;
      try {
        mtimeMs = fs.statSync(fullPath).mtimeMs;
      } catch {
        continue;
      }
      const key = typeof groupKey === 'function' ? groupKey(name) : name;
      if (!key) continue;
      const existing = groups.get(key);
      if (existing) {
        existing.paths.push(fullPath);
        if (mtimeMs > existing.mtimeMs) existing.mtimeMs = mtimeMs;
      } else {
        groups.set(key, { key, mtimeMs, paths: [fullPath] });
      }
    }

    const sorted = [...groups.values()].sort((a, b) => b.mtimeMs - a.mtimeMs);
    for (let i = 0; i < sorted.length; i++) {
      const item = sorted[i];
      if (typeof shouldSkip === 'function') {
        try {
          if (shouldSkip(item)) continue;
        } catch {
          continue;
        }
      }
      const expired = maxAgeMs > 0 && now - item.mtimeMs > maxAgeMs;
      const overQuota = maxCount > 0 && i >= maxCount;
      if (overQuota || (expired && i >= Math.min(10, maxCount))) {
        for (const p of item.paths) {
          try {
            fs.rmSync(p, { recursive: true, force: true });
          } catch {}
        }
      }
    }
  } catch {}
}
