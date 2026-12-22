import {spawn} from 'node:child_process';
import {performance} from 'node:perf_hooks';
import path from 'node:path';
import {fileURLToPath} from 'node:url';
import {isMainModule} from '../server/lib/paths.mjs';

const worker = fileURLToPath(new URL('./replica-worker.mjs', import.meta.url));
const countFields = ['tests', 'passed', 'failed', 'skipped', 'cancelled', 'todo'];
const positive = n => Number.isSafeInteger(n) && n > 0;

// Detect support for denying network access; never grant --allow-net to a worker.
const required = ['--permission','--allow-net','--disable-sigusr1','--no-addons'];
const missingRunnerFlags = () => required.filter(f => !process.allowedNodeEnvironmentFlags.has(f));
const missing = missingRunnerFlags();
export const runnerSkipReason = missing.length ? `Node lacks ${missing.join(', ')}` : false;

if (isMainModule(import.meta.url)) {
  console.log(JSON.stringify({node:process.version,missing_flags:missing}));
  if (missing.length) process.exitCode = 1;
}

function readReport(bytes, exit) {
  const crash = {status:'TEST_CRASH'};
  let report;
  try { report = JSON.parse(bytes); } catch { return crash; }
  if (typeof report?.success !== 'boolean' || !countFields.every(k =>
    Number.isSafeInteger(report[k]) && report[k] >= 0 && report[k] <= 1000000)) return crash;
  const {tests, passed, failed, skipped, cancelled, todo, line, column} = report;
  if (tests !== passed + failed + skipped + cancelled + todo) return crash;
  const counts = {tests, passed, failed, skipped, cancelled, todo};
  if (!report.success || failed || cancelled) {
    return {status:'TEST_FAILED', ...counts, ...(positive(line) && {line}), ...(positive(column) && {column})};
  }
  if (exit !== 0) return crash;
  if (!passed || skipped || todo) return {status:'TEST_INCOMPLETE', ...counts};
  return {status:'PASS', ...counts};
}

function runOne(workspace, file, timeout) {
  return new Promise(resolve => {
    // Android app-private executables are started through the system linker.
    const android = process.platform === 'android';
    const env = {HOME:workspace, TMPDIR:workspace};
    if (process.platform === 'win32') {
      // Override libuv required_vars so uv_spawn never inherits host PATH or user variables.
      for (const k of ['HOMEDRIVE','HOMEPATH','LOGONSERVER','PATH','USERDOMAIN','USERNAME']) env[k] = '';
      env.TEMP = workspace;
      env.USERPROFILE = workspace;
      if (process.env.SystemRoot) env.SystemRoot = process.env.SystemRoot;
    }
    const child = spawn(android ? '/system/bin/linker64' : process.execPath, [
      ...(android ? [process.execPath] : []),
      '--permission', '--disable-sigusr1', '--no-addons', '--max-old-space-size=128',
      `--allow-fs-read=${worker}`, `--allow-fs-read=${workspace}`,
      worker, path.join(workspace, file),
    ], {
      cwd:workspace, env, shell:false,
      stdio:['ignore', 'pipe', 'pipe', 'pipe'], windowsHide:true,
    });
    let stop, total = 0, size = 0;
    const chunks = [];
    const kill = reason => {
      if (stop) return;
      stop = reason;
      child.kill('SIGKILL');
    };
    const timer = setTimeout(() => kill('TEST_TIMEOUT'), timeout);
    for (const stream of [child.stdout, child.stderr, child.stdio[3]]) {
      stream.on('error', () => kill('TEST_CRASH'));
      stream.on('data', chunk => {
        if (stop) return;
        total += chunk.length;
        if (total > 65536) return kill('TEST_OUTPUT_LIMIT');
        if (stream !== child.stdio[3]) return;
        size += chunk.length;
        if (size > 1024) return kill('TEST_OUTPUT_LIMIT');
        chunks.push(chunk);
      });
    }
    child.on('error', () => { stop ??= 'TEST_UNAVAILABLE'; });
    child.once('close', code => {
      clearTimeout(timer);
      resolve(stop ? {status:stop} : readReport(Buffer.concat(chunks), code));
    });
  });
}

export async function runReviewedTests(workspace, tests, timeoutMs) {
  if (missingRunnerFlags().length ||
      /[*,]/.test(worker + workspace) || !tests.length) return {status:'TEST_UNAVAILABLE'};
  const until = performance.now() + timeoutMs;
  let passed = 0;
  for (const [test_index, file] of tests.entries()) {
    const left = Math.ceil(until - performance.now());
    const result = left > 0 ? await runOne(workspace, file, left) : {status:'TEST_TIMEOUT'};
    if (result.status !== 'PASS') return {...result, test_index, prior_passed:passed};
    passed += result.passed;
  }
  return {status:'PASS', passed, test_files:tests.length};
}
