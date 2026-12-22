// Fixed entry point for one reviewed test file, in a separate Node process.
import {writeSync} from 'node:fs';
import {run} from 'node:test';

const file = process.argv[2];
if (!process.permission || !process.execArgv.includes('--permission') ||
    ['fs.write', 'child', 'worker', 'addons', 'net'].some(scope => process.permission.has(scope))) {
  process.exit(2);
}
if (process.platform === 'win32') {
  for (const k of ['HOMEDRIVE','HOMEPATH','LOGONSERVER','PATH','USERDOMAIN','USERNAME']) delete process.env[k];
}

let firstFailure, synthetic = 0;
for await (const {type, data} of run({files:[file], isolation:'none', concurrency:1})) {
  // Node emits a synthetic passing case for a file that registered no tests.
  if (type === 'test:pass' && data.name === file && !data.nesting) synthetic++;
  if (type === 'test:fail' && !firstFailure && data.file === file) {
    // A loader failure can report a synthetic test at 1:1. It is not an
    // assertion location and must not trigger a source repair.
    firstFailure = data.name === file ? {} : {line:data.line, column:data.column};
  }
  if (type === 'test:summary' && !data.file) {
    const {tests, passed, failed, skipped, cancelled, todo} = data.counts;
    // The parent never parses arbitrary TAP, error messages or console output.
    writeSync(3, JSON.stringify({success:data.success, tests:tests-synthetic, passed:passed-synthetic, failed, skipped,
      cancelled, todo, ...firstFailure}));
  }
}
