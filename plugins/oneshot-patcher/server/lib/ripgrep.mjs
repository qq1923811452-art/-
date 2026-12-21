import fs from 'node:fs';
import path from 'node:path';
import { execFile, execFileSync } from 'node:child_process';
import { createRequire } from 'node:module';
import { promisify } from 'node:util';
import { DEFAULT_EXCLUDE_DIRS, isBinaryPath, loadWorkspaceIgnore } from './paths.mjs';
import { isBlockedSecretFile } from './secrets.mjs';

const require = createRequire(import.meta.url);
const execFileAsync = promisify(execFile);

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

async function execRg(rg, baseArgs, { cwd, maxBuffer = 16 * 1024 * 1024, timeout = 15000 }) {
  const useFlag = rgSupportsNoRequireGit !== false;
  const args = useFlag ? ['--no-require-git', ...baseArgs] : baseArgs;
  try {
    const res = await execFileAsync(rg, args, { cwd, maxBuffer, windowsHide: true, timeout });
    if (rgSupportsNoRequireGit === null) rgSupportsNoRequireGit = true;
    return res;
  } catch (err) {
    if (useFlag && err && err.code === 2 && /no-require-git/i.test(String(err.stderr || err.message || ''))) {
      rgSupportsNoRequireGit = false;
      return execFileAsync(rg, baseArgs, { cwd, maxBuffer, windowsHide: true, timeout });
    }
    throw err;
  }
}

export async function listWorkspaceFiles(workspaceRoot, { include = [], exclude = [], maxFiles = 5000 } = {}) {
  const ig = loadWorkspaceIgnore(workspaceRoot, exclude);
  const rg = resolveRipgrepBinary();
  if (rg) {
    try {
      const args = ['--files', '--hidden', ...buildGlobArgs(include, exclude), '.'];
      const { stdout } = await execRg(rg, args, {
        cwd: workspaceRoot,
        maxBuffer: 32 * 1024 * 1024,
        timeout: 15000,
      });
      const files = [];
      for (const rawLine of stdout.split(/\r?\n/)) {
        const rel = rawLine.trim().replace(/\\/g, '/').replace(/^\.\//, '');
        if (!rel) continue;
        if (ig.ignores(rel) || isBinaryPath(rel) || isBlockedSecretFile(rel)) continue;
        files.push(rel);
        if (files.length >= maxFiles) break;
      }
      return { files, engine: 'ripgrep' };
    } catch (err) {
      if (err && err.code === 1) return { files: [], engine: 'ripgrep' };
    }
  }

  return { files: walkWorkspaceNode(workspaceRoot, { include, exclude, maxFiles }), engine: 'node-fallback' };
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

  const ig = loadWorkspaceIgnore(workspaceRoot, exclude);
  const rg = resolveRipgrepBinary();
  if (rg) {
    const args = ['--files-with-matches', '--hidden', '--no-messages'];
    if (!caseSensitive) args.push('--ignore-case');
    if (!regex) args.push('--fixed-strings');
    args.push(...buildGlobArgs(include, exclude), '--', trimmedQuery, '.');

    try {
      const { stdout } = await execRg(rg, args, {
        cwd: workspaceRoot,
        maxBuffer: 16 * 1024 * 1024,
        timeout: 15000,
      });
      const files = [];
      for (const rawLine of stdout.split(/\r?\n/)) {
        const rel = rawLine.trim().replace(/\\/g, '/').replace(/^\.\//, '');
        if (!rel) continue;
        if (ig.ignores(rel) || isBinaryPath(rel) || isBlockedSecretFile(rel)) continue;
        files.push(rel);
        if (files.length >= maxFiles) break;
      }
      return { files, engine: 'ripgrep' };
    } catch (err) {
      if (err && err.code === 1) return { files: [], engine: 'ripgrep' };
    }
  }

  const listed = walkWorkspaceNode(workspaceRoot, { include, exclude, maxFiles: 3000 });
  const matcher = regex
    ? new RegExp(trimmedQuery, caseSensitive ? '' : 'i')
    : null;
  const needle = caseSensitive ? trimmedQuery : trimmedQuery.toLowerCase();
  const matched = [];
  for (const rel of listed) {
    const abs = path.join(workspaceRoot, rel);
    try {
      const st = fs.statSync(abs);
      if (st.size > 2 * 1024 * 1024) continue;
      const content = fs.readFileSync(abs, 'utf8');
      const ok = matcher
        ? matcher.test(content)
        : (caseSensitive ? content : content.toLowerCase()).includes(needle);
      if (ok) {
        matched.push(rel);
        if (matched.length >= maxFiles) break;
      }
    } catch {}
  }
  return { files: matched, engine: 'node-fallback' };
}

export function escapeRegexLiteral(str) {
  return String(str || '').replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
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

function walkWorkspaceNode(workspaceRoot, { include = [], exclude = [], maxFiles = 5000 } = {}) {
  const ig = loadWorkspaceIgnore(workspaceRoot, exclude);
  const includePosRegexes = [];
  const includeNegRegexes = [];
  for (const raw of include || []) {
    const pat = String(raw || '').trim();
    if (!pat) continue;
    if (pat.startsWith('!')) {
      includeNegRegexes.push(globToRegExp(pat.slice(1)));
    } else {
      includePosRegexes.push(globToRegExp(pat));
    }
  }
  const results = [];

  function walk(dirRel) {
    if (results.length >= maxFiles) return;
    const absDir = dirRel ? path.join(workspaceRoot, dirRel) : workspaceRoot;
    let entries;
    try {
      entries = fs.readdirSync(absDir, { withFileTypes: true });
    } catch {
      return;
    }
    for (const ent of entries) {
      if (results.length >= maxFiles) return;
      if (ent.isSymbolicLink()) continue;
      const rel = dirRel ? `${dirRel}/${ent.name}` : ent.name;
      if (ent.isDirectory()) {
        if (DEFAULT_EXCLUDE_DIRS.includes(ent.name)) continue;
        if (ig.ignores(`${rel}/`)) continue;
        walk(rel);
      } else if (ent.isFile()) {
        if (ig.ignores(rel)) continue;
        if (isBinaryPath(rel) || isBlockedSecretFile(rel)) continue;
        if (includeNegRegexes.length > 0 && includeNegRegexes.some((rx) => rx.test(rel))) continue;
        if (includePosRegexes.length > 0 && !includePosRegexes.some((rx) => rx.test(rel))) continue;
        results.push(rel);
      }
    }
  }

  walk('');
  return results;
}
