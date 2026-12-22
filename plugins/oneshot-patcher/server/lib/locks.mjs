import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { resolvePluginDataDir, safeRealpath } from './paths.mjs';

// key -> { held: boolean, waiters: Array<{ resolve, reject, cancelled, timer }> }
const inProcessLocks = new Map();

function normalizeKeyPath(p) {
  const real = safeRealpath(p);
  return process.platform === 'win32' ? real.toLowerCase() : real;
}

/**
 * Strict global lock ordering prevents AB-BA deadlocks across operations:
 *   Tier 1: batch  (rollback_patch)
 *   Tier 2: bundle (append_delta, apply_patch_batch, rollback_patch)
 *   Tier 3: file   (apply_patch_batch, rollback_patch)
 */
export function makeBatchLockKey(pluginDataDir, batchId) {
  return `1:batch:${normalizeKeyPath(resolvePluginDataDir(pluginDataDir))}:${batchId}`;
}

export function makeBundleLockKey(pluginDataDir, bundleId) {
  return `2:bundle:${normalizeKeyPath(resolvePluginDataDir(pluginDataDir))}:${bundleId}`;
}

export function makeFileLockKey(canonicalAbsPath) {
  return `3:file:${normalizeKeyPath(canonicalAbsPath)}`;
}

async function acquireInProcessLock(key, deadline) {
  let state = inProcessLocks.get(key);
  if (!state) {
    state = { held: false, waiters: [] };
    inProcessLocks.set(key, state);
  }

  function makeReleaser() {
    let released = false;
    return () => {
      if (released) return;
      released = true;
      while (state.waiters.length > 0) {
        const next = state.waiters.shift();
        if (next.cancelled) continue;
        if (next.timer) clearTimeout(next.timer);
        next.resolve(makeReleaser());
        return;
      }
      state.held = false;
      if (inProcessLocks.get(key) === state) {
        inProcessLocks.delete(key);
      }
    };
  }

  if (!state.held) {
    state.held = true;
    return makeReleaser();
  }

  const remaining = deadline - Date.now();
  if (remaining <= 0) {
    throw new Error(`Timed out waiting for lock (${key})`);
  }

  return await new Promise((resolve, reject) => {
    const waiter = { resolve, reject, cancelled: false, timer: null };
    waiter.timer = setTimeout(() => {
      waiter.cancelled = true;
      const idx = state.waiters.indexOf(waiter);
      if (idx >= 0) state.waiters.splice(idx, 1);
      reject(new Error(`Timed out waiting for lock (${key})`));
    }, remaining);
    if (typeof waiter.timer.unref === 'function') waiter.timer.unref();
    state.waiters.push(waiter);
  });
}

function isPidAlive(pid) {
  if (!Number.isInteger(pid) || pid <= 0) return false;
  if (pid === process.pid) return true;
  try {
    process.kill(pid, 0);
    return true;
  } catch (err) {
    // EPERM means process exists under another user/sandbox; only ESRCH confirms exit
    return err?.code !== 'ESRCH';
  }
}

function readLockInfo(lockPath) {
  let st;
  try {
    st = fs.lstatSync(lockPath);
  } catch (err) {
    if (err?.code === 'ENOENT') return { exists: false };
    return { exists: true, unparseable: true, ageMs: 0 };
  }

  const ageMs = Math.max(0, Date.now() - st.mtimeMs);
  if (!st.isFile()) return {exists:true,unparseable:true,ageMs:0};
  let raw = '';
  try {
    raw = fs.readFileSync(lockPath, 'utf8').trim();
  } catch {
    return { exists: true, unparseable: true, ageMs };
  }
  if (!raw) {
    return { exists: true, unparseable: true, empty:st.size === 0, ageMs };
  }

  try {
    const info = JSON.parse(raw);
    if (!info || !Number.isInteger(info.pid) || info.pid <= 0 || typeof info.token !== 'string' || !info.token) {
      return { exists: true, unparseable: true, ageMs };
    }
    return { exists: true, unparseable: false, ageMs, info };
  } catch {
    return { exists: true, unparseable: true, ageMs };
  }
}

function isLockReclaimable(state, staleMs, emptyGrace = staleMs) {
  if (!state.exists) return false;
  if (state.unparseable) {
    // A zero-byte open interrupted before publication is distinct from a corrupt record.
    return state.ageMs >= (state.empty ? Math.min(staleMs,emptyGrace) : staleMs);
  }
  // A live process holding a valid lock MUST NEVER be evicted merely due to age.
  if (state.info.pid === process.pid) return false;
  return !isPidAlive(state.info.pid);
}

function tryCleanupStaleLockfile(lockPath, staleMs) {
  const first = readLockInfo(lockPath);
  if (!isLockReclaimable(first, staleMs, 3000)) return false;

  const reapPath = `${lockPath}.reap`;
  const reapToken = `reap-${process.pid}-${Date.now()}-${crypto.randomBytes(4).toString('hex')}`;
  let reapFd = null;
  try {
    reapFd = fs.openSync(reapPath, 'wx', 0o600);
    fs.writeFileSync(
      reapFd,
      JSON.stringify({ pid: process.pid, token: reapToken, created_at: Date.now() }),
      'utf8',
    );
    const fdToClose = reapFd;
    reapFd = null;
    fs.closeSync(fdToClose);
  } catch (err) {
    if (reapFd !== null) {
      try { fs.closeSync(reapFd); } catch {}
    }
    if (err?.code === 'EEXIST') {
      const reapState = readLockInfo(reapPath);
      if (isLockReclaimable(reapState, Math.min(staleMs, 5000))) {
        try { fs.unlinkSync(reapPath); } catch {}
      }
      return false;
    }
    try { fs.unlinkSync(reapPath); } catch {}
    return false;
  }

  try {
    // Re-read inside .reap mutex so concurrent contenders never unlink a fresh live winner's lock
    if (readLockInfo(reapPath).info?.token !== reapToken) return false;
    const second = readLockInfo(lockPath);
    if (!isLockReclaimable(second, staleMs, 3000)) return false;
    if (!first.unparseable && !second.unparseable && second.info.token !== first.info.token) {
      return false;
    }
    try {
      fs.unlinkSync(lockPath);
      return true;
    } catch {
      return false;
    }
  } finally {
    try {
      const cur = readLockInfo(reapPath);
      if (cur.info?.token === reapToken) {
        fs.unlinkSync(reapPath);
      }
    } catch {}
  }
}

function cleanupFailedLock(lockPath, fd, created, token) {
  const incomplete = fd !== null;
  if (incomplete) {
    // Retry once if the initial fstat itself failed. Close before unlinking on Windows.
    try { created ??= fs.fstatSync(fd, { bigint: true }); } catch {}
    try { fs.closeSync(fd); } catch {}
  }
  try {
    const { info } = readLockInfo(lockPath);
    // Never override a different valid token, even on the same inode.
    if (info && info.token !== token) return;
    if (!info && (!incomplete || !created?.ino)) return;
    if (created?.ino) {
      const current = fs.lstatSync(lockPath, { bigint: true });
      if (!current.isFile() || current.dev !== created.dev || current.ino !== created.ino) return;
    }
    fs.unlinkSync(lockPath);
  } catch {}
}

async function acquireFileLock(lockDir, key, { deadline, timeoutMs = 15000, staleMs = 60000 } = {}) {
  fs.mkdirSync(lockDir, { recursive: true });
  const digest = crypto.createHash('sha256').update(key, 'utf8').digest('hex').slice(0, 32);
  const lockPath = path.join(lockDir, `${digest}.lock`);
  let publicationError = null;
  while (true) {
    const retryingPublication = publicationError !== null;
    if (retryingPublication && Date.now() >= deadline) throw publicationError;
    let fd = null;
    let created = null;
    let token;
    try {
      fd = fs.openSync(lockPath, 'wx', 0o600);
      created = fs.fstatSync(fd, { bigint: true });
      token = `${process.pid}-${Date.now()}-${crypto.randomBytes(6).toString('hex')}`;
      const payload = JSON.stringify({ pid: process.pid, token, key, created_at: Date.now() });
      fs.writeFileSync(fd, payload, 'utf8');
      const fdToClose = fd;
      fd = null;
      fs.closeSync(fdToClose);

      // A suspended creator can finish writing to an already unlinked descriptor.
      // Let any in-flight stale check finish, then prove we still own the public name.
      while (fs.existsSync(`${lockPath}.reap`)) {
        const reap = readLockInfo(`${lockPath}.reap`);
        if (!reap.exists || isLockReclaimable(reap, Math.min(staleMs,5000))) break;
        if (Date.now() >= deadline) throw publicationError ?? new Error(`Timed out waiting for lock (${key})`);
        await new Promise(resolve => setTimeout(resolve,15));
      }
      if (readLockInfo(lockPath).info?.token !== token) {
        publicationError ??= new Error('Lock ownership changed during publication');
        throw publicationError;
      }

      let released = false;
      return () => {
        if (released) return;
        released = true;
        try {
          const cur = readLockInfo(lockPath);
          if (cur.exists && !cur.unparseable && cur.info.token === token) {
            fs.unlinkSync(lockPath);
          }
        } catch {}
      };
    } catch (err) {
      if (fd !== null || created) {
        cleanupFailedLock(lockPath, fd, created, token);
        if (err !== publicationError) throw err;
        // Retry a lost name once immediately, then use the normal contention backoff.
        if (!retryingPublication) continue;
      } else {
        if (err?.code !== 'EEXIST') throw err;
        if (tryCleanupStaleLockfile(lockPath, staleMs)) continue;
      }
      if (Date.now() >= deadline) {
        if (publicationError) throw publicationError;
        throw new Error(`Timed out waiting for lock (${key}) after ${timeoutMs}ms`);
      }
      const remaining = Math.max(1, deadline - Date.now());
      const jitter = Math.min(remaining, 15 + Math.floor(Math.random() * 20));
      await new Promise((resolve) => setTimeout(resolve, jitter));
    }
  }
}

/**
 * Acquires both in-process FIFO async mutexes and cross-process atomic lockfiles
 * in strict deterministic order, sharing a single timeout budget and releasing in reverse order.
 */
export async function withLocks(
  rawKeys,
  fn,
  { pluginDataDir = '', timeoutMs = 15000, staleMs = 60000 } = {},
) {
  const uniqueSorted = [...new Set((rawKeys || []).filter(Boolean))].sort((a, b) =>
    a < b ? -1 : a > b ? 1 : 0,
  );
  if (uniqueSorted.length === 0) {
    return await fn();
  }

  const lockDir = path.join(resolvePluginDataDir(pluginDataDir), 'locks');
  const deadline = Date.now() + timeoutMs;
  const releases = [];
  try {
    for (const key of uniqueSorted) {
      const releaseMem = await acquireInProcessLock(key, deadline);
      releases.push(releaseMem);
      const releaseDisk = await acquireFileLock(lockDir, key, { deadline, timeoutMs, staleMs });
      releases.push(releaseDisk);
    }
    return await fn();
  } finally {
    for (let i = releases.length - 1; i >= 0; i--) {
      try {
        releases[i]();
      } catch {}
    }
  }
}
