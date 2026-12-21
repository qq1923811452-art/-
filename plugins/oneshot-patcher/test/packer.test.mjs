import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { loadBundleMeta, packContext } from '../server/lib/packer.mjs';
import { sha256Buffer, sha256Text } from '../server/lib/paths.mjs';
import { foldToSkeleton } from '../server/lib/treesitter.mjs';
import Parser from 'web-tree-sitter';

test('transient initialization and language failures retry; concurrent requests share a load',async t=>{
  const {loadLanguage}=await import('../server/lib/treesitter.mjs?transient');
  const init=t.mock.method(Parser,'init',async()=>{throw new Error('transient')});
  assert.equal(await loadLanguage('javascript'),null);
  init.mock.restore();
  await Parser.init();
  const load=Parser.Language.load;
  let count=0;
  t.mock.method(Parser.Language,'load',async function(...args){
    if (++count===1) throw new Error('transient language');
    return load.apply(this,args);
  });
  assert.equal(await loadLanguage('javascript'),null);
  const [a,b]=await Promise.all([loadLanguage('javascript'),loadLanguage('javascript')]);
  assert.ok(a);
  assert.equal(a,b);
  assert.equal(count,2);
});

test('parallel parsing replaces a failed parser before its next use',async ()=>{
  const {parseSource,checkSyntaxDiff}=await import('../server/lib/treesitter.mjs?pool');
  const warm=await parseSource('let x=1;', 'a.js');
  warm.tree.delete();
  // An invalid input type makes the first parse throw before entering WASM.
  const [first,second]=await Promise.all([
    parseSource(null,'a.js'),checkSyntaxDiff('let x=1;','let x=3;','a.js')
  ]);
  assert.equal(first,null);
  assert.equal(second.status,'ok');
});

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

test('pack honors explicit slices even when the requested symbol is missing', async (t) => {
  const env = makeTempEnv();
  t.after(env.cleanup);
  const source = '// before\nexport const chosen = 1;\n// after\n';
  writeRel(env.root, 'main.ts', source);
  const packed = await packContext({
    mode: 'pack',
    workspace_root: env.root,
    plugin_data_dir: env.dataDir,
    targets: ['./main.ts:noSuchSymbol'],
    slices: { 'main.ts': [[2, 2]] },
    auto_deps: false,
    skip_repo_map: true,
  });
  const xml = fs.readFileSync(packed.bundle_path, 'utf8');
  assert.deepEqual(packed.target_files, ['main.ts']);
  assert.equal(packed.file_hashes['main.ts'], sha256Text(source));
  assert.match(xml, /ranges="2-2"/);
  assert.match(xml, /2:[0-9a-f]{2}\|export const chosen = 1;/);
  assert.doesNotMatch(xml, /\/\/ before|\/\/ after/);
});

test('pack resolves all symbols of a file against one source snapshot during a concurrent save', async (t) => {
  const env = makeTempEnv();
  t.after(env.cleanup);
  const rows = Array.from({ length: 80 }, (_, i) => `// L${i + 1}`);
  rows[10] = 'export function one() { return 1; }';
  rows[30] = 'export function two() { return 2; }';
  const original = rows.join('\n') + '\n';
  writeRel(env.root, 'main.ts', original);
  const pending = packContext({
    mode: 'pack',
    workspace_root: env.root,
    plugin_data_dir: env.dataDir,
    targets: ['main.ts:one', './main.ts:two'],
    auto_deps: false,
    skip_repo_map: true,
  });
  // Save while the first asynchronous symbol lookup is pending, without a timing-dependent sleep.
  writeRel(env.root, 'main.ts', '// inserted\n'.repeat(30) + original);
  const packed = await pending;
  const xml = fs.readFileSync(packed.bundle_path, 'utf8');
  assert.deepEqual(packed.target_files, ['main.ts']);
  assert.equal(packed.file_hashes['main.ts'], sha256Text(original));
  assert.match(xml, /ranges="9-13,29-33"/);
  assert.match(xml, /11:[0-9a-f]{2}\|export function one/);
  assert.match(xml, /31:[0-9a-f]{2}\|export function two/);
});

test('symbol outlines include ordinary names, never code embedded in computed method names', async (t) => {
  const env = makeTempEnv();
  t.after(env.cleanup);
  const source = [
    'class Example {',
    "  [(() => { return 'UNSHOWN_EXPRESSION'; })()]() {}",
    '  #helper() { return "UNSHOWN_BODY"; }',
    '  caf\u00e9() {}',
    '}',
    '', '', '',
    'export function picked() { return 2; }',
    '',
  ].join('\n');
  writeRel(env.root, 'main.js', source);
  const p = await packContext({
    mode: 'pack', workspace_root: env.root, plugin_data_dir: env.dataDir,
    targets: ['main.js:picked'], auto_deps: false, skip_repo_map: true,
  });
  const xml = fs.readFileSync(p.bundle_path, 'utf8');
  assert.match(xml, /<outline path="main.js" readonly="true">/);
  assert.match(xml, /L3-3 method #helper\nL4-4 method caf\u00e9/);
  assert.doesNotMatch(xml, /UNSHOWN_|L2-2 method/);
  assert.match(xml, /9:[0-9a-f]{2}\|export function picked/);
  assert.equal(p.file_hashes['main.js'], sha256Text(source));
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

function mutateXmlEqualLength(xmlPath, fromText, toText) {
  const beforeBuf = fs.readFileSync(xmlPath);
  const beforeText = beforeBuf.toString('utf8');
  assert.equal(Buffer.byteLength(fromText, 'utf8'), Buffer.byteLength(toText, 'utf8'));
  assert.ok(beforeText.includes(fromText), `Expected "${fromText}" in ${xmlPath}`);
  const afterBuf = Buffer.from(beforeText.replace(fromText, toText), 'utf8');
  assert.equal(afterBuf.length, beforeBuf.length);
  assert.notEqual(sha256Buffer(afterBuf), sha256Buffer(beforeBuf));
  fs.writeFileSync(xmlPath, afterBuf);
  return beforeBuf;
}

test('pack + two append_delta calls + resume returns ordered chain and verified fingerprint', async () => {
  const env = makeTempEnv();
  const otherWs = fs.mkdtempSync(path.join(os.tmpdir(), 'oneshot-packer-other-ws-'));
  try {
    writeRel(env.root, 'src/a.ts', 'export const alphaValue = 1111;\n');
    writeRel(env.root, 'src/b.ts', 'export const betaValue = 3333;\n');
    writeRel(env.root, 'src/c.ts', 'export const gammaValue = 5555;\n');

    const packed = await packContext({
      mode: 'pack',
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      targets: ['src/a.ts'],
      auto_deps: false,
      format: 'selective_hashline',
    });
    const bundlesDir = path.join(env.dataDir, 'bundles');
    const metaPath = path.join(bundlesDir, `${packed.bundle_id}.meta.json`);
    const mainXmlBytes = fs.readFileSync(packed.bundle_path);
    const expectedMainSha = sha256Buffer(mainXmlBytes);

    const metaAfterPack = loadBundleMeta(packed.bundle_id, env.dataDir);
    assert.equal(metaAfterPack.schema_version, 2);
    assert.equal(metaAfterPack.integrity_version, 1);
    assert.equal(metaAfterPack.bundle_xml_sha256, expectedMainSha);
    assert.notEqual(metaAfterPack.bundle_xml_sha256, packed.file_hashes['src/a.ts']);
    assert.match(metaAfterPack.context_fingerprint, /^[0-9a-f]{64}$/);

    const delta1 = await packContext({
      append_to_bundle_id: packed.bundle_id,
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      need_files: ['src/b.ts'],
      format: 'search_replace',
    });
    assert.equal(delta1.mode, 'append_delta');
    assert.equal(delta1.parent_bundle_immutable, true);
    assert.equal(delta1.edit_format, 'search_replace');
    assert.deepEqual(delta1.added_files, ['src/b.ts']);
    assert.ok(delta1.cumulative_token_count > packed.token_count);
    assert.deepEqual(fs.readFileSync(packed.bundle_path), mainXmlBytes);
    assert.notEqual(delta1.context_fingerprint, metaAfterPack.context_fingerprint);

    const delta2 = await packContext({
      append_to_bundle_id: packed.bundle_id,
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      need_files: ['src/c.ts'],
      format: 'selective_hashline',
    });
    assert.equal(delta2.edit_format, 'selective_hashline');
    assert.notEqual(delta2.context_fingerprint, delta1.context_fingerprint);

    const metaAfterDeltas = loadBundleMeta(packed.bundle_id, env.dataDir);
    assert.equal(metaAfterDeltas.deltas.length, 2);
    assert.equal(metaAfterDeltas.deltas[0].edit_format, 'search_replace');
    assert.equal(metaAfterDeltas.deltas[0].xml_sha256, sha256Buffer(fs.readFileSync(delta1.bundle_path)));
    assert.equal(metaAfterDeltas.deltas[1].edit_format, 'selective_hashline');
    assert.equal(metaAfterDeltas.deltas[1].xml_sha256, sha256Buffer(fs.readFileSync(delta2.bundle_path)));

    // Mutable apply/rollback fields and untrusted stored paths must not invalidate fingerprint or be trusted
    metaAfterDeltas.last_applied_batch_id = 'batch_20261221_test';
    metaAfterDeltas.workspace_file_hashes = { 'src/a.ts': '0'.repeat(64) };
    metaAfterDeltas.created_at = '2099-01-01T00:00:00.000Z';
    metaAfterDeltas.bundle_path = '/untrusted/outside/main.xml';
    metaAfterDeltas.deltas[0].path = '/untrusted/outside/delta-1.xml';
    fs.writeFileSync(metaPath, JSON.stringify(metaAfterDeltas, null, 2));

    const metaBeforeResume = fs.readFileSync(metaPath);
    const filesBeforeResume = fs.readdirSync(bundlesDir).sort();

    const resumed = await packContext({
      mode: 'resume',
      bundle_id: packed.bundle_id,
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
    });

    assert.equal(resumed.mode, 'resume');
    assert.equal(resumed.bundle_id, packed.bundle_id);
    assert.equal(resumed.bundle_path, path.join(bundlesDir, `${packed.bundle_id}.xml`));
    assert.equal(resumed.bundle.path, path.join(bundlesDir, `${packed.bundle_id}.xml`));
    assert.equal(resumed.bundle.edit_format, 'selective_hashline');
    assert.equal(resumed.bundle.xml_sha256, expectedMainSha);
    assert.equal(resumed.deltas.length, 2);
    assert.deepEqual(
      resumed.deltas.map((d) => ({ delta_id: d.delta_id, path: d.path, edit_format: d.edit_format, token_count: d.token_count })),
      [
        {
          delta_id: delta1.delta_id,
          path: path.join(bundlesDir, `${delta1.delta_id}.xml`),
          edit_format: 'search_replace',
          token_count: delta1.token_count,
        },
        {
          delta_id: delta2.delta_id,
          path: path.join(bundlesDir, `${delta2.delta_id}.xml`),
          edit_format: 'selective_hashline',
          token_count: delta2.token_count,
        },
      ],
    );
    assert.equal(resumed.total_token_count, delta2.cumulative_token_count);
    assert.equal(resumed.integrity_version, 1);
    assert.equal(resumed.integrity_status, 'verified');
    assert.equal(resumed.context_fingerprint, delta2.context_fingerprint);
    assert.deepEqual(resumed.warnings, []);
    assert.doesNotMatch(JSON.stringify(resumed), /<oneshot_bundle|<oneshot_delta/);
    assert.deepEqual(fs.readFileSync(metaPath), metaBeforeResume);
    assert.deepEqual(fs.readdirSync(bundlesDir).sort(), filesBeforeResume);

    // Mixed parameters and wrong/omitted workspace must be rejected before any write
    await assert.rejects(
      () =>
        packContext({
          mode: 'resume',
          bundle_id: packed.bundle_id,
          workspace_root: env.root,
          plugin_data_dir: env.dataDir,
          targets: ['src/a.ts'],
        }),
      /disallowed parameter/i,
    );
    await assert.rejects(
      () =>
        packContext({
          mode: 'resume',
          bundle_id: packed.bundle_id,
          append_to_bundle_id: packed.bundle_id,
          workspace_root: env.root,
          plugin_data_dir: env.dataDir,
        }),
      /disallowed parameter/i,
    );
    await assert.rejects(
      () =>
        packContext({
          mode: 'resume',
          bundle_id: packed.bundle_id,
          workspace_root: otherWs,
          plugin_data_dir: env.dataDir,
        }),
      /does not belong to workspace/i,
    );
    await assert.rejects(
      () =>
        packContext({
          mode: 'resume',
          bundle_id: packed.bundle_id,
          plugin_data_dir: env.dataDir,
        }),
      /does not belong to workspace/i,
    );
  } finally {
    fs.rmSync(otherWs, { recursive: true, force: true });
    env.cleanup();
  }
});

test('missing or equal-length-mutated main/Delta XML is rejected without changing meta or publishing a new Delta', async () => {
  const env = makeTempEnv();
  try {
    writeRel(env.root, 'src/a.ts', 'export const alphaValue = 1111;\n');
    writeRel(env.root, 'src/b.ts', 'export const betaValue = 3333;\n');
    writeRel(env.root, 'src/c.ts', 'export const gammaValue = 5555;\n');

    const packed = await packContext({
      mode: 'pack',
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      targets: ['src/a.ts'],
      auto_deps: false,
    });
    const delta1 = await packContext({
      append_to_bundle_id: packed.bundle_id,
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      need_files: ['src/b.ts'],
    });

    const bundlesDir = path.join(env.dataDir, 'bundles');
    const metaPath = path.join(bundlesDir, `${packed.bundle_id}.meta.json`);
    const metaBefore = fs.readFileSync(metaPath);
    const filesBefore = fs.readdirSync(bundlesDir).sort();

    // 1. Equal-length mutation on main XML
    const origMainBuf = mutateXmlEqualLength(packed.bundle_path, '1111', '2222');
    await assert.rejects(
      () =>
        packContext({
          mode: 'resume',
          bundle_id: packed.bundle_id,
          workspace_root: env.root,
          plugin_data_dir: env.dataDir,
        }),
      /Main bundle XML integrity check failed/i,
    );
    await assert.rejects(
      () =>
        packContext({
          append_to_bundle_id: packed.bundle_id,
          workspace_root: env.root,
          plugin_data_dir: env.dataDir,
          need_files: ['src/c.ts'],
        }),
      /Main bundle XML integrity check failed/i,
    );
    assert.deepEqual(fs.readFileSync(metaPath), metaBefore);
    assert.deepEqual(fs.readdirSync(bundlesDir).sort(), filesBefore);
    fs.writeFileSync(packed.bundle_path, origMainBuf);

    // 2. Equal-length mutation on Delta XML
    const origDeltaBuf = mutateXmlEqualLength(delta1.bundle_path, '3333', '4444');
    await assert.rejects(
      () =>
        packContext({
          mode: 'resume',
          bundle_id: packed.bundle_id,
          workspace_root: env.root,
          plugin_data_dir: env.dataDir,
        }),
      /Delta XML integrity check failed/i,
    );
    await assert.rejects(
      () =>
        packContext({
          append_to_bundle_id: packed.bundle_id,
          workspace_root: env.root,
          plugin_data_dir: env.dataDir,
          need_files: ['src/c.ts'],
        }),
      /Delta XML integrity check failed/i,
    );
    assert.deepEqual(fs.readFileSync(metaPath), metaBefore);
    assert.deepEqual(fs.readdirSync(bundlesDir).sort(), filesBefore);

    // 3. Missing Delta XML
    fs.unlinkSync(delta1.bundle_path);
    const filesWithoutDelta = fs.readdirSync(bundlesDir).sort();
    await assert.rejects(
      () =>
        packContext({
          mode: 'resume',
          bundle_id: packed.bundle_id,
          workspace_root: env.root,
          plugin_data_dir: env.dataDir,
        }),
      /Missing delta XML/i,
    );
    await assert.rejects(
      () =>
        packContext({
          append_to_bundle_id: packed.bundle_id,
          workspace_root: env.root,
          plugin_data_dir: env.dataDir,
          need_files: ['src/c.ts'],
        }),
      /Missing delta XML/i,
    );
    assert.deepEqual(fs.readFileSync(metaPath), metaBefore);
    assert.deepEqual(fs.readdirSync(bundlesDir).sort(), filesWithoutDelta);
    fs.writeFileSync(delta1.bundle_path, origDeltaBuf);

    // 4. Missing main XML
    fs.unlinkSync(packed.bundle_path);
    const filesWithoutMain = fs.readdirSync(bundlesDir).sort();
    await assert.rejects(
      () =>
        packContext({
          mode: 'resume',
          bundle_id: packed.bundle_id,
          workspace_root: env.root,
          plugin_data_dir: env.dataDir,
        }),
      /Missing main bundle XML/i,
    );
    await assert.rejects(
      () =>
        packContext({
          append_to_bundle_id: packed.bundle_id,
          workspace_root: env.root,
          plugin_data_dir: env.dataDir,
          need_files: ['src/c.ts'],
        }),
      /Missing main bundle XML/i,
    );
    assert.deepEqual(fs.readFileSync(metaPath), metaBefore);
    assert.deepEqual(fs.readdirSync(bundlesDir).sort(), filesWithoutMain);
    fs.writeFileSync(packed.bundle_path, origMainBuf);

    // 5. Symlink replacing Delta XML (even with identical bytes) must be rejected
    const copyPath = path.join(env.dataDir, 'delta-copy.xml');
    fs.writeFileSync(copyPath, origDeltaBuf);
    let symlinkCreated = false;
    try {
      fs.unlinkSync(delta1.bundle_path);
      fs.symlinkSync(copyPath, delta1.bundle_path);
      symlinkCreated = true;
    } catch {
      fs.writeFileSync(delta1.bundle_path, origDeltaBuf);
    }
    if (symlinkCreated) {
      await assert.rejects(
        () =>
          packContext({
            mode: 'resume',
            bundle_id: packed.bundle_id,
            workspace_root: env.root,
            plugin_data_dir: env.dataDir,
          }),
        /symlink/i,
      );
      await assert.rejects(
        () =>
          packContext({
            append_to_bundle_id: packed.bundle_id,
            workspace_root: env.root,
            plugin_data_dir: env.dataDir,
            need_files: ['src/c.ts'],
          }),
        /symlink/i,
      );
      assert.deepEqual(fs.readFileSync(metaPath), metaBefore);
      assert.deepEqual(fs.readdirSync(bundlesDir).sort(), filesBefore);
    }
  } finally {
    env.cleanup();
  }
});

test('legacy metadata without integrity fields returns explicit unverified warning and remains append-compatible', async () => {
  const env = makeTempEnv();
  try {
    writeRel(env.root, 'src/a.ts', 'export const alphaValue = 1111;\n');
    writeRel(env.root, 'src/b.ts', 'export const betaValue = 3333;\n');
    writeRel(env.root, 'src/c.ts', 'export const gammaValue = 5555;\n');

    const packed = await packContext({
      mode: 'pack',
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      targets: ['src/a.ts'],
      auto_deps: false,
      format: 'selective_hashline',
    });
    const delta1 = await packContext({
      append_to_bundle_id: packed.bundle_id,
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      need_files: ['src/b.ts'],
      format: 'search_replace',
    });

    const bundlesDir = path.join(env.dataDir, 'bundles');
    const metaPath = path.join(bundlesDir, `${packed.bundle_id}.meta.json`);
    const legacyMeta = loadBundleMeta(packed.bundle_id, env.dataDir);
    delete legacyMeta.integrity_version;
    delete legacyMeta.bundle_xml_sha256;
    delete legacyMeta.context_fingerprint;
    delete legacyMeta.deltas[0].xml_sha256;
    delete legacyMeta.deltas[0].edit_format;
    fs.writeFileSync(metaPath, JSON.stringify(legacyMeta, null, 2));
    const legacyMetaBytesBefore = fs.readFileSync(metaPath);

    const resumedLegacy = await packContext({
      mode: 'resume',
      bundle_id: packed.bundle_id,
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
    });
    assert.equal(resumedLegacy.integrity_status, 'unverified_legacy');
    assert.equal(resumedLegacy.integrity_version, null);
    assert.equal(resumedLegacy.context_fingerprint, null);
    assert.equal(resumedLegacy.bundle.xml_sha256, null);
    assert.equal(resumedLegacy.deltas.length, 1);
    assert.equal(resumedLegacy.deltas[0].delta_id, delta1.delta_id);
    assert.equal(resumedLegacy.deltas[0].edit_format, 'search_replace');
    assert.equal(resumedLegacy.deltas[0].xml_sha256, null);
    assert.ok(resumedLegacy.warnings.some((w) => /unverified|legacy/i.test(w)));
    assert.deepEqual(fs.readFileSync(metaPath), legacyMetaBytesBefore);

    // Append onto legacy chain stays compatible, emits explicit warning, and never backfills legacy digests
    const delta2 = await packContext({
      append_to_bundle_id: packed.bundle_id,
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      need_files: ['src/c.ts'],
      format: 'search_replace',
    });
    assert.equal(delta2.mode, 'append_delta');
    assert.equal(delta2.edit_format, 'search_replace');
    assert.equal(delta2.integrity_status, 'unverified_legacy');
    assert.equal(delta2.context_fingerprint, null);
    assert.ok(delta2.warnings.some((w) => /unverified|legacy/i.test(w)));

    const metaAfterLegacyAppend = loadBundleMeta(packed.bundle_id, env.dataDir);
    assert.equal(metaAfterLegacyAppend.integrity_version, undefined);
    assert.equal(metaAfterLegacyAppend.bundle_xml_sha256, undefined);
    assert.equal(metaAfterLegacyAppend.context_fingerprint, undefined);
    assert.equal(metaAfterLegacyAppend.deltas[0].xml_sha256, undefined);
    assert.equal(metaAfterLegacyAppend.deltas[1].edit_format, 'search_replace');
    assert.equal(
      metaAfterLegacyAppend.deltas[1].xml_sha256,
      sha256Buffer(fs.readFileSync(delta2.bundle_path)),
    );

    const resumedAfterAppend = await packContext({
      mode: 'resume',
      bundle_id: packed.bundle_id,
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
    });
    assert.equal(resumedAfterAppend.integrity_status, 'unverified_legacy');
    assert.equal(resumedAfterAppend.context_fingerprint, null);
    assert.equal(resumedAfterAppend.deltas.length, 2);
    assert.equal(resumedAfterAppend.deltas[0].xml_sha256, null);
    assert.equal(resumedAfterAppend.deltas[1].xml_sha256, delta2.xml_sha256);
    assert.ok(resumedAfterAppend.warnings.some((w) => /unverified|legacy/i.test(w)));

    // Recorded digest on the newly appended delta MUST still fail if tampered
    mutateXmlEqualLength(delta2.bundle_path, '5555', '6666');
    await assert.rejects(
      () =>
        packContext({
          mode: 'resume',
          bundle_id: packed.bundle_id,
          workspace_root: env.root,
          plugin_data_dir: env.dataDir,
        }),
      /Delta XML integrity check failed/i,
    );
  } finally {
    env.cleanup();
  }
});

test('mixed or invalid Delta metadata is rejected without sorting or repairing it', async () => {
  const env = makeTempEnv();
  try {
    writeRel(env.root, 'src/a.ts', 'export const alphaValue = 1111;\n');
    writeRel(env.root, 'src/b.ts', 'export const betaValue = 3333;\n');
    writeRel(env.root, 'src/c.ts', 'export const gammaValue = 5555;\n');
    writeRel(env.root, 'src/d.ts', 'export const deltaValue = 7777;\n');

    const packed = await packContext({
      mode: 'pack',
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      targets: ['src/a.ts'],
      auto_deps: false,
    });
    await packContext({
      append_to_bundle_id: packed.bundle_id,
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      need_files: ['src/b.ts'],
    });
    await packContext({
      append_to_bundle_id: packed.bundle_id,
      workspace_root: env.root,
      plugin_data_dir: env.dataDir,
      need_files: ['src/c.ts'],
    });

    const bundlesDir = path.join(env.dataDir, 'bundles');
    const metaPath = path.join(bundlesDir, `${packed.bundle_id}.meta.json`);
    const healthyMeta = loadBundleMeta(packed.bundle_id, env.dataDir);
    const filesBefore = fs.readdirSync(bundlesDir).sort();

    const cases = [
      {
        name: 'out-of-order deltas',
        mutate: (m) => {
          m.deltas = [m.deltas[1], m.deltas[0]];
        },
        pattern: /Out-of-order or duplicate delta_id/i,
      },
      {
        name: 'duplicate delta_id',
        mutate: (m) => {
          m.deltas = [m.deltas[0], m.deltas[0]];
        },
        pattern: /Out-of-order or duplicate delta_id/i,
      },
      {
        name: 'foreign delta_id',
        mutate: (m) => {
          m.deltas[1].delta_id = 'bnd_20260101000000_aaaaaa-delta-2';
        },
        pattern: /Invalid delta_id/i,
      },
      {
        name: 'missing delta xml_sha256 in integrity-tracked bundle',
        mutate: (m) => {
          delete m.deltas[1].xml_sha256;
        },
        pattern: /Missing xml_sha256/i,
      },
      {
        name: 'partial top-level integrity metadata without context_fingerprint',
        mutate: (m) => {
          delete m.context_fingerprint;
        },
        pattern: /context_fingerprint/i,
      },
      {
        name: 'legacy delta following digest-recorded delta',
        mutate: (m) => {
          delete m.integrity_version;
          delete m.bundle_xml_sha256;
          delete m.context_fingerprint;
          delete m.deltas[1].xml_sha256;
        },
        pattern: /Mixed delta integrity metadata/i,
      },
      {
        name: 'tampered context_fingerprint',
        mutate: (m) => {
          const lastChar = m.context_fingerprint.endsWith('0') ? '1' : '0';
          m.context_fingerprint = m.context_fingerprint.slice(0, -1) + lastChar;
        },
        pattern: /Context fingerprint mismatch/i,
      },
    ];

    for (const tc of cases) {
      const brokenMeta = structuredClone(healthyMeta);
      tc.mutate(brokenMeta);
      fs.writeFileSync(metaPath, JSON.stringify(brokenMeta, null, 2));
      const metaBefore = fs.readFileSync(metaPath);

      await assert.rejects(
        () =>
          packContext({
            mode: 'resume',
            bundle_id: packed.bundle_id,
            workspace_root: env.root,
            plugin_data_dir: env.dataDir,
          }),
        tc.pattern,
        `resume should reject ${tc.name}`,
      );
      await assert.rejects(
        () =>
          packContext({
            append_to_bundle_id: packed.bundle_id,
            workspace_root: env.root,
            plugin_data_dir: env.dataDir,
            need_files: ['src/d.ts'],
          }),
        tc.pattern,
        `append_delta should reject ${tc.name}`,
      );
      assert.deepEqual(fs.readFileSync(metaPath), metaBefore, `${tc.name} must not mutate or repair meta`);
      assert.deepEqual(fs.readdirSync(bundlesDir).sort(), filesBefore, `${tc.name} must not publish a Delta`);
    }
  } finally {
    env.cleanup();
  }
});
