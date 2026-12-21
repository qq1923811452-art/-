#!/usr/bin/env node
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { spawn } from 'node:child_process';
import { compressCommandOutput } from '../server/lib/compact-log.mjs';
import { pruneOldEntries, resolvePluginDataDir } from '../server/lib/paths.mjs';

const STREAM_TO_DISK_THRESHOLD = 4096;
const DEFAULT_MAX_IN_MEMORY_BYTES = 12 * 1024 * 1024; // 12 MB total (6 MB continuous head + 6 MB continuous tail)

function resolveMaxInMemoryBytes() {
  const envVal = Number(process.env.ONESHOT_COMPACT_MAX_MEM_BYTES);
  if (Number.isFinite(envVal) && envVal >= 64 * 1024) {
    return Math.floor(envVal);
  }
  return DEFAULT_MAX_IN_MEMORY_BYTES;
}

function parseArgs(argv) {
  let b64 = '';
  let cmd = '';
  for (let i = 0; i < argv.length; i++) {
    if (argv[i] === '--b64' && argv[i + 1]) {
      b64 = argv[++i];
    } else if (argv[i] === '--cmd' && argv[i + 1]) {
      cmd = argv[++i];
    }
  }
  if (b64) {
    cmd = Buffer.from(b64, 'base64').toString('utf8');
  }
  return { cmd };
}

/**
 * Trims any incomplete trailing UTF-8 multibyte sequence at the end of a cut head buffer
 * so decoding never produces U+FFFD replacement characters.
 */
function trimIncompleteUtf8End(buf) {
  if (!buf || buf.length === 0) return buf;
  let i = buf.length - 1;
  const minIdx = Math.max(0, buf.length - 4);
  while (i > minIdx && (buf[i] & 0xc0) === 0x80) {
    i--;
  }
  const lead = buf[i];
  let expectedLen = 1;
  if ((lead & 0x80) === 0x00) expectedLen = 1;
  else if ((lead & 0xe0) === 0xc0) expectedLen = 2;
  else if ((lead & 0xf0) === 0xe0) expectedLen = 3;
  else if ((lead & 0xf8) === 0xf0) expectedLen = 4;
  else return buf.subarray(0, i); // stray continuation byte

  if (i + expectedLen > buf.length) {
    return buf.subarray(0, i);
  }
  return buf;
}

/**
 * Trims any leading UTF-8 continuation bytes at the start of a cut tail buffer
 * so decoding starts cleanly on a valid UTF-8 codepoint boundary.
 */
function trimIncompleteUtf8Start(buf) {
  if (!buf || buf.length === 0) return buf;
  let i = 0;
  const maxSkip = Math.min(buf.length, 4);
  while (i < maxSkip && (buf[i] & 0xc0) === 0x80) {
    i++;
  }
  return i > 0 ? buf.subarray(i) : buf;
}

/**
 * Writes complete text to a Node stream with backpressure handling and waits until flushed,
 * preventing piped stdout truncation when exiting (replaces immediate `process.exit()`).
 */
async function writeStreamAll(stream, text) {
  const buf = Buffer.isBuffer(text) ? text : Buffer.from(String(text ?? ''), 'utf8');
  if (buf.length === 0) return;
  const CHUNK_SIZE = 64 * 1024;

  for (let offset = 0; offset < buf.length; offset += CHUNK_SIZE) {
    const slice = buf.subarray(offset, Math.min(buf.length, offset + CHUNK_SIZE));
    try {
      await new Promise((resolve, reject) => {
        let writeDone = false;
        let drainNeeded = false;
        let drained = false;
        let settled = false;

        const finish = (err) => {
          if (settled) return;
          settled = true;
          if (err) reject(err);
          else resolve();
        };
        const maybeFinish = () => {
          if (writeDone && (!drainNeeded || drained)) finish();
        };

        const ok = stream.write(slice, (err) => {
          if (err) return finish(err);
          writeDone = true;
          maybeFinish();
        });
        if (!ok) {
          drainNeeded = true;
          stream.once('drain', () => {
            drained = true;
            maybeFinish();
          });
          stream.once('error', (err) => finish(err));
        }
      });
    } catch (err) {
      if (err?.code === 'EPIPE') return;
      throw err;
    }
  }
}

async function run() {
  const { cmd } = parseArgs(process.argv.slice(2));
  if (!cmd.trim()) {
    await writeStreamAll(process.stderr, '[run-compact] missing command\n');
    process.exitCode = 2;
    return;
  }

  const isWin = process.platform === 'win32';
  const shellExe = isWin
    ? 'powershell.exe'
    : (fs.existsSync('/bin/sh') ? '/bin/sh' : (process.env.SHELL || 'sh'));
  let shellArgs;
  if (isWin) {
    const psScript = `$global:LASTEXITCODE = $null\n${cmd}\nif ($null -ne $LASTEXITCODE) { exit $LASTEXITCODE } elseif (-not $?) { exit 1 } else { exit 0 }`;
    const encoded = Buffer.from(psScript, 'utf16le').toString('base64');
    shellArgs = ['-NoProfile', '-NonInteractive', '-EncodedCommand', encoded];
  } else {
    shellArgs = ['-c', cmd];
  }

  const maxMemBytes = resolveMaxInMemoryBytes();
  const maxHeadBytes = Math.floor(maxMemBytes / 2);
  const maxTailBytes = maxMemBytes - maxHeadBytes;

  // Bounded continuous head + continuous tail buffers (never splices disconnected fragments!)
  const headChunks = [];
  let headBytes = 0;
  let headClosed = false;

  const tailChunks = [];
  let tailBytes = 0;
  let omittedMemBytes = 0;
  let totalBytes = 0;

  let rawLogPath = '';
  let logStream = null;
  let logStreamFailed = false;
  let logStreamPausedChild = false;
  let logsDir = '';

  const child = spawn(shellExe, shellArgs, {
    cwd: process.cwd(),
    env: process.env,
    windowsHide: true,
    stdio: ['ignore', 'pipe', 'pipe'],
  });

  function resumeChildStreams() {
    if (!logStreamPausedChild) return;
    logStreamPausedChild = false;
    try { child.stdout?.resume(); } catch {}
    try { child.stderr?.resume(); } catch {}
  }

  function writeToLogStream(chunk) {
    if (!logStream || logStreamFailed) return;
    try {
      const ok = logStream.write(chunk);
      if (!ok && !logStreamPausedChild) {
        logStreamPausedChild = true;
        try { child.stdout?.pause(); } catch {}
        try { child.stderr?.pause(); } catch {}
        logStream.once('drain', resumeChildStreams);
      }
    } catch {
      logStreamFailed = true;
      rawLogPath = '';
      logStream = null;
      resumeChildStreams();
    }
  }

  function ensureLogStream() {
    if (logStream || logStreamFailed) return;
    try {
      logsDir = path.join(resolvePluginDataDir(), 'logs');
      fs.mkdirSync(logsDir, { recursive: true });
      const ts = new Date().toISOString().replace(/[-:.TZ]/g, '').slice(0, 14);
      const id = crypto.randomBytes(2).toString('hex');
      rawLogPath = path.join(logsDir, `cmd_${ts}_${id}.log`);
      logStream = fs.createWriteStream(rawLogPath);
      logStream.on('error', () => {
        logStreamFailed = true;
        rawLogPath = '';
        logStream = null;
        resumeChildStreams();
      });
      for (const prev of headChunks) {
        writeToLogStream(prev);
      }
      for (const prev of tailChunks) {
        writeToLogStream(prev);
      }
    } catch {
      logStreamFailed = true;
      rawLogPath = '';
      logStream = null;
    }
  }

  function pushTail(buf) {
    if (!buf || buf.length === 0) return;
    if (buf.length >= maxTailBytes) {
      omittedMemBytes += tailBytes + (buf.length - maxTailBytes);
      tailChunks.length = 0;
      tailChunks.push(buf.subarray(buf.length - maxTailBytes));
      tailBytes = maxTailBytes;
      return;
    }
    tailChunks.push(buf);
    tailBytes += buf.length;
    while (tailBytes > maxTailBytes && tailChunks.length > 0) {
      const excess = tailBytes - maxTailBytes;
      const first = tailChunks[0];
      if (first.length <= excess) {
        tailChunks.shift();
        tailBytes -= first.length;
        omittedMemBytes += first.length;
      } else {
        tailChunks[0] = first.subarray(excess);
        tailBytes -= excess;
        omittedMemBytes += excess;
      }
    }
  }

  function onChunk(rawChunk) {
    const d = Buffer.isBuffer(rawChunk) ? rawChunk : Buffer.from(String(rawChunk), 'utf8');
    totalBytes += d.length;

    if (logStream && !logStreamFailed) {
      writeToLogStream(d);
    } else if (!logStreamFailed && totalBytes > STREAM_TO_DISK_THRESHOLD) {
      ensureLogStream();
      if (logStream && !logStreamFailed) writeToLogStream(d);
    }

    if (!headClosed) {
      if (headBytes + d.length <= maxHeadBytes) {
        headChunks.push(d);
        headBytes += d.length;
      } else {
        const take = maxHeadBytes - headBytes;
        if (take > 0) {
          headChunks.push(d.subarray(0, take));
          headBytes += take;
        }
        headClosed = true;
        pushTail(d.subarray(take));
      }
    } else {
      pushTail(d);
    }
  }

  child.stdout.on('data', onChunk);
  child.stderr.on('data', onChunk);

  const exitCode = await new Promise((resolve) => {
    child.on('error', (err) => {
      onChunk(Buffer.from(`[run-compact spawn error] ${err.message}\n`, 'utf8'));
      resolve(1);
    });
    child.on('close', (code) => resolve(typeof code === 'number' ? code : 1));
  });

  if (logStream && !logStreamFailed) {
    await new Promise((resolve) => {
      let done = false;
      const finish = () => {
        if (done) return;
        done = true;
        resolve();
      };
      logStream.once('finish', finish);
      logStream.once('error', finish);
      try {
        logStream.end();
      } catch {
        finish();
      }
    });
  }

  const truncatedMem = omittedMemBytes > 0;
  let combined;
  if (!truncatedMem) {
    combined = Buffer.concat([...headChunks, ...tailChunks]).toString('utf8');
  } else {
    const headText = trimIncompleteUtf8End(Buffer.concat(headChunks)).toString('utf8');
    const tailText = trimIncompleteUtf8Start(Buffer.concat(tailChunks)).toString('utf8');
    const gapNotice = `[oneshot-patcher: raw output exceeded ${(maxMemBytes / 1024 / 1024).toFixed(1)}MB (${(totalBytes / 1024 / 1024).toFixed(1)}MB total); omitted ${omittedMemBytes} middle bytes from in-memory buffer${rawLogPath ? `, full raw log: ${rawLogPath}` : ''}]`;
    combined = `${headText}\n${gapNotice}\n${tailText}`;
  }

  const res = compressCommandOutput(combined, { exitCode, rawLogPath });

  if (res.compressed || truncatedMem) {
    if (!rawLogPath && !logStreamFailed) {
      try {
        logsDir = path.join(resolvePluginDataDir(), 'logs');
        fs.mkdirSync(logsDir, { recursive: true });
        const ts = new Date().toISOString().replace(/[-:.TZ]/g, '').slice(0, 14);
        const id = crypto.randomBytes(2).toString('hex');
        rawLogPath = path.join(logsDir, `cmd_${ts}_${id}.log`);
        fs.writeFileSync(rawLogPath, combined, 'utf8');
      } catch {
        rawLogPath = '';
      }
    }
    let outText = res.text;
    if (rawLogPath && !outText.includes(rawLogPath)) {
      outText = outText.replace(/\]\n/, `, full raw log: ${rawLogPath}]\n`);
    }
    if (truncatedMem) {
      outText += `\n[oneshot-patcher: raw output exceeded ${(maxMemBytes / 1024 / 1024).toFixed(1)}MB (${(totalBytes / 1024 / 1024).toFixed(1)}MB); omitted ${omittedMemBytes} middle bytes${rawLogPath ? `; see full raw log: ${rawLogPath}` : ''}]`;
    }
    await writeStreamAll(process.stdout, outText.endsWith('\n') ? outText : `${outText}\n`);
    if (logsDir) {
      pruneOldEntries(logsDir, { maxCount: 100, maxAgeMs: 7 * 86400_000 });
    }
  } else {
    if (rawLogPath) {
      try { fs.unlinkSync(rawLogPath); } catch {}
    }
    await writeStreamAll(process.stdout, combined);
  }

  process.exitCode = exitCode;
}

run().catch(async (err) => {
  try {
    await writeStreamAll(process.stderr, `[run-compact error] ${err?.message || String(err)}\n`);
  } catch {}
  process.exitCode = 1;
});
