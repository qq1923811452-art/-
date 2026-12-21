import fs from 'node:fs';
import path from 'node:path';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { rgPath as bundledRgPath } from '@vscode/ripgrep';
import { DEFAULT_EXCLUDE_DIRS, isBinaryPath, loadWorkspaceIgnore } from './paths.mjs';
import { isBlockedSecretFile } from './secrets.mjs';

const execFileAsync = promisify(execFile);

let cachedRgBinary = null;

export function resolveRipgrepBinary() {
  if (cachedRgBinary !== null) return cachedRgBinary;
  if (bundledRgPath && fs.existsSync(bundledRgPath)) {
    cachedRgBinary = bundledRgPath;
    return cachedRgBinary;
  }
  cachedRgBinary = '';
  return cachedRgBinary;
}

function buildGlobArgs(include = [], exclude = []) {
  const args = [];
  for (const dir of DEFAULT_EXCLUDE_DIRS) {
    args.push('--glob', `!${dir}/**`);
  }
  args.push('--glob', '!*.min.js', '--glob', '!*.min.css', '--glob', '!*.map');
  for (const pat of include || []) {
    if (typeof pat === 'string' && pat.trim()) {
      args.push('--glob', pat.trim());
    }
  }
  for (const pat of exclude || []) {
    if (typeof pat === 'string' && pat.trim()) {
      const trimmed = pat.trim();
      args.push('--glob', trimmed.startsWith('!') ? trimmed : `!${trimmed}`);
    }
  }
  return args;
}

export async function listWorkspaceFiles(workspaceRoot, { include = [], exclude = [], maxFiles = 5000 } = {}) {
  const rg = resolveRipgrepBinary();
  if (rg) {
    try {
      const args = ['--files', '--hidden', ...buildGlobArgs(include, exclude), '.'];
      const { stdout } = await execFileAsync(rg, args, {
        cwd: workspaceRoot,
        maxBuffer: 32 * 1024 * 1024,
        windowsHide: true,
        timeout: 15000,
      });
      const files = [];
      for (const rawLine of stdout.split(/\r?\n/)) {
        const rel = rawLine.trim().replace(/\\/g, '/').replace(/^\.\//, '');
        if (!rel) continue;
        if (isBinaryPath(rel) || isBlockedSecretFile(rel)) continue;
        files.push(rel);
        if (files.length >= maxFiles) break;
      }
      return { files, engine: 'ripgrep' };
    } catch (err) {
      // rg exit code 1 means 0 matches; other errors fall through to Node walker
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

  const rg = resolveRipgrepBinary();
  if (rg) {
    const args = ['--files-with-matches', '--hidden', '--no-messages'];
    if (!caseSensitive) args.push('--ignore-case');
    if (!regex) args.push('--fixed-strings');
    args.push(...buildGlobArgs(include, exclude), '--', trimmedQuery, '.');

    try {
      const { stdout } = await execFileAsync(rg, args, {
        cwd: workspaceRoot,
        maxBuffer: 16 * 1024 * 1024,
        windowsHide: true,
        timeout: 15000,
      });
      const files = [];
      for (const rawLine of stdout.split(/\r?\n/)) {
        const rel = rawLine.trim().replace(/\\/g, '/').replace(/^\.\//, '');
        if (!rel) continue;
        if (isBinaryPath(rel) || isBlockedSecretFile(rel)) continue;
        files.push(rel);
        if (files.length >= maxFiles) break;
      }
      return { files, engine: 'ripgrep' };
    } catch (err) {
      if (err && err.code === 1) return { files: [], engine: 'ripgrep' };
    }
  }

  // Fallback: scan listed files in Node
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

function globToRegExp(glob) {
  const escaped = glob
    .replace(/[.+^${}()|[\]\\]/g, '\\$&')
    .replace(/\*\*\//g, '(?:.*/)?')
    .replace(/\*\*/g, '.*')
    .replace(/\*/g, '[^/]*')
    .replace(/\?/g, '[^/]');
  return new RegExp(`^${escaped}$`, 'i');
}

function walkWorkspaceNode(workspaceRoot, { include = [], exclude = [], maxFiles = 5000 } = {}) {
  const ig = loadWorkspaceIgnore(workspaceRoot, exclude);
  const includeRegexes = (include || []).filter(Boolean).map(globToRegExp);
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
        if (includeRegexes.length > 0 && !includeRegexes.some((rx) => rx.test(rel))) continue;
        results.push(rel);
      }
    }
  }

  walk('');
  return results;
}
