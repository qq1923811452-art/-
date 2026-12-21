import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { StdioClientTransport } from '@modelcontextprotocol/sdk/client/stdio.js';
import { PACKER_APP_URI } from '../server/index.mjs';
import { lineHash2 } from '../server/lib/hashline.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const SERVER_PATH = path.resolve(__dirname, '..', 'server', 'index.mjs');

test('End-to-end stdio MCP server exposes core tools, app-only UI tools, ui:// resource, and completes pack->apply->rollback', async () => {
  const ws = fs.mkdtempSync(path.join(os.tmpdir(), 'oneshot-mcp-ws-'));
  const dataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'oneshot-mcp-data-'));
  const targetFile = path.join(ws, 'math.js');
  const orig = 'export function square(n) {\n  return n * n;\n}\n';
  fs.writeFileSync(targetFile, orig, 'utf8');

  const transport = new StdioClientTransport({
    command: process.execPath,
    args: [SERVER_PATH],
    env: { ...process.env, PLUGIN_DATA_DIR: dataDir },
  });
  const client = new Client({ name: 'oneshot-test-client', version: '1.0.0' }, { capabilities: {} });

  try {
    await client.connect(transport);

    // 1. Verify tools/list metadata, app-only visibility, and Antigravity-compatible JSON schemas (no tuple array items)
    const listed = await client.listTools();
    const byName = new Map(listed.tools.map((t) => [t.name, t]));
    assert.ok(byName.has('pack_context'));
    assert.ok(byName.has('apply_patch_batch'));
    assert.ok(byName.has('rollback_patch'));
    assert.ok(byName.has('open_packer_ui'));

    function assertNoTupleArrayItems(node, trail = '') {
      if (!node || typeof node !== 'object') return;
      assert.equal(Array.isArray(node.items), false, `Tuple array items rejected by Antigravity at ${trail}`);
      assert.equal('prefixItems' in node, false, `prefixItems rejected by Antigravity at ${trail}`);
      for (const [k, v] of Object.entries(node)) {
        if (v && typeof v === 'object') assertNoTupleArrayItems(v, `${trail}.${k}`);
      }
    }
    for (const tool of listed.tools) {
      assertNoTupleArrayItems(tool.inputSchema, tool.name);
    }

    const uiTool = byName.get('open_packer_ui');
    assert.equal(uiTool._meta?.ui?.resourceUri, PACKER_APP_URI);
    assert.ok(
      uiTool._meta?.['com.google.antigravity/ui']?.entrypoints?.some((e) => e.type === 'aux_pane'),
    );

    const appOnlyTool = byName.get('app_scan_workspace');
    assert.deepEqual(appOnlyTool._meta?.ui?.visibility, ['app']);

    // 2. Verify ui:// resource MIME type & self-contained HTML
    const resources = await client.listResources();
    assert.ok(resources.resources.some((r) => r.uri === PACKER_APP_URI));
    const htmlRes = await client.readResource({ uri: PACKER_APP_URI });
    assert.equal(htmlRes.contents[0].mimeType, 'text/html;profile=mcp-app');
    assert.match(htmlRes.contents[0].text, /<!doctype html>/i);
    assert.ok(htmlRes.contents[0].text.length > 5000);

    // 3. Full pack -> apply -> rollback over MCP stdio
    const packCall = await client.callTool({
      name: 'pack_context',
      arguments: { mode: 'pack', workspace_root: ws, targets: ['math.js'], auto_deps: false },
    });
    const packed = JSON.parse(packCall.content[0].text);
    assert.equal(packed.edit_format, 'selective_hashline');

    const anchor2 = `2:${lineHash2('  return n * n;')}`;
    const refused = await client.callTool({
      name: 'apply_patch_batch',
      arguments: {
        bundle_id: packed.bundle_id, dry_run: true,
        edits: [{ path: 'math.js', hunks: [{ start_anchor: anchor2, replacement: '  const a = ;' }] }],
      },
    });
    assert.deepEqual(JSON.parse(refused.content[0].text), refused.structuredContent);
    assert.equal(refused.structuredContent.status, 'SYNTAX_ERROR');
    assert.deepEqual(refused.structuredContent.syntax_checks, [{ path: 'math.js', status: 'syntax_error' }]);
    assert.equal(fs.readFileSync(targetFile, 'utf8'), orig);

    const applyCall = await client.callTool({
      name: 'apply_patch_batch',
      arguments: {
        bundle_id: packed.bundle_id,
        format: 'selective_hashline',
        edits: [
          {
            path: 'math.js',
            hunks: [{ start_anchor: anchor2, replacement: '  return n * n * n;' }],
          },
        ],
      },
    });
    const applied = JSON.parse(applyCall.content[0].text);
    assert.deepEqual(applied, applyCall.structuredContent);
    assert.deepEqual(applied.syntax_checks, [{ path: 'math.js', status: 'ok' }]);
    assert.equal(applied.status, 'SUCCESS');
    assert.match(fs.readFileSync(targetFile, 'utf8'), /n \* n \* n/);

    const rbCall = await client.callTool({
      name: 'rollback_patch',
      arguments: { batch_id: applied.batch_id },
    });
    const rb = JSON.parse(rbCall.content[0].text);
    assert.equal(rb.status, 'RESTORED');
    assert.equal(fs.readFileSync(targetFile, 'utf8'), orig);

    // 4. Verify entrypoint empty-args launch works cleanly
    const uiOpen = await client.callTool({ name: 'open_packer_ui', arguments: { workspace_root: ws } });
    assert.equal(uiOpen.structuredContent.workspace_root, path.resolve(ws));
  } finally {
    await client.close();
    fs.rmSync(ws, { recursive: true, force: true });
    fs.rmSync(dataDir, { recursive: true, force: true });
  }
});
