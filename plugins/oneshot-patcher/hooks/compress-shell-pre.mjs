#!/usr/bin/env node
/**
 * Antigravity PreToolUse hook for run_command log compression.
 *
 * Why PreToolUse (with `overwrite`) instead of PostToolUse:
 * Antigravity's PostToolUse input does not include the original stdout/stderr of
 * run_command (its `overwriteResult` replaces output blindly). Wrapping noisy
 * test/build commands via PreToolUse `overwrite` lets run-compact.mjs capture
 * full raw output to disk, preserve the exact exit code, pass short outputs
 * through untouched, and compress long passing test/build spam before it enters
 * the model's context window.
 *
 * Notice we intentionally omit `decision` so user permissions and other plugins'
 * PreToolUse policies (e.g. "ask" / "deny") are never overridden.
 */
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const RUN_COMPACT_SCRIPT = path.join(__dirname, 'run-compact.mjs');

const VERBOSE_BUILD_TEST_CMD =
  /^\s*(?:(?:npm(?:\.cmd)?|pnpm(?:\.cmd)?|yarn(?:\.cmd)?)\s+(?:test|run\s+(?:test|build|check|lint|typecheck)\b)|(?:npx(?:\.cmd)?\s+)?(?:vitest|jest|tsc|eslint|playwright)\b|node(?:\.exe)?\s+--test\b|(?:pytest|python(?:3)?\s+-m\s+(?:pytest|unittest))\b|(?:\.[\\/])?gradlew(?:\.bat)?\b|gradle\b|cargo\s+(?:test|check|build|clippy)\b|go\s+test\b|mvn(?:\.cmd)?\s+(?:test|verify|package)\b)/i;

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
  const wrapped = `node "${escapedRunner}" --b64 ${b64}`;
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

const isMain = process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url);
if (isMain) {
  main().catch(() => {
    // Always fail-open on unexpected errors
    process.stdout.write('{}\n');
  });
}
