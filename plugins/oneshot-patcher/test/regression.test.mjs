import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { spawnSync } from 'node:child_process';
import { packContext, loadBundleMeta } from '../server/lib/packer.mjs';
import { applyPatchBatch, rollbackPatch } from '../server/lib/applier.mjs';
import { applyHashlineEdits, lineHash2 } from '../server/lib/hashline.mjs';
import { applySearchReplaceEdits, parseSearchReplaceBlocks } from '../server/lib/fuzzy-patch.mjs';
import { compressCommandOutput } from '../server/lib/compact-log.mjs';
import { analyzeFileAst, buildDependencyGraphAndRepoMap, checkSyntaxDiff } from '../server/lib/treesitter.mjs';
import { globToRegExp, listWorkspaceFiles } from '../server/lib/ripgrep.mjs';
import { atomicWriteBuffer, sha256Text } from '../server/lib/paths.mjs';
import {redactSecrets} from '../server/lib/secrets.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const RUN_COMPACT = path.resolve(__dirname, '..', 'hooks', 'run-compact.mjs');

test('Hashline boundary insertions precede replacements regardless of hunk order',()=>{
  const src='a\nb\n', a=`1:${lineHash2('a')}`, b=`2:${lineHash2('b')}`;
  for (const [where,start_anchor,expected] of [
    [{after_anchor:a},b,'a\nx\ny\nz\n'],[{insert_at_top:true},a,'x\ny\nz\nb\n']
  ]) {
    const inserts=['x','y'].map(replacement=>({...where,replacement}));
    const change={start_anchor,replacement:'z'};
    for(const edits of [[...inserts,change],[change,...inserts]]) {
      assert.equal(applyHashlineEdits(src,edits).content,expected);
    }
  }
  assert.equal(applyHashlineEdits(src,[{start_anchor:a,end_anchor:b,replacement:'z'},
    {after_anchor:a,replacement:'x'}]).ok,false);
});

test('SEARCH preserves explicit final blank lines but rejects a truly empty search',()=>{
  const run=rows=>applySearchReplaceEdits('a\r\n\r\nb\r\n',[{diff:
    ['<<<<<<< SEARCH',...rows,'=======','x','>>>>>>> REPLACE'].join('\r\n')}]);
  assert.equal(run(['a','']).content,'x\r\nb\r\n');
  assert.equal(run(['']).content,'a\r\nx\r\nb\r\n');
  assert.equal(run([]).ok,false);
});

function makeTempEnv() {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'oneshot-reg-ws-'));
  const dataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'oneshot-reg-data-'));
  return {
    root,
    dataDir,
    cleanup() {
      fs.rmSync(root, { recursive: true, force: true });
      fs.rmSync(dataDir, { recursive: true, force: true });
    },
  };
}

test('exclusive writes never retry a denied publish guard; blocked Android links stage no large payload',t=>{
  const f=makeTempEnv();
  t.after(f.cleanup);
  const file=path.join(f.root,'out');
  const bytes=Buffer.alloc(128*1024,1);
  const deny=()=>Object.assign(new Error('denied'),{code:'EACCES'});
  let calls=0;
  assert.throws(()=>atomicWriteBuffer(file,bytes,{exclusive:true,beforePublish(){
    if (++calls===1) throw deny();
  }}),/denied/);
  assert.equal(calls,1);
  assert.deepEqual(fs.readdirSync(f.root),[]);
  const sizes=[];
  t.mock.method(fs,'linkSync',p=>{sizes.push(fs.statSync(p).size);throw deny();});
  atomicWriteBuffer(file,bytes,{exclusive:true});
  assert.deepEqual(sizes,[process.platform==='android'?0:bytes.length]);
  assert.deepEqual(fs.readFileSync(file),bytes);
  assert.throws(()=>atomicWriteBuffer(file,'other',{exclusive:true}),{code:'EEXIST'});
  assert.deepEqual(fs.readdirSync(f.root),['out']);
});

test('applier groups multiple entries targeting the same file without silent overwrite', async () => {
  const env = makeTempEnv();
  try {
    const p = path.join(env.root, 'a.ts');
    fs.writeFileSync(p, 'export const a = 1;\nexport const b = 2;\nexport const c = 3;\n', 'utf8');

    const res = await applyPatchBatch({
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      format: 'selective_hashline',
      edits: [
        { path: 'a.ts', hunks: [{ start_anchor: `1:${lineHash2('export const a = 1;')}`, replacement: 'export const a = 10;' }] },
        { path: 'a.ts', hunks: [{ start_anchor: `3:${lineHash2('export const c = 3;')}`, replacement: 'export const c = 30;' }] },
      ],
    });
    assert.equal(res.status, 'SUCCESS');
    assert.equal(fs.readFileSync(p, 'utf8'), 'export const a = 10;\nexport const b = 2;\nexport const c = 30;\n');
  } finally {
    env.cleanup();
  }
});

test('PGP blocks and unquoted config secrets are redacted without shifting source lines',()=>{
  const marker='Z'.repeat(20);
  const rows=['-----BEGIN PGP PRIVATE KEY BLOCK-----',marker,'-----END PGP PRIVATE KEY BLOCK-----',
    `service.apiKey=${marker}`,`  client_secret: ${marker} # hidden`,'password: ${SECRET_FROM_ENV}'];
  const out=redactSecrets(rows.join('\r\n'));
  assert.deepEqual([...out.redactedLines],[1,2,3,4,5]);
  assert.equal(out.text.split('\r\n').length,rows.length);
  assert.ok(!out.text.includes(marker));
  assert.ok(out.text.endsWith(rows.at(-1)));
});

test('multiline private key redaction preserves line numbers & blocks placeholder write-back', async () => {
  const env = makeTempEnv();
  try {
    const p = path.join(env.root, 'keys.ts');
    const orig = [
      'const pem = `',
      '-----BEGIN RSA PRIVATE KEY-----',
      'MIIEowIBAAKCAQEAline1',
      'MIIEowIBAAKCAQEAline2',
      '-----END RSA PRIVATE KEY-----',
      '`;',
      'export const version = 1;',
      '',
    ].join('\n');
    fs.writeFileSync(p, orig, 'utf8');

    const packed = await packContext({
      mode: 'pack',
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      targets: ['keys.ts'],
      auto_deps: false,
      format: 'selective_hashline',
    });

    const xml = fs.readFileSync(packed.bundle_path, 'utf8');
    // Line 7 must remain line 7 despite multiline redaction on lines 2-5!
    const anchor7 = `7:${lineHash2('export const version = 1;')}`;
    assert.ok(xml.includes(`${anchor7}|export const version = 1;`));

    // Attempting to write [REDACTED_PRIVATE_KEY] back to disk must be rejected
    const badRes = await applyPatchBatch({
      bundle_id: packed.bundle_id,
      plugin_data_dir: env.dataDir,
      format: 'selective_hashline',
      edits: [{ path: 'keys.ts', hunks: [{ start_anchor: anchor7, replacement: 'export const version = "[REDACTED_PRIVATE_KEY]";' }] }],
    });
    assert.equal(badRes.status, 'PARTIAL_FAIL');
    assert.equal(fs.readFileSync(p, 'utf8'), orig);

    // Legitimate edit below redacted block succeeds and preserves real key on disk
    const okRes = await applyPatchBatch({
      bundle_id: packed.bundle_id,
      plugin_data_dir: env.dataDir,
      format: 'selective_hashline',
      edits: [{ path: 'keys.ts', hunks: [{ start_anchor: anchor7, replacement: 'export const version = 2;' }] }],
    });
    assert.equal(okRes.status, 'SUCCESS');
    const updated = fs.readFileSync(p, 'utf8');
    assert.match(updated, /MIIEowIBAAKCAQEAline1/);
    assert.match(updated, /export const version = 2;/);
  } finally {
    env.cleanup();
  }
});

test('parseSearchReplaceBlocks handles empty REPLACE (deletion), multiple blocks, and 4-space reindent', () => {
  const diff = [
    '<<<<<<< SEARCH',
    'deleteMe();',
    '=======',
    '>>>>>>> REPLACE',
    '<<<<<<< SEARCH',
    'keepMe();',
    '=======',
    'keptAndUpdated();',
    '>>>>>>> REPLACE',
  ].join('\n');
  const blocks = parseSearchReplaceBlocks(diff);
  assert.equal(blocks.length, 2);
  assert.equal(blocks[0].replace, '');
  assert.equal(blocks[1].replace, 'keptAndUpdated();');

  const applied = applySearchReplaceEdits('deleteMe();\nkeepMe();\n', [{ diff }]);
  assert.equal(applied.ok, true);
  assert.equal(applied.content, 'keptAndUpdated();\n');

  // 4-space search against tab-indented file should turn 4 extra spaces into ONE tab, not two!
  const tabFile = 'function f() {\n\tif (ok) {\n\t\twork();\n\t}\n}\n';
  const reind = applySearchReplaceEdits(tabFile, [
    {
      search: '    if (ok) {\n        work();\n    }',
      replace: '    if (ok) {\n        workHarder();\n    }',
    },
  ]);
  assert.equal(reind.ok, true);
  assert.equal(reind.content, 'function f() {\n\tif (ok) {\n\t\tworkHarder();\n\t}\n}\n');
});

test('Hashline supports start_anchor 0:00, strips echoed prefixes, and returns local_window on failure', () => {
  const src = 'const a = 1;\nconst b = 2;\n';
  const topRes = applyHashlineEdits(src, [{ start_anchor: '0:00', replacement: '// header' }]);
  assert.equal(topRes.ok, true);
  assert.equal(topRes.content, '// header\nconst a = 1;\nconst b = 2;\n');

  const echoRes = applyHashlineEdits(src, [
    { start_anchor: `2:${lineHash2('const b = 2;')}`, replacement: '2:ff|const b = 20;' },
  ]);
  assert.equal(echoRes.ok, true);
  assert.equal(echoRes.content, 'const a = 1;\nconst b = 20;\n');

  const failRes = applyHashlineEdits(src, [{ start_anchor: '2:00', replacement: 'const b = 9;' }]);
  assert.equal(failRes.ok, false);
  assert.ok(failRes.failures[0].local_window?.snippet.includes('const b = 2;'));
});

test('SYNTAX_ERROR aborts multi-file batch atomically & rollback guards post-patch edits', async () => {
  const env = makeTempEnv();
  try {
    const goodPath = path.join(env.root, 'good.ts');
    const badPath = path.join(env.root, 'bad.ts');
    fs.writeFileSync(goodPath, 'export const x = 1;\n', 'utf8');
    fs.writeFileSync(badPath, 'export const y = 2;\n', 'utf8');

    const res = await applyPatchBatch({
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      format: 'search_replace',
      edits: [
        { path: 'good.ts', hunks: [{ search: 'export const x = 1;', replace: 'export const x = 10;' }] },
        { path: 'bad.ts', hunks: [{ search: 'export const y = 2;', replace: 'export const y = {{{' }] },
      ],
    });
    assert.equal(res.status, 'SYNTAX_ERROR');
    assert.equal(res.applied_files.length, 0);
    assert.equal(fs.readFileSync(goodPath, 'utf8'), 'export const x = 1;\n');

    const ok = await applyPatchBatch({
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      format: 'search_replace',
      edits: [{ path: 'good.ts', hunks: [{ search: 'export const x = 1;', replace: 'export const x = 10;' }] }],
    });
    assert.equal(ok.status, 'SUCCESS');
    fs.writeFileSync(goodPath, 'export const x = 999;\n', 'utf8');

    const guarded = await rollbackPatch({ batch_id: ok.batch_id, plugin_data_dir: env.dataDir });
    assert.equal(guarded.status, 'MODIFIED_SINCE_BATCH');
    assert.equal(fs.readFileSync(goodPath, 'utf8'), 'export const x = 999;\n');

    const forced = await rollbackPatch({ batch_id: ok.batch_id, force: true, plugin_data_dir: env.dataDir });
    assert.equal(forced.status, 'RESTORED');
    assert.equal(fs.readFileSync(goodPath, 'utf8'), 'export const x = 1;\n');
  } finally {
    env.cleanup();
  }
});

test('compact-log properly compresses verbose pytest PASSED and cargo ok logs', () => {
  const pytestLines = [
    ...Array.from({ length: 120 }, (_, i) => `tests/test_api.py::test_case_${i} PASSED [ 50%]`),
    'FAILED tests/test_api.py::test_broken - AssertionError: assert 1 == 2',
    '=== 1 failed, 120 passed in 2.15s ===',
  ];
  const pyComp = compressCommandOutput(pytestLines.join('\n'), { exitCode: 1 });
  assert.equal(pyComp.compressed, true);
  assert.ok(pyComp.reductionPct >= 75, `pytest reduction was ${pyComp.reductionPct}%`);
  assert.match(pyComp.text, /FAILED tests\/test_api\.py::test_broken/);
  assert.match(pyComp.text, /1 failed, 120 passed/);

  const cargoLines = [
    ...Array.from({ length: 120 }, (_, i) => `test core::math::case_${i} ... ok`),
    'test core::math::overflow ... FAILED',
    'test result: FAILED. 120 passed; 1 failed; 0 ignored',
  ];
  const rsComp = compressCommandOutput(cargoLines.join('\n'), { exitCode: 1 });
  assert.equal(rsComp.compressed, true);
  assert.ok(rsComp.reductionPct >= 75, `cargo reduction was ${rsComp.reductionPct}%`);
  assert.match(rsComp.text, /core::math::overflow \.\.\. FAILED/);
});

test('C++ header diff chooses one grammar; C comments and strings do not select C++',async()=>{
  const c='/* class Sample {}; */\n// template<T>\nconst char *s="ns::x";\nint x;\n';
  const cpp='namespace Core { template<class T> class Box { T value; }; }\n';
  assert.equal((await analyzeFileAst(c,'x.h')).language,'c');
  const added=await checkSyntaxDiff(c,c+cpp,'x.h');
  assert.equal(added.language,'cpp');
  assert.equal(added.status,'ok');
  assert.equal((await checkSyntaxDiff(cpp,c,'x.h')).language,'cpp');
  assert.equal((await checkSyntaxDiff(cpp,cpp+'class X {','x.h')).status,'syntax_error');
  assert.deepEqual((await analyzeFileAst('using A.B;\nglobal using static C.D;\nusing Foo = global::E.F;','A.cs')).imports,
    ['A.B','C.D','E.F']);
});

test('broad includes cannot restore nested build products or minified scripts',async t=>{
  const f=makeTempEnv();
  t.after(f.cleanup);
  for (const file of ['ok.js','a.min.js','build/b.js','src/build/b.js','src/node_modules/n.js']) {
    const abs=path.join(f.root,file);
    fs.mkdirSync(path.dirname(abs),{recursive:true});
    fs.writeFileSync(abs,'ok');
  }
  const r=await listWorkspaceFiles(f.root,{include:['**/*.js']});
  assert.deepEqual(r.files,['ok.js']);
});

test('C++ header and Rust crate:: imports resolve properly in dependency graph', async () => {
  const env = makeTempEnv();
  try {
    fs.mkdirSync(path.join(env.root, 'include/foo'), { recursive: true });
    fs.mkdirSync(path.join(env.root, 'src'), { recursive: true });
    fs.writeFileSync(path.join(env.root, 'include/foo/bar.h'), 'int add(int a, int b);\n', 'utf8');
    fs.writeFileSync(path.join(env.root, 'src/main.cpp'), '#include "foo/bar.h"\nint main() { return add(1, 2); }\n', 'utf8');
    fs.writeFileSync(path.join(env.root, 'src/engine.rs'), 'pub fn run() {}\n', 'utf8');
    fs.writeFileSync(path.join(env.root, 'src/lib.rs'), 'use crate::engine::run;\npub fn boot() { run(); }\n', 'utf8');

    const files = ['include/foo/bar.h', 'src/main.cpp', 'src/engine.rs', 'src/lib.rs'];
    const graph = await buildDependencyGraphAndRepoMap(env.root, files, { seedFiles: ['src/main.cpp', 'src/lib.rs'] });
    assert.ok(graph.adjOut.get('src/main.cpp')?.has('include/foo/bar.h'));
    assert.ok(graph.adjOut.get('src/lib.rs')?.has('src/engine.rs'));
  } finally {
    env.cleanup();
  }
});

// =============================================================================
// Additional Regression Tests (Review Findings, R15 Positive, R24/R26, G01/G03)
// =============================================================================

test('Tier 4 fuzzy matcher avoids false ambiguity on 1-line-shifted long unique block while rejecting ties', () => {
  const uniqueBody = Array.from(
    { length: 40 },
    (_, i) => `  const stage_${String(i).padStart(2, '0')} = transformMetric_${i}(input_${i}, ${i * 17});`,
  );
  const source = ['function pipeline() {', '', ...uniqueBody, '', '  return stage_39;', '}', ''].join('\n');
  const searchLines = ['', ...uniqueBody, ''];
  // Introduce a 1-char typo inside line 20 so Tier 1-3 fail and Tier 4 handles it
  searchLines[20] = searchLines[20].replace('transformMetric', 'transfrmMetric');
  const replaceLines = ['', ...uniqueBody.map((l, i) => (i === 19 ? `${l} // updated` : l)), ''];

  const res = applySearchReplaceEdits(source, [
    { search: searchLines.join('\n'), replace: replaceLines.join('\n') },
  ]);
  assert.equal(res.ok, true);
  assert.equal(res.matchTiers[0].tier, 4);
  assert.match(res.content, /\/\/ updated/);

  // Genuinely overlapping identical candidates still trigger ambiguity
  const line = 'console.log("Hello, world");\n';
  const ambig = applySearchReplaceEdits(line.repeat(3), [
    { search: line + line.replace('Hello', 'Hallo'), replace: 'one' },
  ]);
  assert.equal(ambig.ok, false);
});

test('path traversal IDs are rejected across loadBundleMeta, append_delta, apply, and rollback', async () => {
  const env = makeTempEnv();
  try {
    fs.writeFileSync(path.join(env.root, 'a.txt'), 'hello\n', 'utf8');

    assert.throws(() => loadBundleMeta('../../escape', env.dataDir), /Invalid bundle_id/i);
    await assert.rejects(
      () => packContext({
        append_to_bundle_id: '../outside',
        workspace_root: env.root,
        plugin_data_dir: env.dataDir,
        need_files: ['a.txt'],
      }),
      /Invalid bundle_id/i,
    );
    await assert.rejects(
      () => applyPatchBatch({
        bundle_id: '../outside',
        workspace_root: env.root,
        plugin_data_dir: env.dataDir,
        edits: [{ path: 'a.txt', search: 'hello', replace: 'world' }],
      }),
      /Invalid bundle_id/i,
    );
    await assert.rejects(
      () => applyPatchBatch({
        delta_id: '../outside-delta-1',
        workspace_root: env.root,
        plugin_data_dir: env.dataDir,
        edits: [{ path: 'a.txt', search: 'hello', replace: 'world' }],
      }),
      /Invalid delta_id/i,
    );
    await assert.rejects(
      () => rollbackPatch({ batch_id: '../../escape', plugin_data_dir: env.dataDir }),
      /Invalid batch_id/i,
    );
  } finally {
    env.cleanup();
  }
});

test('run-compact.mjs preserves UTF-8 boundaries and tail errors above 12MB and flushes 1MB single-line output', () => {
  const env = makeTempEnv();
  try {
    const runNodeScript = (fileName, source) => {
      fs.writeFileSync(path.join(env.root, fileName), source, 'utf8');
      return process.platform === 'win32'
        ? `& '${process.execPath.replace(/'/g, "''")}' ${fileName}`
        : `${JSON.stringify(process.execPath)} ${fileName}`;
    };

    // 1. >12 MB output with multibyte UTF-8 & fatal error at tail
    const bigScript = [
      "const chunk = Buffer.from('ok 1 中文测试\\n'.repeat(512));",
      'let i = 0;',
      '(function pump() {',
      '  while (i < 1600) {',
      '    i++;',
      '    if (!process.stdout.write(chunk)) { process.stdout.once("drain", pump); return; }',
      '  }',
      '  process.stdout.end("FATAL_TAIL_MARKER: build failed\\n", () => { process.exitCode = 1; });',
      '})();',
    ].join('\n') + '\n';
    const bigCmd = runNodeScript('big.mjs', bigScript);
    const bigB64 = Buffer.from(bigCmd, 'utf8').toString('base64');
    const bigRes = spawnSync(process.execPath, [RUN_COMPACT, '--b64', bigB64], {
      cwd: env.root,
      env: { ...process.env, PLUGIN_DATA_DIR: env.dataDir },
      encoding: 'utf8',
      timeout: 30000,
    });
    assert.equal(bigRes.status, 1, bigRes.stderr);
    assert.match(bigRes.stdout, /FATAL_TAIL_MARKER: build failed/);
    assert.equal(bigRes.stdout.match(/omitted \d+ middle bytes/g)?.length,1);
    assert.equal(bigRes.stdout.includes('\uFFFD'), false, 'Must not contain broken UTF-8 replacement chars');
    const logMatch = bigRes.stdout.match(/full raw log:\s*([^\s,\]]+)/);
    assert.ok(logMatch && fs.existsSync(logMatch[1]), 'Full raw log file must exist on disk');
    assert.ok(fs.statSync(logMatch[1]).size > 12 * 1024 * 1024, 'Raw log must hold complete >12MB output');
    if (process.platform !== 'win32') assert.equal(fs.statSync(logMatch[1]).mode & 0o077,0);

    // 2. ~1 MB single-line output flushes end marker completely before exit
    const oneLineScript = "process.stdout.write('START_MARKER_' + 'a'.repeat(1024 * 1024) + '_END_MARKER\\n');\n";
    const oneLineCmd = runNodeScript('oneline.mjs', oneLineScript);
    const oneLineB64 = Buffer.from(oneLineCmd, 'utf8').toString('base64');
    const oneLineRes = spawnSync(process.execPath, [RUN_COMPACT, '--b64', oneLineB64], {
      cwd: env.root,
      env: { ...process.env, PLUGIN_DATA_DIR: env.dataDir },
      encoding: 'utf8',
      timeout: 15000,
    });
    assert.equal(oneLineRes.status, 0, oneLineRes.stderr);
    assert.match(oneLineRes.stdout, /START_MARKER_/);
    assert.match(oneLineRes.stdout, /_END_MARKER/);
  } finally {
    env.cleanup();
  }
});

test('secret placeholder guard blocks relocated and net-new markers while allowing shifted untouched comments', async () => {
  const env = makeTempEnv();
  try {
    const fake = 'ghp_' + 'x'.repeat(40);
    const p = path.join(env.root, 'cfg.ts');
    const orig = [
      '// Example doc: [REDACTED_GITHUB_TOKEN]',
      `export const token = "${fake}";`,
      'export const name = "v1";',
      '',
    ].join('\n');
    fs.writeFileSync(p, orig, 'utf8');

    // Relocating same-category marker from deleted comment onto secret line must be blocked (B10)
    const relocated = await applyPatchBatch({
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      format: 'selective_hashline',
      edits: [{
        path: 'cfg.ts',
        hunks: [
          { start_anchor: `1:${lineHash2('// Example doc: [REDACTED_GITHUB_TOKEN]')}`, replacement: '' },
          { start_anchor: `2:${lineHash2(`export const token = "${fake}";`)}`, replacement: 'export const token = "[REDACTED_GITHUB_TOKEN]";' },
        ],
      }],
    });
    assert.equal(relocated.status, 'PARTIAL_FAIL');
    assert.equal(fs.readFileSync(p, 'utf8'), orig);

    // Inserting a normal line at top (shifting untouched comment line) must succeed
    const shifted = await applyPatchBatch({
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      format: 'selective_hashline',
      edits: [{
        path: 'cfg.ts',
        hunks: [{ start_anchor: '0:00', replacement: '// license header' }],
      }],
    });
    assert.equal(shifted.status, 'SUCCESS');
    assert.ok(fs.readFileSync(p, 'utf8').includes(fake));
  } finally {
    env.cleanup();
  }
});

test('conflicting expected_sha256 values targeting the same file are rejected with STALE_CONFLICT', async () => {
  const env = makeTempEnv();
  try {
    const p = path.join(env.root, 'dup.txt');
    const initial = 'a\nb\n';
    fs.writeFileSync(p, initial, 'utf8');

    const res = await applyPatchBatch({
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      format: 'search_replace',
      edits: [
        { path: 'dup.txt', expected_sha256: sha256Text(initial), search: 'a', replace: 'A' },
        { path: 'dup.txt', expected_sha256: sha256Text('other'), search: 'b', replace: 'B' },
      ],
    });
    assert.equal(res.status, 'STALE_CONFLICT');
    assert.equal(fs.readFileSync(p, 'utf8'), initial);
  } finally {
    env.cleanup();
  }
});

test('modifying or deleting an internal workspace symlink is refused without mutating symlink or target', { skip: process.platform === 'win32' }, async () => {
  const env = makeTempEnv();
  try {
    const realTarget = path.join(env.root, 'real.txt');
    const linkPath = path.join(env.root, 'link.txt');
    fs.writeFileSync(realTarget, 'keep-real\n', 'utf8');
    fs.symlinkSync(realTarget, linkPath);

    const modRes = await applyPatchBatch({
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      format: 'search_replace',
      edits: [{ path: 'link.txt', search: 'keep-real', replace: 'mutated' }],
    });
    assert.notEqual(modRes.status, 'SUCCESS');
    assert.equal(fs.lstatSync(linkPath).isSymbolicLink(), true);
    assert.equal(fs.readFileSync(realTarget, 'utf8'), 'keep-real\n');

    const delRes = await applyPatchBatch({
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      format: 'search_replace',
      edits: [{ path: 'link.txt', action: 'delete' }],
    });
    assert.notEqual(delRes.status, 'SUCCESS');
    assert.equal(fs.lstatSync(linkPath).isSymbolicLink(), true);
    assert.equal(fs.readFileSync(realTarget, 'utf8'), 'keep-real\n');
  } finally {
    env.cleanup();
  }
});

test('compact-log preserves progress-prefixed failures while compressing passing tests mentioning error', () => {
  const lines = [
    ...Array.from({ length: 70 }, (_, i) => `tests/test_error_paths.py::test_err_${i} PASSED [ 50%]`),
    '[1/2] FAILED: build stopped',
  ];
  const comp = compressCommandOutput(lines.join('\n'), { exitCode: 1 });
  assert.equal(comp.compressed, true);
  assert.match(comp.text, /\[1\/2\] FAILED: build stopped/);
  assert.ok(comp.reductionPct >= 75, `Expected >=75% reduction, got ${comp.reductionPct}%`);
});

test('globToRegExp compiles recursive globs in a single pass across root, 1-level, and deep paths', () => {
  const rx = globToRegExp('**/*.kt');
  assert.equal(rx.test('a.kt'), true);
  assert.equal(rx.test('src/b.kt'), true);
  assert.equal(rx.test('src/test/c.kt'), true);
  assert.equal(rx.test('src/test/c.kts'), false);
});

test('per-edit delta_id that does not cover target file is rejected with STALE_CONFLICT', async () => {
  const env = makeTempEnv();
  try {
    fs.writeFileSync(path.join(env.root, 'a.txt'), 'base\n', 'utf8');
    fs.writeFileSync(path.join(env.root, 'b.txt'), 'b\n', 'utf8');
    const base = await packContext({
      mode: 'pack',
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      targets: ['a.txt', 'b.txt'],
      auto_deps: false,
      skip_repo_map: true,
      format: 'search_replace',
    });
    const db = await packContext({
      append_to_bundle_id: base.bundle_id,
      plugin_data_dir: env.dataDir,
      need_files: ['b.txt'],
    });
    const res = await applyPatchBatch({
      bundle_id: base.bundle_id,
      plugin_data_dir: env.dataDir,
      format: 'search_replace',
      edits: [{ path: 'a.txt', delta_id: db.delta_id, action: 'create', overwrite: true, content: 'wrong\n' }],
    });
    assert.equal(res.status, 'STALE_CONFLICT');
    assert.equal(fs.readFileSync(path.join(env.root, 'a.txt'), 'utf8'), 'base\n');
  } finally {
    env.cleanup();
  }
});

test('interrupted rollback of a created file never deletes a later batch file with identical content (H01/H15)', async () => {
  const env = makeTempEnv();
  try {
    const a = await applyPatchBatch({
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      format: 'search_replace',
      edits: [{ path: 'note.txt', action: 'create', content: 'same\n' }],
    });
    assert.equal(a.status, 'SUCCESS');

    const manifestPath = path.join(env.dataDir, 'snapshots', a.batch_id, 'manifest.json');
    const notePath = path.join(env.root, 'note.txt');

    // Simulate H01 (already recorded in reverted_files) and H15 (removing_created_file intent persisted)
    for (const patchFields of [
      { status: 'ROLLING_BACK', reverted_files: ['note.txt'], removing_created_file: null },
      { status: 'ROLLING_BACK', reverted_files: [], removing_created_file: 'note.txt' },
    ]) {
      const m = JSON.parse(fs.readFileSync(manifestPath, 'utf8'));
      fs.writeFileSync(manifestPath, JSON.stringify({ ...m, ...patchFields, rolled_back: false }, null, 2));
      fs.writeFileSync(notePath, 'same\n', 'utf8');

      const rb = await rollbackPatch({ batch_id: a.batch_id, plugin_data_dir: env.dataDir });
      assert.equal(rb.status, 'MODIFIED_SINCE_BATCH');
      assert.equal(fs.existsSync(notePath), true);
      assert.equal(fs.readFileSync(notePath, 'utf8'), 'same\n');

      // Even force: true must not claim ownership of an uncertain created file
      const rbForce = await rollbackPatch({ batch_id: a.batch_id, force: true, plugin_data_dir: env.dataDir });
      assert.equal(rbForce.status, 'MODIFIED_SINCE_BATCH');
      assert.equal(fs.existsSync(notePath), true);
    }
  } finally {
    env.cleanup();
  }
});

test('bundles and snapshots stay bound to original physical directory when a workspace symlink repoints (H02)', { skip: process.platform === 'win32' }, async () => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'oneshot-h02-'));
  try {
    const dirA = path.join(tmp, 'dirA');
    const dirB = path.join(tmp, 'dirB');
    const dataDir = path.join(tmp, 'data');
    const currentLink = path.join(tmp, 'current');
    fs.mkdirSync(dirA);
    fs.mkdirSync(dirB);
    fs.writeFileSync(path.join(dirA, 'a.txt'), 'base\n', 'utf8');
    fs.writeFileSync(path.join(dirA, 'b.txt'), 'original-A\n', 'utf8');
    fs.writeFileSync(path.join(dirB, 'a.txt'), 'base\n', 'utf8');
    fs.writeFileSync(path.join(dirB, 'b.txt'), 'common\n', 'utf8');
    fs.symlinkSync(dirA, currentLink, 'dir');

    const packed = await packContext({
      mode: 'pack',
      workspace_root: currentLink,
      plugin_data_dir: dataDir,
      targets: ['a.txt'],
      auto_deps: false,
      skip_repo_map: true,
      format: 'search_replace',
    });
    const batch = await applyPatchBatch({
      workspace_root: currentLink,
      plugin_data_dir: dataDir,
      format: 'search_replace',
      edits: [{ path: 'b.txt', search: 'original-A', replace: 'common' }],
    });
    assert.equal(batch.status, 'SUCCESS');

    // Repoint symlink from dirA -> dirB
    fs.unlinkSync(currentLink);
    fs.symlinkSync(dirB, currentLink, 'dir');

    const applied = await applyPatchBatch({
      bundle_id: packed.bundle_id,
      plugin_data_dir: dataDir,
      format: 'search_replace',
      edits: [{ path: 'a.txt', search: 'base', replace: 'from-A' }],
    });
    assert.equal(applied.status, 'SUCCESS');

    const rolled = await rollbackPatch({ batch_id: batch.batch_id, plugin_data_dir: dataDir });
    assert.equal(rolled.status, 'RESTORED');

    assert.equal(fs.readFileSync(path.join(dirA, 'a.txt'), 'utf8'), 'from-A\n');
    assert.equal(fs.readFileSync(path.join(dirA, 'b.txt'), 'utf8'), 'original-A\n');
    assert.equal(fs.readFileSync(path.join(dirB, 'a.txt'), 'utf8'), 'base\n');
    assert.equal(fs.readFileSync(path.join(dirB, 'b.txt'), 'utf8'), 'common\n');
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

test('compact-log resists separator ReDoS, avoids false fail upgrades on pass lines, and preserves surrogate pairs (H07/H08/H09)', () => {
  // H07: 2048 '=' separator must complete fast without catastrophic backtracking
  const t0 = Date.now();
  const sepLog = [
    ...Array.from({ length: 70 }, (_, i) => `ok ${i + 1} - fast`),
    '='.repeat(2048),
    'FAILED: final check',
  ].join('\n');
  const sepRes = compressCommandOutput(sepLog, { exitCode: 1 });
  assert.ok(Date.now() - t0 < 500, 'Separator line took too long (possible ReDoS)');
  assert.match(sepRes.text, /FAILED: final check/);

  // H08: 260 passing lines whose description contains lowercase "fail" must not crowd out real failure
  const passFailLines = [
    ...Array.from({ length: 130 }, (_, i) => `ok ${i + 1} - should fail on invalid input`),
    '[1/2] FAILED: build stopped',
    ...Array.from({ length: 130 }, (_, i) => `ok ${i + 131} - should fail on invalid input`),
  ];
  const h08Res = compressCommandOutput(passFailLines.join('\n'), { exitCode: 1 });
  assert.match(h08Res.text, /\[1\/2\] FAILED: build stopped/);

  // H09: Long emoji line must not split UTF-16 surrogate pairs into U+FFFD
  const emojiLine = `A${'😃'.repeat(3000)}Z`;
  const h09Res = compressCommandOutput(emojiLine, { exitCode: 0 });
  assert.equal(h09Res.compressed, true);
  const roundTripped = Buffer.from(h09Res.text, 'utf8').toString('utf8');
  assert.equal(roundTripped.includes('\uFFFD'), false, 'Clamped line must not split UTF-16 surrogate pairs');
});

test('globToRegExp compiles brace wildcards and matches POSIX case sensitivity (H10)', () => {
  const braceRx = globToRegExp('**/{*.ts,*.js}', { caseSensitive: true });
  assert.equal(braceRx.test('a.ts'), true);
  assert.equal(braceRx.test('src/b.js'), true);
  assert.equal(braceRx.test('src/e.TS'), false);

  const tsRx = globToRegExp('**/*.ts', { caseSensitive: true });
  assert.equal(tsRx.test('a.ts'), true);
  assert.equal(tsRx.test('src/b.ts'), true);
  assert.equal(tsRx.test('src/e.TS'), false);
});

test('legacy bundle with two hashless deltas and frozen intermediate baseline rejects bundle_id-only overwrite while keeping sibling valid (G01)', async () => {
  const env = makeTempEnv();
  try {
    fs.writeFileSync(path.join(env.root, 'a.txt'), 'manual\n', 'utf8');
    fs.writeFileSync(path.join(env.root, 'u.txt'), 'untouched\n', 'utf8');

    const bundleId = 'bnd_20261221010101_abcdef';
    const bundlesDir = path.join(env.dataDir, 'bundles');
    fs.mkdirSync(bundlesDir, { recursive: true });
    // Legacy 1.3 meta where baseline_file_hashes.a was frozen at intermediate "manual\n" between two hashless deltas
    const legacyMeta = {
      bundle_id: bundleId,
      bundle_path: path.join(bundlesDir, `${bundleId}.xml`),
      workspace_root: env.root,
      created_at: new Date().toISOString(),
      edit_format: 'search_replace',
      token_count: 50,
      total_token_count: 80,
      target_files: ['a.txt', 'u.txt'],
      skeleton_files: [],
      baseline_file_hashes: { 'a.txt': sha256Text('manual\n'), 'u.txt': sha256Text('untouched\n') },
      file_hashes: { 'a.txt': sha256Text('later\n'), 'u.txt': sha256Text('untouched\n') },
      deltas: [
        { delta_id: `${bundleId}-delta-1`, path: path.join(bundlesDir, `${bundleId}-delta-1.xml`), files: ['a.txt'], token_count: 15 },
        { delta_id: `${bundleId}-delta-2`, path: path.join(bundlesDir, `${bundleId}-delta-2.xml`), files: ['a.txt'], token_count: 15 },
      ],
    };
    fs.writeFileSync(path.join(bundlesDir, `${bundleId}.meta.json`), JSON.stringify(legacyMeta, null, 2));

    const blocked = await applyPatchBatch({
      bundle_id: bundleId,
      plugin_data_dir: env.dataDir,
      format: 'search_replace',
      edits: [{ path: 'a.txt', action: 'create', overwrite: true, content: 'stale\n' }],
    });
    assert.equal(blocked.status, 'STALE_CONFLICT');
    assert.equal(fs.readFileSync(path.join(env.root, 'a.txt'), 'utf8'), 'manual\n');

    // Unaffected sibling file in the same legacy bundle remains usable
    const siblingOk = await applyPatchBatch({
      bundle_id: bundleId,
      plugin_data_dir: env.dataDir,
      format: 'search_replace',
      edits: [{ path: 'u.txt', search: 'untouched', replace: 'updated' }],
    });
    assert.equal(siblingOk.status, 'SUCCESS');
    assert.equal(fs.readFileSync(path.join(env.root, 'u.txt'), 'utf8'), 'updated\n');
  } finally {
    env.cleanup();
  }
});
