#!/usr/bin/env node
/**
 * Antigravity PreToolUse hook for run_command log compression.
 * Intentionally omits `decision` so user permissions and other plugins' policies are never overridden.
 */
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { isMainModule } from '../server/lib/paths.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const RUN_COMPACT_SCRIPT = path.join(__dirname, 'run-compact.mjs');

const LEADING_ENV_VARS = '(?:[A-Za-z_][A-Za-z0-9_]*=[^\\s]+\\s+)*';

const VERBOSE_BUILD_TEST_CMD = new RegExp(
  `^\\s*${LEADING_ENV_VARS}(?:` +
    `(?:npm|pnpm|yarn|bun)(?:\\.cmd)?\\s+(?:--(?:prefix|filter)(?:=|\\s+)(?:"[^"]+"|'[^']+'|\\S+)\\s+)?(?:test\\b|exec\\b|run\\s+(?:test|build|check|lint|typecheck)\\b)|` +
    `(?:npx(?:\\.cmd)?\\s+)?(?:vitest|jest|tsc|eslint|playwright)\\b|` +
    `node(?:\\.exe)?\\s+(?:--test-concurrency=\\d+\\s+)?--test(?=\\s|$)|` +
    `(?:pytest|python(?:3)?\\s+-m\\s+(?:pytest|unittest)|(?:uv|poetry)\\s+run\\s+pytest)\\b|` +
    `(?:\\.[\\\\/])?gradlew(?:\\.bat)?\\b|gradle\\b|` +
    `cargo\\s+(?:test|check|build|clippy)\\b|` +
    `go\\s+test\\b|` +
    `mvn(?:\\.cmd)?\\s+(?:test|verify|package)\\b|` +
    `dotnet\\s+(?:test|build)\\b|` +
    `(?:flutter|dart|swift|mix|bazel)\\s+test\\b|` +
    `ctest\\b` +
  `)`,
  'i',
);

const COMPLEX_SHELL_SYNTAX = /[|><;&\r\n`]|(\$\()/;

export function evaluatePreToolUseHook(payload, { disableCompress = false } = {}) {
  if (disableCompress) return {};
  const toolName = String(payload?.toolCall?.name || '').toLowerCase();
  if (toolName !== 'run_command') return {};

  const cmd = String(payload?.toolCall?.args?.CommandLine || '');
  if (!cmd.trim()) return {};
  if (cmd.includes('run-compact.mjs')) return {};
  if (COMPLEX_SHELL_SYNTAX.test(cmd)) return {};
  if (!VERBOSE_BUILD_TEST_CMD.test(cmd)) return {};

  const b64 = Buffer.from(cmd, 'utf8').toString('base64');
  const escapedRunner = RUN_COMPACT_SCRIPT.replace(/"/g, '\\"');
  const quote = value => `'${value.replaceAll("'", "'\\''")}'`;
  const launcher = process.platform === 'android'
    ? `/system/bin/linker64 ${quote(process.execPath)} ${quote(RUN_COMPACT_SCRIPT)}`
    : `node "${escapedRunner}"`;
  const wrapped = `${launcher} --b64 ${b64}`;
  return {
    overwrite: {
      CommandLine: wrapped,
    },
  };
}

async function main() {
  let raw = '';
  for await (const chunk of process.stdin) {
    raw += chunk;
  }
  if (!raw.trim()) {
    process.stdout.write('{}\n');
    return;
  }
  const payload = JSON.parse(raw);
  const out = evaluatePreToolUseHook(payload, {
    disableCompress: process.env.ONESHOT_DISABLE_LOG_COMPRESS === '1',
  });
  process.stdout.write(`${JSON.stringify(out)}\n`);
}

if (isMainModule(import.meta.url)) {
  main().catch(() => {
    process.stdout.write('{}\n');
  });
}
