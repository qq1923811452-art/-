import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { packContext } from '../server/lib/packer.mjs';
import { applyPatchBatch, rollbackPatch } from '../server/lib/applier.mjs';
import { lineHash2 } from '../server/lib/hashline.mjs';
import { applySearchReplaceEdits } from '../server/lib/fuzzy-patch.mjs';

function makeTempEnv() {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'oneshot-applier-ws-'));
  const dataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'oneshot-applier-data-'));
  return {
    root,
    dataDir,
    cleanup() {
      fs.rmSync(root, { recursive: true, force: true });
      fs.rmSync(dataDir, { recursive: true, force: true });
    },
  };
}

test('Selective Hashline apply + optimistic concurrency conflict + atomic rollback', async () => {
  const env = makeTempEnv();
  try {
    const filePath = path.join(env.root, 'src', 'calc.ts');
    fs.mkdirSync(path.dirname(filePath), { recursive: true });
    const initial = [
      `export function add(a: number, b: number): number {`,
      `  const result = a + b;`,
      `  return result;`,
      `}`,
      ``,
    ].join('\n');
    fs.writeFileSync(filePath, initial, 'utf8');

    const packed = await packContext({
      mode: 'pack',
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      targets: ['src/calc.ts'],
      auto_deps: false,
      format: 'selective_hashline',
    });

    const line2Anchor = `2:${lineHash2('  const result = a + b;')}`;
    const line3Anchor = `3:${lineHash2('  return result;')}`;

    const applied = await applyPatchBatch({
      bundle_id: packed.bundle_id,
      plugin_data_dir: env.dataDir,
      format: 'selective_hashline',
      edits: [
        {
          path: 'src/calc.ts',
          hunks: [
            {
              start_anchor: line2Anchor,
              end_anchor: line3Anchor,
              replacement: '  return a + b + 1;',
            },
          ],
        },
        {
          path: 'src/new_helper.ts',
          action: 'create',
          content: 'export const VERSION = 2;\n',
        },
      ],
    });

    assert.equal(applied.status, 'SUCCESS');
    assert.ok(applied.batch_id);
    assert.deepEqual(applied.applied_files, ['src/calc.ts', 'src/new_helper.ts']);
    assert.match(fs.readFileSync(filePath, 'utf8'), /return a \+ b \+ 1;/);
    assert.equal(fs.readFileSync(path.join(env.root, 'src/new_helper.ts'), 'utf8'), 'export const VERSION = 2;\n');

    // Stale SHA-256 check rejects concurrent edit
    const staleAttempt = await applyPatchBatch({
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      format: 'selective_hashline',
      edits: [
        {
          path: 'src/calc.ts',
          expected_sha256: '0000000000000000000000000000000000000000000000000000000000000000',
          hunks: [{ start_anchor: line2Anchor, replacement: '  return 0;' }],
        },
      ],
    });
    assert.equal(staleAttempt.status, 'STALE_CONFLICT');
    assert.equal(staleAttempt.applied_files.length, 0);

    // Atomic rollback restores modified file byte-for-byte & deletes newly created file
    const rolled = await rollbackPatch({
      batch_id: applied.batch_id,
      plugin_data_dir: env.dataDir,
    });
    assert.equal(rolled.status, 'RESTORED');
    assert.equal(fs.readFileSync(filePath, 'utf8'), initial);
    assert.equal(fs.existsSync(path.join(env.root, 'src/new_helper.ts')), false);
  } finally {
    env.cleanup();
  }
});

test('4-tier cascading fuzzy SEARCH/REPLACE matcher handles exact, rtrim, reindent, and Levenshtein >= 0.92', () => {
  const source = [
    `function demo() {`,
    `\tconst alphaValue = computeFirstValue(100);   `,
    `\tif (alphaValue > 50) {`,
    `\t\tconsole.log("Threshold exceeded safely");`,
    `\t}`,
    `\treturn alphaValue;`,
    `}`,
    ``,
  ].join('\n');

  // Tier 2 (trailing whitespace) + Tier 3 (indentation mismatch tabs vs spaces, preserves tabs!)
  const resTier3 = applySearchReplaceEdits(source, [
    {
      search: [
        `  if (alphaValue > 50) {`,
        `    console.log("Threshold exceeded safely");`,
        `  }`,
      ].join('\n'),
      replace: [
        `  if (alphaValue >= 50) {`,
        `    console.log("Updated threshold");`,
        `  }`,
      ].join('\n'),
    },
  ]);
  assert.equal(resTier3.ok, true);
  assert.equal(resTier3.matchTiers[0].tier, 3);
  assert.match(resTier3.content, /\tif \(alphaValue >= 50\) \{\n\t\tconsole\.log\("Updated threshold"\);/);

  // Tier 4 (minor 1-char typo in search block, >= 0.92 similarity)
  const resTier4 = applySearchReplaceEdits(source, [
    {
      start_line: 3,
      search: [
        `\tif (alphaValue > 50) {`,
        `\t\tconsole.log("Threshold exceedd safely");`,
        `\t}`,
      ].join('\n'),
      replace: [
        `\tif (alphaValue > 60) {`,
        `\t\tconsole.log("Fuzzy matched");`,
        `\t}`,
      ].join('\n'),
    },
  ]);
  assert.equal(resTier4.ok, true);
  assert.equal(resTier4.matchTiers[0].tier, 4);
  assert.ok(resTier4.matchTiers[0].similarity >= 0.92);
  assert.match(resTier4.content, /Fuzzy matched/);

  // Below threshold (< 0.92) cleanly fails without corrupting file
  const resFail = applySearchReplaceEdits(source, [
    {
      search: 'completelyUnrelatedCodeBlockThatDoesNotExistAnywhere();',
      replace: 'nope();',
    },
  ]);
  assert.equal(resFail.ok, false);
  assert.equal(resFail.content, source);
});

test('In-memory Tree-sitter syntax pre-check blocks broken syntax before touching disk', async () => {
  const env = makeTempEnv();
  try {
    const ktPath = path.join(env.root, 'App.kt');
    const origKt = `class App {\n    fun greet(): String {\n        return "hi"\n    }\n}\n`;
    fs.writeFileSync(ktPath, origKt, 'utf8');

    const res = await applyPatchBatch({
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      format: 'search_replace',
      edits: [
        {
          path: 'App.kt',
          hunks: [
            {
              search: '        return "hi"\n    }',
              replace: '        return "hi" {{{ // broken brace',
            },
          ],
        },
      ],
    });

    assert.equal(res.status, 'SYNTAX_ERROR');
    assert.equal(res.applied_files.length, 0);
    assert.equal(res.syntax_errors.length, 1);
    assert.equal(res.syntax_errors[0].language, 'kotlin');
    // Disk file untouched!
    assert.equal(fs.readFileSync(ktPath, 'utf8'), origKt);
  } finally {
    env.cleanup();
  }
});

test('CRLF line endings are strictly preserved (no bare LF drift) across Hashline and SEARCH/REPLACE', async () => {
  const env = makeTempEnv();
  try {
    const filePath = path.join(env.root, 'win.ts');
    const origCrlf = 'export const a = 1;\r\nexport const b = 2;\r\nexport const c = 3;\r\n';
    fs.writeFileSync(filePath, origCrlf, 'utf8');

    const anchor2 = `2:${lineHash2('export const b = 2;')}`;
    const r1 = await applyPatchBatch({
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      format: 'selective_hashline',
      edits: [{ path: 'win.ts', hunks: [{ start_anchor: anchor2, replacement: 'export const b = 20;' }] }],
    });
    assert.equal(r1.status, 'SUCCESS');
    const after1 = fs.readFileSync(filePath, 'utf8');
    assert.equal(after1, 'export const a = 1;\r\nexport const b = 20;\r\nexport const c = 3;\r\n');
    assert.equal(/(?<!\r)\n/.test(after1), false, 'Must not contain bare LF after Hashline edit');

    const r2 = await applyPatchBatch({
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      format: 'search_replace',
      edits: [{ path: 'win.ts', hunks: [{ search: 'export const c = 3;', replace: 'export const c = 30;' }] }],
    });
    assert.equal(r2.status, 'SUCCESS');
    const after2 = fs.readFileSync(filePath, 'utf8');
    assert.equal(after2, 'export const a = 1;\r\nexport const b = 20;\r\nexport const c = 30;\r\n');
    assert.equal(/(?<!\r)\n/.test(after2), false, 'Must not contain bare LF after SEARCH/REPLACE edit');
  } finally {
    env.cleanup();
  }
});

test('Incremental syntax pre-check allows editing files with pre-existing baseline AST quirks but blocks net-new errors', async () => {
  const env = makeTempEnv();
  try {
    const ktPath = path.join(env.root, 'Quirk.kt');
    // Pre-existing 1 baseline syntax quirk on line 2, clean function on line 5
    const origWithBaselineErr = [
      `class Quirk {`,
      `    val weird = @@@`,
      `    fun label(): String {`,
      `        return "v1"`,
      `    }`,
      `}`,
      ``,
    ].join('\n');
    fs.writeFileSync(ktPath, origWithBaselineErr, 'utf8');

    // Clean edit that does NOT increase ERROR count must pass
    const okRes = await applyPatchBatch({
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      format: 'search_replace',
      edits: [{ path: 'Quirk.kt', hunks: [{ search: '        return "v1"', replace: '        return "v2"' }] }],
    });
    assert.equal(okRes.status, 'SUCCESS');
    assert.match(fs.readFileSync(ktPath, 'utf8'), /return "v2"/);

    // Edit that introduces a NET-NEW syntax error must still be blocked
    const badRes = await applyPatchBatch({
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      format: 'search_replace',
      edits: [{ path: 'Quirk.kt', hunks: [{ search: '        return "v2"', replace: '        return "v3" {{{' }] }],
    });
    assert.equal(badRes.status, 'SYNTAX_ERROR');
  } finally {
    env.cleanup();
  }
});
