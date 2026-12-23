import fs from 'node:fs';
import path from 'node:path';
import os from 'node:os';
import {execFile} from 'node:child_process';
import {promisify} from 'node:util';
import {atomicWriteBuffer, disjointRoots, isPrivateStoragePath, sha256Text} from './paths.mjs';
import {readFile} from './bound-file.mjs';
import {redactSecrets} from './secrets.mjs';

const limit = 8 * 1024 * 1024;
const version = 2;
const key = value => sha256Text(JSON.stringify(value));
const run = promisify(execFile);

// Opt in only for trusted Git projects. Git is a hint, never proof that a file is clean.
async function dirtyCount(root) {
  if (!fs.existsSync(path.join(root,'.git'))) return null;
  try {
    const env = {PATH:process.env.PATH, SystemRoot:process.env.SystemRoot,
      GIT_CONFIG_NOSYSTEM:'1', GIT_CONFIG_GLOBAL:os.devNull, GIT_TERMINAL_PROMPT:'0'};
    if (process.platform === 'android') {
      // The Android launcher needs the linker path, not the host's entire environment.
      env.CCAPP_LD = process.env.CCAPP_LD;
      env.LD_LIBRARY_PATH = process.env.LD_LIBRARY_PATH;
    }
    const {stdout} = await run('git',['--no-optional-locks','-c','core.fsmonitor=false',
      'status','--porcelain=v1','-z','--no-renames','--ignore-submodules=all','--untracked-files=normal'],
      {cwd:root,env,encoding:'utf8',timeout:2500,maxBuffer:1024*1024,windowsHide:true});
    // With -z and --no-renames each status entry has exactly one terminator.
    let count = 0, pos = -1;
    while ((pos = stdout.indexOf('\0',pos+1)) !== -1) count++;
    return count;
  } catch { return null; }
}

function cachePath(workspace, data, profile) {
  if (!data) return null;
  const root = fs.realpathSync(workspace);
  const target = path.resolve(data);
  let ancestor = target;
  while (!fs.lstatSync(ancestor,{throwIfNoEntry:false})) {
    const parent = path.dirname(ancestor);
    if (parent === ancestor) return null;
    ancestor = parent;
  }
  const base = fs.realpathSync(ancestor);
  if (!fs.statSync(base).isDirectory()) return null;
  const dir = path.join(base,path.relative(ancestor,target));
  if (!disjointRoots(root,dir) || !isPrivateStoragePath(dir)) return null;
  if (ancestor !== target) {
    fs.mkdirSync(dir,{recursive:true,mode:0o700});
    if (fs.realpathSync(target) !== dir) return null;
  }
  const cache = path.join(dir,'repo-cache');
  fs.mkdirSync(cache,{recursive:true,mode:0o700});
  if (!fs.lstatSync(cache).isDirectory() || fs.realpathSync(cache) !== cache) return null;
  return path.join(cache,key([version,root,profile])+'.json');
}

// Single atomic file per workspace and analysis profile. Never store file bodies.
function pruneCache(file) {
  const dir = path.dirname(file);
  const files = [];
  for (const name of fs.readdirSync(dir)) {
    if (!/^[a-f0-9]{64}\.json$/.test(name)) continue;
    const p = path.join(dir,name);
    if (p === file) continue;
    try {
      const st = fs.lstatSync(p);
      if (st.isFile()) files.push({p,time:st.mtimeMs});
    } catch { /* Another process may have pruned this entry. */ }
  }
  files.sort((a,b)=>b.time-a.time);
  const cutoff = Date.now() - 14*86400_000;
  for (const [i,{p,time}] of files.entries()) {
    if (i >= 19 || time < cutoff) {
      try { fs.unlinkSync(p); } catch { /* Best effort per entry. */ }
    }
  }
}

export async function graphCache(root, data, profile, useGit) {
  const git_changes = useGit ? await dirtyCount(root) : null;
  const stats = {git_changes, parsed:0, memory_hits:0, disk_hits:0, edges_reused:0, ranks_reused:false};
  let file, previous = new Map(), layout;
  try {
    file = cachePath(root,data,profile);
    if (file) {
      const {digest,body} = JSON.parse(readFile(file,limit).toString('utf8'));
      if (body.version === version && digest === key(body)) {
        previous = new Map(body.entries);
        layout = body.layout;
      }
    }
  } catch { /* Missing, corrupt or inaccessible cache: rebuild from the selected files. */ }
  const entries = new Map();
  return {
    stats,
    get(rel, hash) {
      const record = previous.get(rel);
      if (record?.hash !== hash || !record.info || !Array.isArray(record.info.symbols) ||
          !Array.isArray(record.info.imports)) return null;
      return record.info;
    },
    record(rel,hash,info) { entries.set(rel,{hash,info}); },
    reuse(files,aliases,seeds) {
      // Seed order changes insertion order, not JS imports. Package lookup
      // depends on insertion order and only JVM seeds infer same-package edges.
      const selected = new Set(seeds);
      const packages = [];
      for (const [rel,{info}] of entries) {
        if (!info.packageName) continue;
        const infer = (info.language === 'kotlin' || info.language === 'java') && selected.has(rel);
        packages.push([rel,info.packageName,infer,info.symbols.map(s=>[s.name,s.kind])]);
      }
      const edges = key(['resolved-v1',files,aliases,[...entries.keys()].sort(),packages]);
      const ranks = key(['ppr2',edges,seeds]);
      const reusable = new Map();
      if (layout?.edges === edges) {
        for (const [rel,row] of entries) {
          const prev = previous.get(rel);
          if (prev?.hash === row.hash && Number.isFinite(prev.rank) && prev.rank >= 0 &&
              Array.isArray(prev.edges) && prev.edges.every(k=>entries.has(k))) reusable.set(rel,prev);
        }
      }
      stats.ranks_reused = entries.size > 0 && previous.size === entries.size &&
        reusable.size === entries.size && layout?.ranks === ranks;
      layout = {edges,ranks};
      stats.edges_reused = reusable.size;
      return reusable;
    },
    save(adj,ranks) {
      if (!file || (stats.ranks_reused && previous.size === entries.size)) return;
      try {
        for (const [rel,row] of entries) {
          row.edges = [...adj.get(rel)]; row.rank = ranks.get(rel);
        }
        // Do not serialize seed-first scheduling order.
        const safe = [...entries].filter(row=>!redactSecrets(JSON.stringify(row)).redacted)
          .sort(([a],[b])=>a < b ? -1 : a > b ? 1 : 0);
        const body = {version,layout,entries:safe};
        const text = JSON.stringify({digest:key(body),body});
        if (Buffer.byteLength(text) <= limit && !redactSecrets(text).redacted) {
          if (cachePath(root,data,profile) !== file) return;
          atomicWriteBuffer(file,text,{mode:0o600});
          pruneCache(file);
        }
      } catch { /* An optional cache must not prevent a pack. */ }
    },
  };
}
