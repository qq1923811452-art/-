import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import crypto from 'node:crypto';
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

export function resolvePluginDataDir(explicitDir = '') {
  const candidates = [
    explicitDir,
    process.env.PLUGIN_DATA_DIR,
    process.env.PLUGIN_DATA,
    path.join(os.homedir(), '.gemini', 'antigravity', 'sidecar_data', 'oneshot-patcher'),
  ];
  for (const raw of candidates) {
    const trimmed = String(raw || '').trim();
    if (trimmed && !trimmed.includes('${PLUGIN_DATA}')) {
      const resolved = path.resolve(trimmed);
      fs.mkdirSync(resolved, { recursive: true });
      return resolved;
    }
  }
  const fallback = path.join(os.tmpdir(), 'oneshot-patcher-data');
  fs.mkdirSync(fallback, { recursive: true });
  return fallback;
}

export function resolveWorkspaceRoot(explicitRoot = '') {
  const raw = String(explicitRoot || process.env.ONESHOT_WORKSPACE_ROOT || process.cwd()).trim();
  return path.resolve(raw);
}

export function toPosixRel(workspaceRoot, absOrRelPath) {
  const root = path.resolve(workspaceRoot);
  const abs = path.isAbsolute(absOrRelPath) ? path.resolve(absOrRelPath) : path.resolve(root, absOrRelPath);
  const rel = path.relative(root, abs);
  return rel.split(path.sep).join('/');
}

export function resolveInsideWorkspace(workspaceRoot, filePath) {
  const root = fs.realpathSync.native ? safeRealpath(path.resolve(workspaceRoot)) : path.resolve(workspaceRoot);
  const candidate = path.isAbsolute(filePath)
    ? path.resolve(filePath)
    : path.resolve(root, filePath);

  const cmpRoot = process.platform === 'win32' ? root.toLowerCase() : root;
  const cmpCand = process.platform === 'win32' ? candidate.toLowerCase() : candidate;
  const prefix = cmpRoot.endsWith(path.sep) ? cmpRoot : cmpRoot + path.sep;
  if (cmpCand !== cmpRoot && !cmpCand.startsWith(prefix)) {
    throw new Error(`Path escapes workspace root: ${filePath}`);
  }

  if (fs.existsSync(candidate)) {
    const realCand = safeRealpath(candidate);
    const cmpReal = process.platform === 'win32' ? realCand.toLowerCase() : realCand;
    if (cmpReal !== cmpRoot && !cmpReal.startsWith(prefix)) {
      throw new Error(`Symlink escapes workspace root: ${filePath}`);
    }
  }
  return candidate;
}

function safeRealpath(p) {
  try {
    return fs.realpathSync(p);
  } catch {
    return path.resolve(p);
  }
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
