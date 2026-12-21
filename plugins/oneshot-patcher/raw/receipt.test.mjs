import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import { preflight } from './raw.mjs';
import { applyPatchBatch } from '../server/lib/applier.mjs';
import { lineHash2 } from '../server/lib/hashline.mjs';
import { packContext } from '../server/lib/packer.mjs';
import { parseSource } from '../server/lib/treesitter.mjs';

const names = ['one-private.js', 'two-private.js'];
const lines = ['// private', 'const token = 1;'];
const anchors = lines.map((line, i) => `${i + 1}:${lineHash2(line)}`);
const change = (n, text) => `@@REPLACE ${anchors[n]}\n${text}\n@@END`;
const changed = change(1, 'const token = 2;');
const broken = change(1, 'const token = ;');
const same = change(1, lines[1]);
const block = (i, body) => `@@FILE ${names[i]}\n${body}`;

async function fixture(t) {
  const root = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'receipt-')));
  t.after(() => fs.rmSync(root, { recursive: true, force: true }));
  const workspace = path.join(root, 'ws'), data = path.join(root, 'data');
  fs.mkdirSync(workspace);
  const files = names.map(n => path.join(workspace, n));
  const expected = files.map(() => lines.join('\n') + '\n');
  files.forEach((file, i) => fs.writeFileSync(file, expected[i]));
  const opts = { workspace_root: workspace, plugin_data_dir: data };
  const pack = await packContext({
    ...opts, mode: 'pack', targets: names, skip_repo_map: true,
    auto_deps: false, format: 'selective_hashline',
  });
  const { bundle_id: id, bundle_xml_sha256: pin } = pack;
  const xml = fs.readFileSync(pack.bundle_path);
  const wrap = (...blocks) => Buffer.from(`@@BEGIN ${id}\n${blocks.join('\n')}\n@@DONE\n`);
  const run = (...blocks) => preflight({ workspace, data, id, pin }, wrap(...blocks));
  const reject = (blocks, message) => assert.rejects(run(...blocks), { message });
  return { workspace, data, opts, files, expected, pack, id, pin, wrap, run, reject,
    clean() {
      files.forEach((file, i) => assert.equal(fs.readFileSync(file, 'utf8'), expected[i]));
      assert.deepEqual(fs.readFileSync(pack.bundle_path), xml);
      assert.equal(fs.existsSync(path.join(data, 'snapshots')), false);
    },
  };
}

test('A01 syntax position is one-based, entry follows reply order, no snippets', async t => {
  const f = await fixture(t);
  await f.reject([block(1, changed), block(0, broken)], 'Rejected: SYNTAX_ERROR entry=1 line=2 column=13');
  f.clean();
});

test('A02 NO_OP and a mixed changed/unchanged dry run have distinct receipts', async t => {
  const f = await fixture(t);
  await f.reject([block(1, same)], 'Rejected: NO_OP entry=0');
  await f.reject([block(1, changed), block(0, same)], 'Rejected: UNCHANGED entry=1');
  await f.reject([block(1, same), block(0, changed)], 'Rejected: UNCHANGED entry=0');
  f.clean();
});

test('A03 a save after packing outranks a syntax error in another file', async t => {
  const f = await fixture(t);
  f.expected[1] += '// saved\n';
  fs.writeFileSync(f.files[1], f.expected[1]);
  await f.reject([block(0, broken), block(1, changed)], 'Rejected: STALE_CONFLICT entry=1');
  f.clean();
});

test('A04 successful preflight returns the exact dry-run request; early errors stay early', async t => {
  const f = await fixture(t);
  const edits = names.map(name => ({
    path: name, expected_sha256: f.pack.file_hashes[name],
    hunks: [{ start_anchor: anchors[1], end_anchor: anchors[1], replacement: 'const token = 2;\n' }],
  }));
  assert.deepEqual(await f.run(block(0, changed), block(1, changed)), {
    workspace_root: f.workspace, bundle_id: f.id, format: 'selective_hashline', edits,
    atomic_all: true, strict_syntax_check: true, dry_run: true,
  });
  await f.reject([block(0, '@@BAD')], 'Line 3: unknown command or malformed anchor');
  await f.reject([block(0, changed), block(0, broken)], 'Line 6: unlisted, read-only or repeated file');
  f.clean();
});

test('A05 CLI rejects with a single safe stderr line and no payload', async t => {
  const f = await fixture(t);
  const input = path.join(f.data, 'reply');
  fs.writeFileSync(input, f.wrap(block(0, broken)));
  const cli = fileURLToPath(new URL('./raw.mjs', import.meta.url));
  const r = spawnSync(process.execPath, [cli, f.workspace, f.data, f.id, f.pin, input], { encoding: 'utf8' });
  assert.equal(r.status, 1);
  assert.equal(r.stdout, '');
  assert.equal(r.stderr, 'Rejected: SYNTAX_ERROR entry=0 line=2 column=13\n');
  f.clean();
});

test('A06 file-wide placeholder guard must not blame the innocent first hunk', async t => {
  const f = await fixture(t);
  const first = change(0, '// ordinary change');
  await f.run(block(0, first));
  const bad = change(1, '// [REDACTED_SECRET]');
  await f.reject([block(0, `${first}\n${bad}`)], 'Rejected: PARTIAL_FAIL entry=0');
  f.clean();
});

test('A07 parser exception has no source position; strict mode still refuses it', async t => {
  const f = await fixture(t);
  await f.run(block(0, changed));
  const { tree } = await parseSource('', names[0]);
  const proto = Object.getPrototypeOf(tree);
  tree.delete();
  const rootNode = Object.getOwnPropertyDescriptor(proto, 'rootNode');
  try {
    Object.defineProperty(proto, 'rootNode', { get() { throw new Error('private parser detail'); } });
    await f.reject([block(0, changed)], 'Rejected: SYNTAX_ERROR entry=0');
  } finally {
    Object.defineProperty(proto, 'rootNode', rootNode);
  }
  f.clean();
});

test('A08 no invented position for an entry error; genuine hunk 0 and 1 survive', async t => {
  const f = await fixture(t);
  const good = { start_anchor: anchors[0], replacement: '// ok' };
  const bad = { start_anchor: anchors[1] };
  const check = async hunks => {
    const r = await applyPatchBatch({ ...f.opts, dry_run: true, atomic_all: true,
      bundle_id: f.id, edits: [{ path: names[0], hunks }] });
    assert.equal(r.status, 'PARTIAL_FAIL');
    assert.equal(r.failed_hunks[0].entry_index, 0);
    return r.failed_hunks[0];
  };
  assert.equal((await check([bad])).hunk_index, 0);
  assert.equal((await check([good, bad])).hunk_index, 1);
  assert.equal(Object.hasOwn(await check([]), 'hunk_index'), false);
  f.clean();
});
