import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { packContext } from '../server/lib/packer.mjs';
import { sha256Text } from '../server/lib/paths.mjs';
import { foldToSkeleton } from '../server/lib/treesitter.mjs';

function makeTempEnv() {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'oneshot-packer-ws-'));
  const dataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'oneshot-packer-data-'));
  return {
    root,
    dataDir,
    cleanup() {
      fs.rmSync(root, { recursive: true, force: true });
      fs.rmSync(dataDir, { recursive: true, force: true });
    },
  };
}

function writeRel(root, rel, content) {
  const abs = path.join(root, rel);
  fs.mkdirSync(path.dirname(abs), { recursive: true });
  fs.writeFileSync(abs, content, 'utf8');
}

test('Tree-sitter skeleton folding works on TS, Python, and Kotlin including CJK comments', async () => {
  const tsCode = [
    `import { helper } from './helper';`,
    `// 中文注释验证 UTF-16 索引对齐`,
    `export class OrderService {`,
    `  calculateTotal(items: number[]): number {`,
    `    let sum = 0;`,
    `    for (const x of items) {`,
    `      sum += x;`,
    `    }`,
    `    return sum;`,
    `  }`,
    `}`,
    ``,
  ].join('\n');
  const tsFolded = await foldToSkeleton(tsCode, 'src/order.ts');
  assert.equal(tsFolded.language, 'typescript');
  assert.ok(tsFolded.foldedCount >= 1);
  assert.match(tsFolded.text, /calculateTotal\(items: number\[\]\): number \{ \/\* \.\.\. \[folded \d+ lines\] \.\.\. \*\/ \}/);
  assert.doesNotMatch(tsFolded.text, /sum \+= x/);

  const pyCode = [
    `def compute_tax(amount: float) -> float:`,
    `    """Calculate VAT."""`,
    `    rate = 0.13`,
    `    subtotal = amount * rate`,
    `    rounded = round(subtotal, 2)`,
    `    return rounded`,
    ``,
  ].join('\n');
  const pyFolded = await foldToSkeleton(pyCode, 'src/tax.py');
  assert.equal(pyFolded.language, 'python');
  assert.ok(pyFolded.foldedCount >= 1);
  assert.match(pyFolded.text, /"""Calculate VAT\."""/);
  assert.match(pyFolded.text, /# \.\.\. \[folded \d+ lines\]/);
  assert.doesNotMatch(pyFolded.text, /subtotal = amount/);

  const ktCode = [
    `package com.example.tavern`,
    ``,
    `class TavernEngine {`,
    `    fun processTurn(input: String): String {`,
    `        val trimmed = input.trim()`,
    `        val upper = trimmed.uppercase()`,
    `        val tagged = "[\$upper]"`,
    `        return tagged`,
    `    }`,
    `}`,
    ``,
  ].join('\n');
  const ktFolded = await foldToSkeleton(ktCode, 'src/TavernEngine.kt');
  assert.equal(ktFolded.language, 'kotlin');
  assert.ok(ktFolded.foldedCount >= 1);
  assert.match(ktFolded.text, /fun processTurn\(input: String\): String \{ \/\* \.\.\. \[folded \d+ lines\] \.\.\. \*\/ \}/);
  assert.doesNotMatch(ktFolded.text, /val tagged/);
});

test('pack_context discover + pack + auto_deps + secret filtering + Selective Hashline + Append-Only Delta', async () => {
  const env = makeTempEnv();
  try {
    writeRel(env.root, '.gitignore', 'ignored_dir/\n*.log\n');
    writeRel(env.root, 'ignored_dir/skip.ts', 'export const ignored = 1;\n');
    const fakeOpenAiKey = ['sk', 'proj', 'abcdefghijklmnopqrstuvwxyz123456'].join('-');
    const fakeGhToken = ['ghp', '1234567890abcdefghijklmnopqrstuvwxyzABCD'].join('_');
    writeRel(env.root, '.env', `OPENAI_API_KEY=${fakeOpenAiKey}\n`);
    writeRel(env.root, 'src/dep.ts', [
      `export function computeTax(amount: number): number {`,
      `  const rate = 0.13;`,
      `  const subtotal = amount * rate;`,
      `  const fee = 2.5;`,
      `  return subtotal + fee;`,
      `}`,
      ``,
    ].join('\n'));
    writeRel(env.root, 'src/order.ts', [
      `import { computeTax } from './dep';`,
      `export const sampleLeak = "${fakeGhToken}";`,
      `export function checkout(price: number): number {`,
      `  return price + computeTax(price);`,
      `}`,
      ``,
    ].join('\n'));

    // 1. Discover mode
    const disc = await packContext({
      mode: 'discover',
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      query: 'checkout',
    });
    assert.equal(disc.mode, 'discover');
    assert.ok(disc.candidates.some((c) => c.path === 'src/order.ts'));
    assert.ok(!disc.candidates.some((c) => c.path.includes('.env')));
    assert.ok(!disc.candidates.some((c) => c.path.includes('ignored_dir')));

    // 2. Pack mode (auto_deps pulls src/dep.ts as Tier 2 skeleton; Selective Hashline ONLY on Tier 1)
    const packed = await packContext({
      mode: 'pack',
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      targets: ['src/order.ts'],
      auto_deps: true,
      format: 'auto',
    });
    assert.equal(packed.edit_format, 'selective_hashline');
    assert.deepEqual(packed.target_files, ['src/order.ts']);
    assert.ok(packed.skeleton_files.includes('src/dep.ts'));
    assert.ok(packed.warnings.some((w) => w.includes('Redacted secrets')));

    const xmlBeforeDelta = fs.readFileSync(packed.bundle_path, 'utf8');
    const xmlShaBefore = sha256Text(xmlBeforeDelta);

    // Inline secret redacted in bundle
    assert.doesNotMatch(xmlBeforeDelta, new RegExp(fakeGhToken.slice(0, 14)));
    assert.match(xmlBeforeDelta, /\[REDACTED_GITHUB_TOKEN\]/);
    // Tier 1 has line:hh| Hashline anchors
    assert.match(xmlBeforeDelta, /1:[0-9a-f]{2}\|import \{ computeTax \}/);
    // Tier 2 skeleton folded & NO Hashline anchors
    assert.match(xmlBeforeDelta, /tier="skeleton"[\s\S]*?\[folded \d+ lines\]/);
    assert.doesNotMatch(xmlBeforeDelta, /tier="skeleton"[\s\S]*?1:[0-9a-f]{2}\|export function computeTax/);

    // 3. Append-Only Delta mode preserves initial bundle byte-for-byte
    const delta = await packContext({
      append_to_bundle_id: packed.bundle_id,
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      need_files: ['src/dep.ts:computeTax'],
    });
    assert.equal(delta.mode, 'append_delta');
    assert.equal(delta.parent_bundle_immutable, true);
    assert.ok(delta.added_files.includes('src/dep.ts'));
    assert.equal(sha256Text(fs.readFileSync(packed.bundle_path, 'utf8')), xmlShaBefore);

    const deltaXml = fs.readFileSync(delta.bundle_path, 'utf8');
    assert.match(deltaXml, /const fee = 2\.5;/);
  } finally {
    env.cleanup();
  }
});

test('pack_context switches format to search_replace when Tier 1 target lines exceed 2000 & enforces token budget', async () => {
  const env = makeTempEnv();
  try {
    const bigLines = Array.from({ length: 2105 }, (_, i) => `export const line_${i} = ${i};`).join('\n') + '\n';
    writeRel(env.root, 'src/huge.ts', bigLines);
    writeRel(env.root, 'src/extra.ts', Array.from({ length: 120 }, (_, i) => `export function f${i}() {\n  const a = ${i};\n  const b = a + 1;\n  return b;\n}`).join('\n') + '\n');

    const packed = await packContext({
      mode: 'pack',
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      targets: ['src/huge.ts'],
      skeletons: ['src/extra.ts'],
      auto_deps: false,
      token_budget: 2000,
      soft_warn_tokens: 3000,
      format: 'auto',
    });
    assert.equal(packed.edit_format, 'search_replace');
    assert.ok(packed.warnings.some((w) => /Budget|soft warning/i.test(w)));
  } finally {
    env.cleanup();
  }
});
