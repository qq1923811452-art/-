#!/usr/bin/env node
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { McpServer } from '@modelcontextprotocol/sdk/server/mcp.js';
import { StdioServerTransport } from '@modelcontextprotocol/sdk/server/stdio.js';
import {
  registerAppResource,
  registerAppTool,
  RESOURCE_MIME_TYPE,
} from '@modelcontextprotocol/ext-apps/server';
import { z } from 'zod';
import { listSavedBundles, packContext } from './lib/packer.mjs';
import { applyPatchBatch, listRecentBatches, rollbackPatch } from './lib/applier.mjs';
import { resolvePluginDataDir, resolveWorkspaceRoot } from './lib/paths.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const PLUGIN_ROOT = path.resolve(__dirname, '..');
export const PACKER_APP_URI = 'ui://oneshot-patcher/packer.html';

function readPackerHtml() {
  const overridePath = process.env.ONESHOT_APP_HTML;
  const htmlPath = overridePath && fs.existsSync(overridePath)
    ? overridePath
    : path.join(PLUGIN_ROOT, 'ui', 'dist', 'packer.html');
  if (fs.existsSync(htmlPath)) {
    return fs.readFileSync(htmlPath, 'utf8');
  }
  return `<!doctype html><html><body style="font-family:sans-serif;padding:16px"><h3>OneShot Packer UI not built</h3><p>Run <code>npm run build:ui</code> in ${PLUGIN_ROOT}</p></body></html>`;
}

function jsonToolResult(payload) {
  return {
    content: [{ type: 'text', text: JSON.stringify(payload) }],
    structuredContent: payload,
  };
}

export function createOneShotServer() {
  const server = new McpServer(
    { name: 'oneshot-patcher', version: '1.0.0' },
    { capabilities: { tools: {}, resources: {} } },
  );

  // ===========================================================================
  // MODEL-VISIBLE CORE TOOLS (kept ultra-compact for minimal tools/list tokens)
  // ===========================================================================

  server.registerTool(
    'pack_context',
    {
      title: 'Pack Context (0-Token Engine)',
      description:
        '0-token context engine: discover candidate files via ripgrep + PageRank repo map, pack tiered XML bundle (Tier 1 full/Hashline + Tier 2 Tree-sitter skeletons) to disk, or append immutable delta files.',
      inputSchema: z.object({
        mode: z.enum(['discover', 'pack', 'append_delta']).optional(),
        workspace_root: z.string().optional(),
        query: z.string().optional(),
        regex: z.boolean().optional(),
        targets: z.array(z.string()).optional(),
        skeletons: z.array(z.string()).optional(),
        need_files: z.array(z.string()).optional(),
        slices: z.record(z.string(), z.array(z.array(z.number().int()))).optional(),
        include: z.array(z.string()).optional(),
        exclude: z.array(z.string()).optional(),
        auto_deps: z.boolean().optional(),
        token_budget: z.number().int().positive().optional(),
        format: z.enum(['auto', 'selective_hashline', 'search_replace']).optional(),
        append_to_bundle_id: z.string().optional(),
        delta_tier: z.enum(['editable', 'skeleton']).optional(),
        max_discover: z.number().int().positive().optional(),
      }),
    },
    async (args) => {
      const result = await packContext(args || {});
      return jsonToolResult(result);
    },
  );

  server.registerTool(
    'apply_patch_batch',
    {
      title: 'Apply Patch Batch (0-Token Atomic Engine)',
      description:
        'Deterministically applies multi-file Selective Hashline or 4-tier fuzzy SEARCH/REPLACE patches with SHA-256 optimistic locking, shadow snapshot, in-memory Tree-sitter syntax pre-check, and atomic write.',
      inputSchema: z.object({
        bundle_id: z.string().optional(),
        workspace_root: z.string().optional(),
        format: z.enum(['selective_hashline', 'search_replace']).optional(),
        dry_run: z.boolean().optional(),
        atomic_all: z.boolean().optional(),
        skip_syntax_check: z.boolean().optional(),
        edits: z.array(
          z.object({
            path: z.string(),
            expected_sha256: z.string().optional(),
            format: z.enum(['selective_hashline', 'search_replace']).optional(),
            action: z.enum(['modify', 'create', 'delete']).optional(),
            content: z.string().optional(),
            overwrite: z.boolean().optional(),
            diff: z.string().optional(),
            hunks: z.array(z.record(z.string(), z.unknown())).optional(),
            start_anchor: z.string().optional(),
            end_anchor: z.string().optional(),
            after_anchor: z.string().optional(),
            insert_at_top: z.boolean().optional(),
            search: z.string().optional(),
            replace: z.string().optional(),
            replacement: z.string().optional(),
            start_line: z.number().int().optional(),
          }),
        ),
      }),
    },
    async (args) => {
      const result = await applyPatchBatch(args || {});
      return jsonToolResult(result);
    },
  );

  server.registerTool(
    'rollback_patch',
    {
      title: 'Rollback Patch Snapshot',
      description: 'Atomically restores all files modified, created, or deleted by a batch_id from its shadow snapshot.',
      inputSchema: z.object({
        batch_id: z.string(),
      }),
    },
    async (args) => {
      const result = await rollbackPatch(args || {});
      return jsonToolResult(result);
    },
  );

  // ===========================================================================
  // INTERACTIVE MCP APP ENTRYPOINT (Side Pane & Global Sidebar)
  // ===========================================================================

  registerAppTool(
    server,
    'open_packer_ui',
    {
      title: 'OneShot Packer',
      description: 'Open the interactive OneShot Packer side-pane UI to visually select Tier 1/Tier 2 files, monitor token budgets, build bundles, and manage snapshots.',
      inputSchema: z.object({
        workspace_root: z.string().optional(),
        query: z.string().optional(),
      }),
      _meta: {
        ui: { resourceUri: PACKER_APP_URI },
        'com.google.antigravity/ui': {
          entrypoints: [
            { type: 'aux_pane', title: 'OneShot Packer', hideFloatingComposer: true },
            { type: 'global', title: 'OneShot Packer' },
          ],
        },
      },
    },
    async (args) => {
      const workspaceRoot = resolveWorkspaceRoot(args?.workspace_root);
      const dataDir = resolvePluginDataDir();
      const discovery = await packContext({
        mode: 'discover',
        workspace_root: workspaceRoot,
        query: args?.query || '',
        max_discover: 150,
      });
      const payload = {
        workspace_root: workspaceRoot,
        plugin_data_dir: dataDir,
        default_token_budget: Number(process.env.DEFAULT_TOKEN_BUDGET || 35000),
        soft_warn_tokens: Number(process.env.SOFT_WARN_TOKENS || 50000),
        hard_cap_tokens: Number(process.env.HARD_CAP_TOKENS || 85000),
        candidates: discovery.candidates,
        search_engine: discovery.search_engine,
        recent_bundles: listSavedBundles(dataDir, 15),
        recent_batches: listRecentBatches(dataDir, 15),
      };
      return {
        content: [
          {
            type: 'text',
            text: `Opened OneShot Packer UI for ${workspaceRoot} (${discovery.candidates.length} candidate files).`,
          },
        ],
        structuredContent: payload,
      };
    },
  );

  // ===========================================================================
  // APP-ONLY TOOLS (visibility: ["app"] — zero token cost in model context!)
  // ===========================================================================

  registerAppTool(
    server,
    'app_scan_workspace',
    {
      title: 'Scan Workspace (App Only)',
      description: 'Lists or searches files in a workspace for the OneShot Packer UI.',
      inputSchema: z.object({
        workspace_root: z.string().optional(),
        query: z.string().optional(),
        regex: z.boolean().optional(),
        include: z.array(z.string()).optional(),
        max_discover: z.number().int().positive().optional(),
      }),
      _meta: { ui: { visibility: ['app'] } },
    },
    async (args) => {
      const workspaceRoot = resolveWorkspaceRoot(args?.workspace_root);
      const discovery = await packContext({
        mode: 'discover',
        workspace_root: workspaceRoot,
        query: args?.query || '',
        regex: Boolean(args?.regex),
        include: args?.include || [],
        max_discover: args?.max_discover || 200,
      });
      return jsonToolResult(discovery);
    },
  );

  registerAppTool(
    server,
    'app_build_bundle',
    {
      title: 'Build Bundle (App Only)',
      description: 'Builds a tiered XML bundle from UI selections and returns pointer manifest.',
      inputSchema: z.object({
        workspace_root: z.string().optional(),
        targets: z.array(z.string()),
        skeletons: z.array(z.string()).optional(),
        auto_deps: z.boolean().optional(),
        token_budget: z.number().int().positive().optional(),
        format: z.enum(['auto', 'selective_hashline', 'search_replace']).optional(),
      }),
      _meta: { ui: { visibility: ['app'] } },
    },
    async (args) => {
      const result = await packContext({
        mode: 'pack',
        workspace_root: args?.workspace_root,
        targets: args?.targets || [],
        skeletons: args?.skeletons || [],
        auto_deps: args?.auto_deps !== false,
        token_budget: args?.token_budget,
        format: args?.format || 'auto',
      });
      return jsonToolResult(result);
    },
  );

  registerAppTool(
    server,
    'app_list_history',
    {
      title: 'List Bundles & Snapshots (App Only)',
      description: 'Returns saved bundles and recent patch snapshot batches for the UI.',
      inputSchema: z.object({}),
      _meta: { ui: { visibility: ['app'] } },
    },
    async () => {
      const dataDir = resolvePluginDataDir();
      return jsonToolResult({
        recent_bundles: listSavedBundles(dataDir, 20),
        recent_batches: listRecentBatches(dataDir, 20),
      });
    },
  );

  registerAppTool(
    server,
    'app_rollback_batch',
    {
      title: 'Rollback Snapshot (App Only)',
      description: 'Rolls back a snapshot batch directly from the OneShot Packer UI.',
      inputSchema: z.object({
        batch_id: z.string(),
      }),
      _meta: { ui: { visibility: ['app'] } },
    },
    async (args) => {
      const result = await rollbackPatch({ batch_id: args.batch_id });
      return jsonToolResult(result);
    },
  );

  // ===========================================================================
  // UI RESOURCE (text/html;profile=mcp-app)
  // ===========================================================================

  registerAppResource(
    server,
    'OneShot Packer UI',
    PACKER_APP_URI,
    {
      description: 'Interactive Tier 1 / Tier 2 source bundle packer and snapshot manager.',
      mimeType: RESOURCE_MIME_TYPE,
      _meta: {
        ui: {
          prefersBorder: false,
        },
      },
    },
    async () => ({
      contents: [
        {
          uri: PACKER_APP_URI,
          mimeType: RESOURCE_MIME_TYPE,
          text: readPackerHtml(),
        },
      ],
    }),
  );

  return server;
}

const isMain = process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url);
if (isMain) {
  const server = createOneShotServer();
  const transport = new StdioServerTransport();
  await server.connect(transport);
}
