import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { packContext } from '../server/lib/packer.mjs';
import { applyPatchBatch, rollbackPatch } from '../server/lib/applier.mjs';
import { lineHash2 } from '../server/lib/hashline.mjs';
import { applySearchReplaceEdits } from '../server/lib/fuzzy-patch.mjs';
import { parseSource } from '../server/lib/treesitter.mjs';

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
    assert.deepEqual(applied.syntax_checks, applied.applied_files.map(path => ({ path, status: 'ok' })));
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
    assert.deepEqual(staleAttempt.syntax_checks, []);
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

async function slicedFixture(t, lines, ranges) {
  const env = makeTempEnv();
  t.after(() => env.cleanup());
  const file = path.join(env.root, 'a.js');
  const text = lines.join('\n') + '\n';
  fs.writeFileSync(file, text);
  const opts = { workspace_root: env.root, plugin_data_dir: env.dataDir };
  const bundle = await packContext({
    ...opts, mode: 'pack', format: 'selective_hashline', targets: ['a.js'],
    slices: { 'a.js': ranges }, skip_repo_map: true, auto_deps: false,
  });
  const anchor = n => `${n}:${lineHash2(lines[n - 1])}`;
  const hunk = (start, end = start, replacement = '// updated') => ({
    start_anchor: anchor(start), end_anchor: anchor(end), replacement,
  });
  const run = (...groups) => applyPatchBatch({
    ...opts, bundle_id: bundle.bundle_id, atomic_all: true, strict_syntax_check: true,
    edits: groups.map(hunks => ({ path: 'a.js', hunks })),
  });
  return { file, text, hunk, run };
}

test('Sliced Hashline rejects a hidden gap, but commits both visible segments together', async t => {
  const f = await slicedFixture(t, ['// one', '// hidden', '// three'], [[1, 1], [3, 3]]);
  const denied = await f.run([f.hunk(1, 3)]);
  assert.equal(denied.status, 'PARTIAL_FAIL');
  assert.deepEqual(denied.syntax_checks, []);
  assert.equal(denied.batch_id, null);
  assert.doesNotMatch(JSON.stringify(denied), /\/\/ hidden|local_window/);
  assert.equal(fs.readFileSync(f.file, 'utf8'), f.text);
  const applied = await f.run([f.hunk(1)], [f.hunk(3)]);
  assert.equal(applied.status, 'SUCCESS');
  assert.deepEqual(applied.syntax_checks, [{ path: 'a.js', status: 'ok' }]);
  assert.equal(fs.readFileSync(f.file, 'utf8'), '// updated\n// hidden\n// updated\n');
});

test('A slice rejection identifies the offending entry and hunk within the discarded group', async t => {
  const f = await slicedFixture(t, ['// one', '// two', '// hidden'], [[1, 2]]);
  const r = await f.run([f.hunk(1)], [f.hunk(2), f.hunk(3)]);
  assert.equal(r.status, 'PARTIAL_FAIL');
  const [failure] = r.failed_hunks;
  assert.deepEqual(failure.affected_entry_indices, [0, 1]);
  assert.deepEqual([failure.entry_index, failure.hunk_index], [1, 1]);
  assert.equal(fs.readFileSync(f.file, 'utf8'), f.text);
});

test('Sliced syntax diagnostics keep error positions without returning hidden source', async t => {
  const f = await slicedFixture(t, ['function foo() {', '  const HIDDEN_MARKER = 1;', '}'], [[1, 1]]);
  const r = await f.run([f.hunk(1, 1, 'function foo() { return (')]);
  assert.equal(r.status, 'SYNTAX_ERROR');
  assert.deepEqual(r.syntax_checks, [{ path: 'a.js', status: 'syntax_error' }]);
  assert.ok(r.syntax_errors[0].errors.some(e => e.line === 2 && e.column > 0));
  assert.doesNotMatch(JSON.stringify(r), /HIDDEN_MARKER/);
  assert.equal(fs.readFileSync(f.file, 'utf8'), f.text);
});

function syntaxFixture(t) {
  const env = makeTempEnv();
  t.after(() => env.cleanup());
  const opts = { workspace_root: env.root, plugin_data_dir: env.dataDir };
  const run = (edits, extra = {}) => applyPatchBatch({
    ...opts, dry_run: true, strict_syntax_check: true, edits, ...extra,
  });
  return { opts, run };
}

const create = (path, content = '') => ({ path, action: 'create', content });

test('Syntax coverage is per call, including empty requests and concurrent dry runs', async t => {
  const { run } = syntaxFixture(t);
  const [empty, a, b] = await Promise.all([
    run([]), run([create('a.js')]), run([create('b.txt')]),
  ]);
  assert.equal(empty.status, 'NO_OP');
  assert.deepEqual(empty.syntax_checks, []);
  assert.notEqual(empty.syntax_checks, (await run([])).syntax_checks);
  assert.deepEqual(a.syntax_checks, [{ path: 'a.js', status: 'ok' }]);
  assert.deepEqual(b.syntax_checks, [{ path: 'b.txt', status: 'unsupported_language' }]);
});

test('Unchanged text is checked; direct and sequential deletes are not', async t => {
  const { run, opts } = syntaxFixture(t);
  const source = 'const a = 1;';
  for (const name of ['a.js', 'b.js', 'c.js']) {
    fs.writeFileSync(path.join(opts.workspace_root, name), source + '\n');
  }
  const same = { path: 'a.js', start_anchor: `1:${lineHash2(source)}`, replacement: source };
  const noop = await run([same]);
  assert.equal(noop.status, 'NO_OP');
  assert.deepEqual(noop.syntax_checks, [{ path: 'a.js', status: 'ok' }]);
  const edits = [
    create('z.txt'), { path: 'c.js', action: 'delete' }, same,
    { ...same, path: 'b.js', replacement: 'const broken = ;' }, { path: 'b.js', action: 'delete' },
  ];
  for (const skip of [true, false]) {
    const r = await run(edits, { skip_syntax_check: skip });
    assert.equal(r.status, 'DRY_RUN_OK');
    assert.deepEqual(r.unchanged_files, ['a.js']);
    assert.deepEqual(r.syntax_checks, [
      { path: 'z.txt', status: skip ? 'skipped' : 'unsupported_language' },
      { path: 'a.js', status: skip ? 'skipped' : 'ok' },
    ]);
  }
});

test('Strict mode still permits an unavailable grammar but reports it separately', async t => {
  const { run } = syntaxFixture(t);
  const exists = fs.existsSync;
  t.mock.method(fs, 'existsSync', p => path.basename(p) === 'tree-sitter-zig.wasm' ? false : exists(p));
  const r = await run([create('a.zig'), create('b.txt'), create('c.js')]);
  assert.equal(r.status, 'DRY_RUN_OK');
  assert.deepEqual(r.syntax_errors, []);
  assert.deepEqual(r.syntax_checks, [
    { path: 'a.zig', status: 'parser_unavailable' },
    { path: 'b.txt', status: 'unsupported_language' },
    { path: 'c.js', status: 'ok' },
  ]);
});

test('Skipping bypasses parsing; parser failures report no details in coverage under either policy', async t => {
  const { run } = syntaxFixture(t);
  const { tree } = await parseSource('', 'a.js');
  const proto = Object.getPrototypeOf(tree);
  tree.delete();
  const original = Object.getOwnPropertyDescriptor(proto, 'rootNode');
  let reads = 0;
  try {
    Object.defineProperty(proto, 'rootNode', { get() { reads++; throw new Error('private detail'); } });
    const edits = [create('a.js', 'const a = 1;')];
    const skipped = await run(edits, { skip_syntax_check: true });
    assert.equal(reads, 0);
    assert.equal(skipped.status, 'DRY_RUN_OK');
    assert.deepEqual(skipped.syntax_checks, [{ path: 'a.js', status: 'skipped' }]);
    for (const strict of [false, true]) {
      const r = await run(edits, { strict_syntax_check: strict });
      assert.equal(r.status, strict ? 'SYNTAX_ERROR' : 'DRY_RUN_OK');
      assert.deepEqual(r.syntax_checks, [{ path: 'a.js', status: 'parse_error' }]);
    }
    assert.ok(reads >= 2);
  } finally {
    Object.defineProperty(proto, 'rootNode', original);
  }
});

test('Coverage reflects the check stage, not the commit list or batch status', async t => {
  const { opts, run } = syntaxFixture(t);
  const edits = [
    create('bad.js', 'const bad = ;'), create('good.js', 'const good = 1;'),
    create('placeholder.js', '// [REDACTED_SECRET]'),
  ];
  const rows = [{ path: 'bad.js', status: 'syntax_error' }, { path: 'good.js', status: 'ok' }];
  const partial = { allow_partial_on_syntax_error: true, dry_run: false };
  const aborted = await run(edits, { ...partial, atomic_all: true });
  assert.equal(aborted.status, 'SYNTAX_ERROR');
  assert.deepEqual(aborted.syntax_checks, rows);
  assert.deepEqual(fs.readdirSync(opts.workspace_root), []);
  const committed = await run(edits, partial);
  assert.equal(committed.status, 'PARTIAL_FAIL');
  assert.deepEqual(committed.syntax_checks, rows);
  assert.deepEqual(committed.applied_files, ['good.js']);
  assert.deepEqual(fs.readdirSync(opts.workspace_root), ['good.js']);
  assert.equal((await rollbackPatch({ ...opts, batch_id: committed.batch_id })).status, 'RESTORED');
  assert.deepEqual(fs.readdirSync(opts.workspace_root), []);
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
