import fs from 'node:fs';
import path from 'node:path';
import childProcess, { execFileSync } from 'node:child_process';
import { createRequire } from 'node:module';
import { readFile } from './bound-file.mjs';
import { DEFAULT_EXCLUDE_DIRS, assertNotSymlinkTarget, isBinaryPath, isLikelyBinaryBuffer, loadWorkspaceIgnore } from './paths.mjs';
import { isBlockedSecretFile } from './secrets.mjs';

const require = createRequire(import.meta.url);

let cachedRgBinary = null;
let rgSupportsNoRequireGit = null;

const SECRET_NEGATIVE_GLOBS = [
  '!.env',
  '!.env.local',
  '!.env.production',
  '!.env.development',
  '!.env.staging',
  '!.env.test',
  '!*.pem',
  '!*.key',
  '!*.p12',
  '!*.pfx',
  '!*.jks',
  '!*.keystore',
  '!id_rsa',
  '!id_ed25519',
];

export function resolveRipgrepBinary() {
  if (cachedRgBinary !== null) return cachedRgBinary;
  try {
    const mod = require('@vscode/ripgrep');
    if (mod?.rgPath && fs.existsSync(mod.rgPath)) {
      cachedRgBinary = mod.rgPath;
      return cachedRgBinary;
    }
  } catch {}
  try {
    const found = execFileSync(process.platform === 'win32' ? 'where' : 'which', ['rg'], {
      encoding: 'utf8',
      stdio: ['ignore', 'pipe', 'ignore'],
      timeout: 2000,
    })
      .split(/\r?\n/)[0]
      .trim();
    if (found && fs.existsSync(found)) {
      cachedRgBinary = found;
      return cachedRgBinary;
    }
  } catch {}
  cachedRgBinary = '';
  return cachedRgBinary;
}

function buildGlobArgs(include = [], exclude = []) {
  const args = [];
  // Last matching glob wins. Project includes must not override exclusions.
  for (const pat of include || []) {
    if (typeof pat === 'string' && pat.trim()) args.push('--glob', pat.trim());
  }
  for (const dir of DEFAULT_EXCLUDE_DIRS) {
    args.push('--glob', `!**/${dir}/**`);
  }
  for (const sg of SECRET_NEGATIVE_GLOBS) {
    args.push('--glob', sg);
  }
  args.push('--glob', '!*.min.js', '--glob', '!*.min.css', '--glob', '!*.map');
  for (const pat of exclude || []) {
    if (typeof pat === 'string' && pat.trim()) {
      const trimmed = pat.trim();
      args.push('--glob', trimmed.startsWith('!') ? trimmed : `!${trimmed}`);
    }
  }
  return args;
}

export const GRAPH_PATH_LIMIT = 10000;
const fileFlags = ['--hidden', '--null', '--sort', 'path', '--no-config'];

function usableName(name) {
  return name && name !== '.' && name !== '..' && name === name.trim() &&
    !/[\\\p{Cc}\u2028\u2029\ufffd]/u.test(name);
}

function excludePatterns(exclude) {
  // --glob !foo excludes foo; in an ignore file the same spelling restores it.
  return (exclude ?? []).filter(p => typeof p === 'string' && p.trim()).map(p => p.trim().replace(/^!/, ''));
}

function fileLimit(value) {
  return Number.isFinite(value) ? Math.max(0, Math.floor(value)) : GRAPH_PATH_LIMIT;
}

// Listings need one additional valid, distinct name to prove truncation.
function pathWindow(ig, maxFiles, engine, probe = true) {
  const cap = fileLimit(maxFiles);
  const seen = new Set();
  const result = { files: [], engine, ...(probe && { truncated: false }) };
  function add(rel) {
    const key = process.platform === 'win32' ? rel.toLowerCase() : rel;
    if (seen.has(key) || ig.ignores(rel) || isBinaryPath(rel) || isBlockedSecretFile(rel)) return false;
    if (seen.size >= cap) {
      if (probe) result.truncated = true;
      return true;
    }
    seen.add(key);
    result.files.push(rel);
    return !probe && seen.size >= cap;
  }
  return { result, add };
}

async function rgPaths(rg, args, cwd, ig, maxFiles, probe) {
  const flag = rgSupportsNoRequireGit !== false;
  const child = childProcess.spawn(rg, flag ? ['--no-require-git', ...args] : args, {
    cwd, windowsHide: true, timeout: 15000, stdio: ['ignore', 'pipe', 'pipe'],
  });
  const { result, add } = pathWindow(ig, maxFiles, 'ripgrep', probe);
  let error, stderr = '', tail = '', full = false;
  const closed = new Promise(resolve => {
    child.once('close', resolve);
    child.on('error', err => {
      error = err;
      resolve(null);
      // Also unblock an in-flight stdout read; failed spawns may have no pipes.
      child.stdout?.destroy();
      child.stderr?.destroy();
    });
  });
  if (!child.stdout || !child.stderr) throw new Error('Missing ripgrep pipes');
  child.stderr.on('error', err => { error = err; });
  child.stderr.setEncoding('utf8').on('data', s => { if (stderr.length < 4096) stderr += s.slice(0, 4096); });
  let code;
  try {
    // Keep incomplete UTF-8 and NUL-delimited records across pipe chunks.
    for await (const chunk of child.stdout.setEncoding('utf8')) {
      const names = (tail + chunk).split('\0');
      tail = names.pop();
      if (tail.length > 65536) throw new Error('Invalid ripgrep path');
      for (const name of names) {
        const rel = (process.platform === 'win32' ? name.replaceAll('\\', '/') : name).replace(/^\.\//, '');
        if (rel.split('/').every(usableName) && add(rel)) { full = true; break; }
      }
      if (full) break;
    }
  } finally {
    if (!error && (full || !child.stdout.readableEnded)) child.kill();
    code = await closed;
  }
  if (error) throw error;
  if (!full && flag && code === 2 && /no-require-git/i.test(stderr)) {
    rgSupportsNoRequireGit = false;
    return rgPaths(rg, args, cwd, ig, maxFiles, probe);
  }
  if (!full && (tail || (code !== 0 && code !== 1))) throw new Error('Incomplete ripgrep results');
  return result;
}

export async function listWorkspaceFiles(workspaceRoot, { include = [], exclude = [], maxFiles = 5000 } = {}) {
  const rg = resolveRipgrepBinary();
  if (rg) {
    try {
      const args = ['--files', ...fileFlags, ...buildGlobArgs(include, exclude), '.'];
      const ig = loadWorkspaceIgnore(workspaceRoot, excludePatterns(exclude));
      return await rgPaths(rg, args, workspaceRoot, ig, maxFiles, true);
    } catch { /* Fall back without mixing partial results. */ }
  }

  return walkWorkspaceNodeDetailed(workspaceRoot, { include, exclude, maxFiles });
}

export async function searchFilesWithMatches(
  workspaceRoot,
  query,
  { include = [], exclude = [], maxFiles = 200, regex = false, caseSensitive = false } = {},
) {
  const trimmedQuery = String(query || '').trim();
  if (!trimmedQuery) {
    return listWorkspaceFiles(workspaceRoot, { include, exclude, maxFiles });
  }

  const rg = resolveRipgrepBinary();
  if (rg) {
    const args = ['--files-with-matches', ...fileFlags, '--no-messages'];
    if (!caseSensitive) args.push('--ignore-case');
    if (!regex) args.push('--fixed-strings');
    args.push(...buildGlobArgs(include, exclude), '--', trimmedQuery, '.');

    try {
      const ig = loadWorkspaceIgnore(workspaceRoot, excludePatterns(exclude));
      return await rgPaths(rg, args, workspaceRoot, ig, maxFiles, false);
    } catch { /* Includes patterns unsupported by ripgrep. */ }
  }

  return searchWorkspaceNode(workspaceRoot, trimmedQuery, { include, exclude, maxFiles, regex, caseSensitive });
}

export function searchWorkspaceNode(workspaceRoot, trimmedQuery,
  { include = [], exclude = [], maxFiles = 200, regex = false, caseSensitive = false } = {}) {
  const cap = fileLimit(maxFiles);
  const {files} = walkWorkspaceNodeDetailed(workspaceRoot, { include, exclude, maxFiles: GRAPH_PATH_LIMIT });
  const matcher = regex
    ? new RegExp(trimmedQuery, caseSensitive ? '' : 'i')
    : null;
  const needle = caseSensitive ? trimmedQuery : trimmedQuery.toLowerCase();
  const matched = [];
  for (const rel of files) {
    if (matched.length >= cap) break;
    const abs = path.join(workspaceRoot, rel);
    try {
      const bytes = readFile(abs, 2 * 1024 * 1024);
      if (isLikelyBinaryBuffer(bytes)) continue;
      const content = bytes.toString('utf8');
      const ok = matcher
        ? matcher.test(content)
        : (caseSensitive ? content : content.toLowerCase()).includes(needle);
      if (ok) matched.push(rel);
    } catch {}
  }
  return { files: matched, engine: 'node-fallback' };
}

export function escapeRegexLiteral(str) {
  return String(str || '').replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

// Recognize common expression-start positions, not arbitrary division.
const REGEX_LITERAL = String.raw`(?:[=(:,;!?]|=>|\breturn)[ \t]*/(?:[^*/\\\r\n]|\\.)(?:[^/\\\r\n]|\\.)*/`;
const HASH_COMMENTS = /\.(?:pyi?|rb|sh|bash|zsh|ya?ml|toml|pl|r)$/i;
// The rg prefix is deliberately permissive about # lines across languages;
// verify using the actual file's comment syntax before scoring.
const RG_CODE_PREFIX = String.raw`(?m)\A(?:${REGEX_LITERAL}|#[^\n]*\n|[^/"'\x60]|/[^/*]|//[^\n]*\n|` +
  String.raw`/\*(?:[^*]|\*+[^*/])*\*+/|"(?:[^"\\\n]|\\.)*["\n]|'(?:[^'\\\n]|\\.)*['\n]|` +
  String.raw`\x60(?:[^\x60\\]|\\.)*\x60)*`;

// Used for both the Node prefilter and the final, redacted declaration field.
export function* declarationMatches(text, regex, rel) {
  const starts = HASH_COMMENTS.test(rel) ? /#|["'`]/g :
    new RegExp(`${REGEX_LITERAL}|/[*/]|["'\x60]`, 'g');
  let token = starts.exec(text), end = 0;
  let unpaired = false;
  for (const match of text.matchAll(regex)) {
    while (token && token.index < match.index) {
      const mark = token[0];
      end = starts.lastIndex;
      if (mark === '#' || mark === '//' || mark === '/*') {
        const close = mark === '/*' ? '*/' : '\n';
        const at = text.indexOf(close, end);
        end = at < 0 ? text.length : at + close.length;
      } else if (mark.length === 1 && !(mark === '`' && unpaired)) {
        let closed = false;
        while (end < text.length) {
          const ch = text[end++];
          if (ch === mark) { closed = true; break; }
          if (ch === '\n' && mark !== '`') break;
          if (ch === '\\') end++;
        }
        if (!closed && mark === '`') {
          // Resume after the stray tick, but never rescan the tail for a mate.
          unpaired = true;
          end = starts.lastIndex;
        }
      }
      starts.lastIndex = end;
      token = starts.exec(text);
    }
    if (match.index >= end) yield match;
  }
}

// Return names only, never lines or match data. A failed batch invalidates
// every lane; even older rg builds must not retry without the size limit.
export async function discoverPools(root, listed, batches, { include, exclude }, maxBytes) {
  if (!batches.length || !listed.files.length) return { pools: [], engine: listed.engine };
  const rg = listed.engine === 'ripgrep' && resolveRipgrepBinary();
  if (rg) {
    try {
      const key = p => process.platform === 'win32' ? p.toLowerCase() : p;
      const allowed = new Map(listed.files.map(p => [key(p), p]));
      const filter = { ignores: p => !allowed.has(key(p)) };
      const flags = ['--files-with-matches', ...fileFlags, '--no-messages', '--ignore-case',
        `--max-filesize=${maxBytes}`, ...buildGlobArgs(include, exclude)];
      const pools = [];
      for (const {pattern, declarations} of batches) {
        const args = [...flags];
        if (declarations) args.push('--multiline');
        args.push(`--regexp=${declarations ? RG_CODE_PREFIX : ''}${pattern}`, '--', '.');
        const hits = await rgPaths(rg, args, root, filter, GRAPH_PATH_LIMIT, false);
        pools.push(hits.files.map(p => allowed.get(key(p))));
      }
      return { pools, engine: 'ripgrep' };
    } catch { /* Discard every channel, not just the failed one. */ }
  }

  const matchers = batches.map(({pattern, declarations}) => {
    const rx = new RegExp(pattern, declarations ? 'gimu' : 'imu');
    return declarations ? (text, rel) => !declarationMatches(text, rx, rel).next().done : text => rx.test(text);
  });
  const pools = batches.map(() => []);
  for (const rel of listed.files) {
    try {
      const abs = path.join(root, rel);
      assertNotSymlinkTarget(root, abs);
      const bytes = readFile(abs, maxBytes);
      if (isLikelyBinaryBuffer(bytes) || bytes.includes(0)) continue;
      const text = bytes.toString('utf8').replace(/^\uFEFF/, '');
      matchers.forEach((hit, i) => { if (hit(text, rel)) pools[i].push(rel); });
    } catch { /* Unavailable source. */ }
  }
  return { pools, engine: 'node-fallback' };
}

export async function searchFilesMatchingAny(
  workspaceRoot,
  terms,
  { include = [], exclude = [], maxFiles = 200, caseSensitive = false } = {},
) {
  const clean = [...new Set((terms || []).map((t) => String(t || '').trim()).filter(Boolean))];
  if (clean.length === 0) {
    return listWorkspaceFiles(workspaceRoot, { include, exclude, maxFiles });
  }
  if (clean.length === 1) {
    return searchFilesWithMatches(workspaceRoot, clean[0], {
      include,
      exclude,
      maxFiles,
      regex: false,
      caseSensitive,
    });
  }
  const combinedRegex = clean.map(escapeRegexLiteral).join('|');
  return searchFilesWithMatches(workspaceRoot, combinedRegex, {
    include,
    exclude,
    maxFiles,
    regex: true,
    caseSensitive,
  });
}

/**
 * Single-pass glob-to-RegExp compiler (fixes R26 multi-pass replacement corruption):
 * - Supports `**\/` (zero or more directory segments: root, 1-level, deep), `**`, `*`, `?`, `{a,b}`, `[...]`.
 * - Matches `rg --glob` semantics: patterns without `/` match basename at any depth;
 *   patterns containing `/` match relative to workspace root.
 */
function findMatchingBrace(str, openIdx) {
  let depth = 0;
  let inBracket = false;
  for (let i = openIdx; i < str.length; i++) {
    const ch = str[i];
    if (ch === '\\' && i + 1 < str.length) {
      i++;
      continue;
    }
    if (inBracket) {
      if (ch === ']') inBracket = false;
      continue;
    }
    if (ch === '[') {
      inBracket = true;
      continue;
    }
    if (ch === '{') {
      depth++;
    } else if (ch === '}') {
      depth--;
      if (depth === 0) return i;
    }
  }
  return -1;
}

function splitTopLevelBraceAlts(inner) {
  const alts = [];
  let cur = '';
  let depth = 0;
  let inBracket = false;
  for (let i = 0; i < inner.length; i++) {
    const ch = inner[i];
    if (ch === '\\' && i + 1 < inner.length) {
      cur += ch + inner[++i];
      continue;
    }
    if (inBracket) {
      if (ch === ']') inBracket = false;
      cur += ch;
      continue;
    }
    if (ch === '[') {
      inBracket = true;
      cur += ch;
      continue;
    }
    if (ch === '{') {
      depth++;
      cur += ch;
      continue;
    }
    if (ch === '}' && depth > 0) {
      depth--;
      cur += ch;
      continue;
    }
    if (ch === ',' && depth === 0) {
      alts.push(cur);
      cur = '';
      continue;
    }
    cur += ch;
  }
  alts.push(cur);
  return alts;
}

function compileGlobSegment(glob) {
  let regexStr = '';
  let i = 0;

  while (i < glob.length) {
    const ch = glob[i];

    if (ch === '\\' && i + 1 < glob.length) {
      const next = glob[++i];
      regexStr += /[.+^$()|[\]{}\\*?]/.test(next) ? `\\${next}` : next;
      i++;
      continue;
    }

    if (ch === '*') {
      if (glob[i + 1] === '*') {
        while (glob[i] === '*') i++;
        if (glob[i] === '/') {
          regexStr += '(?:.*/)?';
          i++;
        } else {
          regexStr += '.*';
        }
      } else {
        regexStr += '[^/]*';
        i++;
      }
      continue;
    }

    if (ch === '?') {
      regexStr += '[^/]';
      i++;
      continue;
    }

    if (ch === '{') {
      const close = findMatchingBrace(glob, i);
      if (close > i + 1) {
        const alts = splitTopLevelBraceAlts(glob.slice(i + 1, close));
        if (alts.length > 1) {
          // H10: Recursively compile each brace branch so patterns like `**/{*.ts,*.js}` work identically to rg
          regexStr += `(?:${alts.map(compileGlobSegment).join('|')})`;
          i = close + 1;
          continue;
        }
      }
      regexStr += '\\{';
      i++;
      continue;
    }

    if (ch === '[') {
      let j = i + 1;
      if (j < glob.length && (glob[j] === '!' || glob[j] === '^')) j++;
      if (j < glob.length && glob[j] === ']') j++;
      while (j < glob.length && glob[j] !== ']') j++;
      if (j < glob.length && glob[j] === ']') {
        let body = glob.slice(i + 1, j);
        if (body.startsWith('!')) body = '^' + body.slice(1);
        regexStr += `[${body}]`;
        i = j + 1;
        continue;
      }
      regexStr += '\\[';
      i++;
      continue;
    }

    if ('.+^$()|]\\}'.includes(ch)) {
      regexStr += `\\${ch}`;
      i++;
      continue;
    }

    regexStr += ch;
    i++;
  }

  return regexStr;
}

/**
 * Single-pass recursive glob-to-RegExp compiler aligned with `rg --glob` (R26, H10):
 * - Compiles wildcards inside `{...}` brace alternations (`**\/{*.ts,*.js}`).
 * - Defaults to case-sensitive on POSIX (matching native `rg --glob`) and case-insensitive on Windows.
 */
export function globToRegExp(rawGlob, { caseSensitive = process.platform !== 'win32' } = {}) {
  let glob = String(rawGlob || '').trim().replace(/\\/g, '/').replace(/^\.\//, '');
  if (!glob) return /^$/;

  const rooted = glob.startsWith('/');
  if (rooted) glob = glob.slice(1);
  const hasSlash = rooted || glob.includes('/');
  const prefix = hasSlash ? '^' : '(?:^|/)';
  return new RegExp(`${prefix}${compileGlobSegment(glob)}$`, caseSensitive ? '' : 'i');
}

export function walkWorkspaceNodeDetailed(workspaceRoot, { include = [], exclude = [], maxFiles = 5000 } = {}) {
  const patterns = excludePatterns(exclude);
  const ig = loadWorkspaceIgnore(workspaceRoot, patterns);
  const includePosRegexes = [];
  const includeNegRegexes = patterns.map(p => globToRegExp(p));
  for (const raw of include || []) {
    const pat = String(raw || '').trim();
    if (!pat) continue;
    if (pat.startsWith('!')) {
      includeNegRegexes.push(globToRegExp(pat.slice(1)));
    } else {
      includePosRegexes.push(globToRegExp(pat));
    }
  }
  const {result, add} = pathWindow(ig, maxFiles, 'node-fallback');

  function walk(dirRel) {
    const absDir = dirRel ? path.join(workspaceRoot, dirRel) : workspaceRoot;
    let entries;
    try {
      entries = fs.readdirSync(absDir, { withFileTypes: true });
    } catch {
      return;
    }
    entries.sort((a,b) => a.name < b.name ? -1 : a.name > b.name ? 1 : 0);
    for (const ent of entries) {
      if (result.truncated) return;
      if (ent.isSymbolicLink() || !usableName(ent.name)) continue;
      const rel = dirRel ? `${dirRel}/${ent.name}` : ent.name;
      if (ent.isDirectory()) {
        if (DEFAULT_EXCLUDE_DIRS.includes(ent.name)) continue;
        if (ig.ignores(`${rel}/`)) continue;
        walk(rel);
      } else if (ent.isFile()) {
        if (includeNegRegexes.length > 0 && includeNegRegexes.some((rx) => rx.test(rel))) continue;
        if (includePosRegexes.length > 0 && !includePosRegexes.some((rx) => rx.test(rel))) continue;
        if (add(rel)) return;
      }
    }
  }

  walk('');
  return result;
}
