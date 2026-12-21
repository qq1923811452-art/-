#!/usr/bin/env node
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { spawn } from 'node:child_process';
import { compressCommandOutput } from '../server/lib/compact-log.mjs';
import { resolvePluginDataDir } from '../server/lib/paths.mjs';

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

async function run() {
  const { cmd } = parseArgs(process.argv.slice(2));
  if (!cmd.trim()) {
    process.stderr.write('[run-compact] missing command\n');
    process.exit(2);
  }

  const isWin = process.platform === 'win32';
  const shellExe = isWin ? 'powershell.exe' : '/bin/sh';
  let shellArgs;
  if (isWin) {
    const psScript = `$global:LASTEXITCODE = $null\n${cmd}\nif ($null -ne $LASTEXITCODE) { exit $LASTEXITCODE } elseif (-not $?) { exit 1 } else { exit 0 }`;
    const encoded = Buffer.from(psScript, 'utf16le').toString('base64');
    shellArgs = ['-NoProfile', '-NonInteractive', '-EncodedCommand', encoded];
  } else {
    shellArgs = ['-c', cmd];
  }

  const chunks = [];
  const child = spawn(shellExe, shellArgs, {
    cwd: process.cwd(),
    env: process.env,
    windowsHide: true,
    stdio: ['ignore', 'pipe', 'pipe'],
  });

  child.stdout.on('data', (d) => chunks.push(d));
  child.stderr.on('data', (d) => chunks.push(d));

  const exitCode = await new Promise((resolve) => {
    child.on('error', (err) => {
      chunks.push(Buffer.from(`[run-compact spawn error] ${err.message}\n`, 'utf8'));
      resolve(1);
    });
    child.on('close', (code) => resolve(typeof code === 'number' ? code : 1));
  });

  const combined = Buffer.concat(chunks).toString('utf8');
  let rawLogPath = '';

  const preview = compressCommandOutput(combined, { exitCode });
  if (preview.compressed) {
    try {
      const logsDir = path.join(resolvePluginDataDir(), 'logs');
      fs.mkdirSync(logsDir, { recursive: true });
      const ts = new Date().toISOString().replace(/[-:.TZ]/g, '').slice(0, 14);
      const id = crypto.randomBytes(2).toString('hex');
      rawLogPath = path.join(logsDir, `cmd_${ts}_${id}.log`);
      fs.writeFileSync(rawLogPath, combined, 'utf8');
    } catch {
      rawLogPath = '';
    }
    const finalRes = compressCommandOutput(combined, { exitCode, rawLogPath });
    process.stdout.write(finalRes.text.endsWith('\n') ? finalRes.text : `${finalRes.text}\n`);
  } else {
    process.stdout.write(combined);
  }

  process.exit(exitCode);
}

run();
