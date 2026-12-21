import test from 'node:test';
import assert from 'node:assert/strict';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { execFileSync } from 'node:child_process';
import { compressCommandOutput } from '../server/lib/compact-log.mjs';
import { evaluatePreToolUseHook } from '../hooks/compress-shell-pre.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const RUN_COMPACT = path.resolve(__dirname, '..', 'hooks', 'run-compact.mjs');

test('compressCommandOutput passes short output through untouched and compresses verbose failing logs', () => {
  const shortLog = 'ok 1 - fast test\n# pass 1\n';
  const shortRes = compressCommandOutput(shortLog, { exitCode: 0 });
  assert.equal(shortRes.compressed, false);
  assert.equal(shortRes.text, shortLog);

  const verboseLines = [
    ...Array.from({ length: 120 }, (_, i) => `✔ test suite case #${i} passed (2ms)`),
    `FAIL src/order.test.ts`,
    `AssertionError: expected 115 to equal 113`,
    `    at Context.<anonymous> (src/order.test.ts:42:10)`,
    ...Array.from({ length: 60 }, (_, i) => `> Task :module${i}:compileKotlin UP-TO-DATE`),
    `Tests: 1 failed, 120 passed, 121 total`,
  ];
  const comp = compressCommandOutput(verboseLines.join('\n'), {
    exitCode: 1,
    rawLogPath: '/tmp/raw.log',
  });
  assert.equal(comp.compressed, true);
  assert.ok(comp.reductionPct >= 60, `Expected >=60% reduction, got ${comp.reductionPct}%`);
  assert.match(comp.text, /AssertionError: expected 115 to equal 113/);
  assert.match(comp.text, /src\/order\.test\.ts:42:10/);
  assert.match(comp.text, /Tests: 1 failed, 120 passed, 121 total/);
  assert.match(comp.text, /full raw log: \/tmp\/raw\.log/);
});

test('build progress with diagnostic names does not hide actual errors or retain noise',()=>{
  const noise=['> Task :core-error:compileKotlin UP-TO-DATE','Compiling error_handler.cpp','Downloading expected-1.0.jar'];
  const lines=[...Array(40).fill(noise).flat(),'Compiling foo.cpp error: missing header','detail'];
  const r=compressCommandOutput(lines.join('\n'),{exitCode:1});
  assert.ok(r.compressed);
  assert.match(r.text,/error: missing header\ndetail/);
  for (const line of noise) assert.ok(!r.text.includes(line));
});

test('PreToolUse hook wraps noisy test/build commands without overriding decision and skips non-test/chained cmds', () => {
  const wrapped = evaluatePreToolUseHook({
    toolCall: { name: 'run_command', args: { CommandLine: 'npm test' } },
  });
  assert.ok(wrapped.overwrite?.CommandLine?.includes('run-compact.mjs'));
  assert.equal('decision' in wrapped, false);
  for (const CommandLine of ['npm --prefix "my app" test','pnpm --filter foo test','node --test-concurrency=1 --test']) {
    const result=evaluatePreToolUseHook({toolCall:{name:'run_command',args:{CommandLine}}});
    assert.match(result.overwrite.CommandLine,/run-compact\.mjs/);
    if (process.platform==='android') assert.match(result.overwrite.CommandLine,/^\/system\/bin\/linker64 /);
  }

  const gradleWrap = evaluatePreToolUseHook({
    toolCall: { name: 'run_command', args: { CommandLine: '.\\gradlew.bat testDebugUnitTest' } },
  });
  assert.ok(gradleWrap.overwrite?.CommandLine?.includes('--b64 '));

  // Skips non-test commands
  assert.deepEqual(
    evaluatePreToolUseHook({ toolCall: { name: 'run_command', args: { CommandLine: 'git status' } } }),
    {},
  );
  // Skips chained commands
  assert.deepEqual(
    evaluatePreToolUseHook({ toolCall: { name: 'run_command', args: { CommandLine: 'npm test ; echo done' } } }),
    {},
  );
  // Skips when already wrapped
  assert.deepEqual(
    evaluatePreToolUseHook({
      toolCall: { name: 'run_command', args: { CommandLine: wrapped.overwrite.CommandLine } },
    }),
    {},
  );
  // Respects disable flag
  assert.deepEqual(
    evaluatePreToolUseHook(
      { toolCall: { name: 'run_command', args: { CommandLine: 'npm test' } } },
      { disableCompress: true },
    ),
    {},
  );
});

test('run-compact.mjs preserves exit codes for passing and failing commands', () => {
  const okB64 = Buffer.from('node -e "console.log(\'hello-ok\')"', 'utf8').toString('base64');
  const out = execFileSync(process.execPath, [RUN_COMPACT, '--b64', okB64], { encoding: 'utf8' });
  assert.match(out, /hello-ok/);

  const failB64 = Buffer.from('node -e "console.error(\'boom-err\'); process.exit(3)"', 'utf8').toString('base64');
  let caughtCode = 0;
  try {
    execFileSync(process.execPath, [RUN_COMPACT, '--b64', failB64], { encoding: 'utf8' });
  } catch (err) {
    caughtCode = err.status;
  }
  assert.equal(caughtCode, 3);
});
