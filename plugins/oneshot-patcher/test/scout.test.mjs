import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { StdioClientTransport } from '@modelcontextprotocol/sdk/client/stdio.js';
import { editorConfig, scoutConfig } from '../raw/host-config.mjs';

const read = p => fs.readFileSync(p, 'utf8');
const pack = { mode: 'pack', targets: ['Screen.kt'] };
const discover = { mode: 'discover', query: 'MemorySettingsScreen', include: ['**/*.kt'] };

function fixture(t) {
  const root = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'scout host-')));
  t.after(() => fs.rmSync(root, { recursive: true, force: true }));
  const [ws, other, data] = ['project', 'other', 'private'].map(p => path.join(root, p));
  for (const dir of [ws, other, data]) fs.mkdirSync(dir);
  const src = 'package sample\nfun MemorySettingsScreen() {\n    println("BODY_MARKER")\n}\n';
  fs.writeFileSync(path.join(ws, 'Screen.kt'), src);
  fs.writeFileSync(path.join(ws, 'Other.kt'), 'package sample\nfun other() = 2\n');
  const launch = scoutConfig('stdio', ws, data);
  async function start(options = launch) {
    const client = new Client({ name: 'scout-test', version: '1' });
    await client.connect(new StdioClientTransport(options));
    t.after(() => client.close());
    async function call(args, name = 'pack_context') {
      return client.callTool({ name, arguments: args });
    }
    async function ok(args) {
      const r = await call(args);
      assert.ok(!r.isError, r.content[0].text);
      assert.deepEqual(JSON.parse(r.content[0].text), r.structuredContent);
      return r.structuredContent;
    }
    async function refused(args, name) {
      let r;
      try { r = await call(args, name); }
      catch (err) { assert.ok([-32601, -32602].includes(err.code), err); return; }
      assert.equal(r.isError, true, `Should reject ${name ?? args.mode}`);
    }
    return { client, ok, refused };
  }
  return { root, ws, other, data, launch, start, src };
}

test('curator defaults to messages only; Scout is never added to the global editor registry', () => {
  const [front, policy] = read(new URL('../agents/context-curator.md', import.meta.url)).split(/\r?\n---\r?\n/);
  assert.match(front, /\ntools:\r?\n  - send_message$/);
  assert.doesNotMatch(front, /call_mcp_tool|mcpServers|EnableMCPTools/);
  assert.match(policy, /ISOLATION_UNCONFIRMED/);
  assert.match(policy, /NEED_CONTEXT/);
  const config = JSON.parse(read(new URL('../mcp_config.json', import.meta.url)));
  assert.deepEqual(Object.keys(config.mcpServers), ['packer']);
  assert.deepEqual(config.mcpServers.packer.args, ['${PLUGIN_ROOT}/server/index.mjs']);
});

test('Scout config is an isolated preview, never an editor or a dynamic binding', t => {
  const { ws, data, launch } = fixture(t);
  const cli = path.resolve(import.meta.dirname, '../raw/host-config.mjs');
  const proc = spawnSync(process.execPath, [cli, '--scout', 'antigravity', ws, data], { encoding: 'utf8' });
  assert.equal(proc.status, 0, proc.stderr);
  assert.deepEqual(JSON.parse(proc.stdout), { mcpServers: { oneshot_scout: launch } });
  assert.equal(launch.args.at(-1), path.resolve(import.meta.dirname, '../server/scout.mjs'));
  assert.equal(launch.env.ONESHOT_WORKSPACE_POLICY, 'fixed');
  assert.throws(() => scoutConfig('stdio', ws, ws));
  assert.throws(() => scoutConfig('stdio', ws, data, '--ui'));
  assert.throws(() => scoutConfig('stdio', ws, data, '--share-context'));
  assert.deepEqual(fs.readdirSync(data), []);
});

test('Scout refuses to start without a separate, explicit private store and fixed root', t => {
  const { ws, launch } = fixture(t);
  for (const invalid of [{ ONESHOT_WORKSPACE_POLICY: 'dynamic' }, { PLUGIN_DATA_DIR: '' },
    { PLUGIN_DATA_DIR: ws }, { ONESHOT_WORKSPACE_ROOT: '' }]) {
    const proc = spawnSync(launch.command, launch.args, {
      env: { ...process.env, ...launch.env, ...invalid }, encoding: 'utf8', input: '', timeout: 15000,
    });
    assert.ifError(proc.error);
    assert.equal(proc.status, 1, proc.stderr);
    assert.match(proc.stderr, /fixed workspace|private storage|Fixed workspace/);
  }
  assert.deepEqual(fs.readdirSync(ws).sort(), ['Other.kt', 'Screen.kt']);
});

test('Scout advertises only discover/pack and rejects all other calls without creating a bundle', async t => {
  const { launch, ws, other, data, start } = fixture(t);
  launch.env.ONESHOT_UI_MODE = 'enabled';
  const { client, refused } = await start();
  assert.equal(client.getServerCapabilities().resources, undefined);
  const { tools } = await client.listTools();
  assert.deepEqual(tools.map(x => x.name), ['pack_context']);
  const { inputSchema: schema } = tools[0];
  assert.equal(schema.additionalProperties, false);
  assert.deepEqual(schema.required, ['mode']);
  assert.deepEqual(schema.properties.mode.enum, ['discover', 'pack']);
  assert.ok(!schema.properties.strategy && !schema.properties.task);
  assert.doesNotMatch(JSON.stringify(schema), /prefixItems|"items":\[|bundle_id|delta_tier/);
  for (const name of ['apply_patch_batch', 'rollback_patch', 'open_packer_ui', 'app_scan_workspace',
    'app_build_bundle', 'app_list_history', 'app_rollback_batch', 'verify_reply', 'read_context']) {
    await refused({}, name);
  }
  for (const args of [{}, { targets: pack.targets }, { mode: 'resume' }, { mode: 'append_delta' },
    { ...pack, strategy: 'auto', task: 'fix a bug' }, { ...discover, strategy: 'auto' },
    { ...pack, append_to_bundle_id: 'other' }, { ...pack, delta_tier: 'editable' }, { ...pack, bundle_id: 'x' },
    { ...pack, plugin_data_dir: other }, { ...pack, workspace_root: other }, { ...discover, workspace_root: other },
    { ...pack, workspace_root: '' }, { ...pack, query: 'a' }, { ...discover, targets: pack.targets },
    { ...discover, include_contracts: false }, { ...pack, slices: { 'Other.kt': [[1, 1]] } },
    { ...pack, slices: { 'Screen.kt': [[2, 1]] } }, { ...pack, targets: ['Screen.kt', 'missing.kt'] },
    { ...pack, targets: ['../other/not.kt'] }, { ...pack, targets: [] }, { ...pack, targets: ['.env'] }]) {
    await refused(args);
  }
  assert.deepEqual(fs.readdirSync(data), []);
  assert.deepEqual(fs.readdirSync(ws).sort(), ['Other.kt', 'Screen.kt']);
});

test('Scout requires complete, unambiguous tiers, symbols and slices before publishing', async t => {
  const { ws, data, start } = fixture(t);
  const { refused, ok } = await start();
  const named = 'Screen.kt:MemorySettingsScreen';
  for (const bad of [
    { targets: [named, named] }, { targets: [named, 'Screen.kt'] },
    { targets: [named, 'Screen.kt:missing'] }, { targets: ['Screen.kt:1-2'] },
    { targets: [named], slices: { [named]: [[2, 2]] } },
    { slices: { 'Screen.kt': [[2, 2], [9, 9]] } }, { slices: { 'Screen.kt': [[1, 5]] } },
    { skeletons: ['Screen.kt'] }, { skeletons: ['Other.kt', 'Other.kt'] },
    { skeletons: ['missing.kt'] }, { skeletons: ['NUL.txt'] }, { skeletons: ['./Other.kt'] },
    { reference_slices: { 'Screen.kt': [[1, 1]] } }, { test_hint: 'no flag' },
    { mentioned_refs: ['Other.kt:other'] },
  ]) await refused({ ...pack, ...bad });
  if (process.platform === 'win32') await refused({ ...pack, skeletons: ['screen.KT'] });
  assert.deepEqual(fs.readdirSync(data), []);
  const p = await ok({ ...pack, targets: [named], include_navigation: true,
    reference_slices: { 'Other.kt': [[2, 2]] } });
  assert.deepEqual(p.target_files, ['Screen.kt']);
  assert.deepEqual(p.skeleton_files, ['Other.kt']);
  const editor = await start(editorConfig('stdio', ws, data));
  const r = await editor.ok({ mode: 'resume', bundle_id: p.bundle_id });
  const xml = read(r.bundle.path);
  assert.match(xml, /path="Screen.kt" tier="editable"[^>]+ ranges="/);
  assert.match(xml, /path="Other.kt" tier="skeleton"[^>]+ ranges="2-2"/);
  assert.match(xml, /<coverage readonly="true">/);
});

test('separate Scout and editor processes: no source in scout, verified resume, no workspace changes', async t => {
  const { root, ws, data, other, start, src, launch } = fixture(t);
  launch.env.ONESHOT_REPO_CACHE = '1';
  const scout = await start();
  const found = await scout.ok({ ...discover, skip_repo_map: true, workspace_root: ws });
  assert.ok(found.candidates.some(c => c.path === 'Screen.kt'));
  assert.equal(found.repo_map, undefined);
  const pointer = await scout.ok({ ...pack, slices: { 'Screen.kt': [[2, 3]] }, include_navigation: true });
  assert.deepEqual(pointer.target_files, pack.targets);
  assert.deepEqual(pointer.skeleton_files, []);
  assert.equal(pointer.token_advisory.hashline_rows, 2);
  assert.ok(!JSON.stringify([found, pointer]).includes('BODY_MARKER'));
  for (const item of [found, pointer]) {
    assert.ok(!JSON.stringify(item).includes(JSON.stringify(root).slice(1, -1)));
    for (const field of ['file_hashes', 'bundle_path', 'workspace_root', 'xml']) assert.ok(!(field in item));
  }
  const resume = { mode: 'resume', bundle_id: pointer.bundle_id };
  await scout.refused(resume);
  await scout.refused({ ...pack, append_to_bundle_id: pointer.bundle_id });
  await scout.client.close();
  assert.deepEqual(fs.readdirSync(data), ['bundles']);
  const editor = await start(editorConfig('stdio', ws, data));
  assert.deepEqual((await editor.client.listTools()).tools.map(t => t.name).sort(),
    ['apply_patch_batch', 'pack_context', 'rollback_patch']);
  const r = await editor.ok(resume);
  assert.equal(r.integrity_status, 'verified');
  assert.equal(r.bundle_id, pointer.bundle_id);
  assert.equal(r.workspace_root, ws);
  assert.equal(r.token_count, pointer.token_count);
  assert.equal(r.edit_format, pointer.edit_format);
  assert.equal(r.bundle.xml_sha256, pointer.bundle_xml_sha256);
  assert.equal(r.context_fingerprint, pointer.context_fingerprint);
  assert.deepEqual(r.deltas, []);
  assert.match(read(r.bundle.path), /BODY_MARKER/);
  assert.equal(read(path.join(ws, 'Screen.kt')), src);
  const foreign = await start(editorConfig('stdio', other, data));
  await foreign.refused(resume);
  fs.appendFileSync(r.bundle.path, 'changed');
  await editor.refused(resume);
});

test('Scout never expires editor history, and stops when a pinned directory changes', async t => {
  const { data, start, root, ws } = fixture(t);
  const history = path.join(data, 'bundles');
  fs.mkdirSync(history);
  for (let i = 0; i < 61; i++) fs.writeFileSync(path.join(history, `keep-${i}`), 'keep');
  const { ok, refused } = await start();
  const { bundle_id } = await ok(pack);
  assert.equal(fs.readdirSync(history).length, 63);
  if (process.platform !== 'win32') {
    for (const suffix of ['.xml', '.meta.json']) {
      assert.equal(fs.statSync(path.join(history, bundle_id + suffix)).mode & 0o777, 0o600);
    }
  }
  fs.renameSync(history, path.join(root, 'old-history'));
  fs.mkdirSync(history);
  await refused(pack);
  assert.deepEqual(fs.readdirSync(history), []);
  const second = await start();
  fs.renameSync(data, path.join(root, 'old-data'));
  fs.mkdirSync(data);
  await second.refused(pack);
  assert.deepEqual(fs.readdirSync(data), []);
  const third = await start();
  fs.renameSync(ws, path.join(root, 'old-project'));
  fs.mkdirSync(ws);
  await third.refused(discover);
  assert.deepEqual(fs.readdirSync(ws), []);
});
