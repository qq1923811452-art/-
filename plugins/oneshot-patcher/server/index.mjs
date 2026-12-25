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
import { applyPatchBatch, listRecentBatches, rollbackPatch, scanRecovery } from './lib/applier.mjs';
import { isMainModule, resolvePluginDataDir, resolveWorkspaceRoot } from './lib/paths.mjs';
import { redactErrorMessage } from './lib/secrets.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const PLUGIN_ROOT = path.resolve(__dirname, '..');
export const PACKER_APP_URI = 'ui://oneshot-patcher/packer.html';

const writeRoot = z.string().regex(/\S/).optional();
const hunkFields = {
  diff: z.string().optional(),
  start_anchor: z.string().optional(),
  end_anchor: z.string().optional(),
  after_anchor: z.string().optional(),
  insert_at_top: z.boolean().optional(),
  search: z.string().optional(),
  replace: z.string().optional(),
  replacement: z.string().optional(),
  start_line: z.number().int().optional(),
};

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

function errorToolResult(err) {
  const payload = { error: redactErrorMessage(err?.message || String(err)) };
  return {
    isError: true,
    content: [{ type: 'text', text: JSON.stringify(payload) }],
    structuredContent: payload,
  };
}

export function createOneShotServer() {
  const ui = process.env.ONESHOT_UI_MODE || 'enabled';
  if (!['disabled','enabled'].includes(ui)) throw new Error('Invalid ONESHOT_UI_MODE');
  const server = new McpServer(
    { name: 'oneshot-patcher', version: '1.1.0' },
    { capabilities: ui === 'disabled' ? { tools: {} } : { tools: {}, resources: {} } },
  );

  // ===========================================================================
  // MODEL-VISIBLE CORE TOOLS (kept ultra-compact for minimal tools/list tokens)
  // ===========================================================================

  const evidenceFields = {
    include_navigation: z.boolean().describe('Pack only: add read-only slice navigation and static graph coverage if space permits.').optional(),
    reference_slices: z.preprocess(
      // Reject a mixed request before record parsing silently strips this key.
      v => v && Object.hasOwn(v, '__proto__') ? null : v,
      z.record(
        z.string().min(1).max(512),
        z.array(z.array(z.number().int().positive()).length(2).refine(([a, b]) => a <= b)).min(1).max(128),
      ).refine(refs => {
        const lists = Object.values(refs);
        return lists.length > 0 && lists.length <= 32 && lists.reduce((n, v) => n + v.length, 0) <= 128;
      }),
    ).meta({ minProperties: 1, maxProperties: 32,
      description: 'Pack only: read-only ranges per relative path, 1-based inclusive; 128 ranges total.' }).optional(),
    include_test_contracts: z.boolean().describe('Pack only: include matching JS/TS and Kotlin JUnit tests as read-only evidence, never execute them.').optional(),
    include_contracts: z.boolean().describe('Pack only: read-only JS/TS caller and argument sources or Kotlin type and consumer excerpts.').optional(),
    mentioned_refs: z.array(z.string().min(3).max(641).regex(
      /^[^:\\\p{Cc}]+:[A-Za-z_$][\w$]{0,127}$/u)).min(1).max(8)
      .describe('Read-only path:name references to JS/TS exports or Kotlin .kt top-level declarations; requires include_contracts.').optional(),
    test_hint: z.string().min(1).max(160).refine(
      v => !!v.trim() && v.isWellFormed() && !/[\p{Cc}\u2028\u2029]/u.test(v))
      .describe('Optional literal test title or Kotlin method name hint for include_test_contracts.').optional(),
  };

  server.registerTool(
    'pack_context',
    {
      title: 'Pack Context (0-Token Engine)',
      description:
        'Discover: one query uses hybrid search, regex does not; nonempty queries take precedence (OR). Pack editable targets or slices with optional read-only references, tests, contracts and navigation into local XML. Returns token_count and Hashline token_advisory. Append immutable deltas or verify and resume read-only.',
      inputSchema: z.strictObject({
        mode: z.enum(['discover', 'pack', 'append_delta', 'resume']).optional(),
        bundle_id: z.string().optional(),
        workspace_root: z.string().optional(),
        query: z.string().optional(),
        queries: z.array(z.string()).optional(),
        regex: z.boolean().optional(),
        targets: z.array(z.string()).optional(),
        skeletons: z.array(z.string()).optional(),
        need_files: z.array(z.string()).optional(),
        slices: z.record(z.string(), z.array(z.array(z.number().int()))).optional(),
        ...evidenceFields,
        include: z.array(z.string()).optional(),
        exclude: z.array(z.string()).optional(),
        auto_deps: z.boolean().optional(),
        token_budget: z.number().int().positive().optional(),
        soft_warn_tokens: z.number().int().positive().optional(),
        hard_cap_tokens: z.number().int().positive().optional(),
        format: z.enum(['auto', 'selective_hashline', 'search_replace']).optional(),
        append_to_bundle_id: z.string().optional(),
        delta_tier: z.enum(['editable', 'skeleton']).optional(),
        max_discover: z.number().int().positive().optional(),
        skip_repo_map: z.boolean().optional(),
        include_repo_map: z.boolean().optional(),
      }),
    },
    async (args) => {
      try {
        const result = await packContext(args || {});
        return jsonToolResult(result);
      } catch (err) {
        return errorToolResult(err);
      }
    },
  );

  server.registerTool(
    'apply_patch_batch',
    {
      title: 'Apply Patch Batch (0-Token Atomic Engine)',
      description:
        'Deterministically applies multi-file Selective Hashline or 4-tier fuzzy SEARCH/REPLACE patches with SHA-256 optimistic locking, shadow snapshot, in-memory Tree-sitter syntax pre-check, and atomic write.',
      inputSchema: z.strictObject({
        bundle_id: z.string().optional(),
        delta_id: z.string().trim().min(1).optional(),
        workspace_root: writeRoot,
        format: z.enum(['selective_hashline', 'search_replace']).optional(),
        dry_run: z.boolean().optional(),
        atomic_all: z.boolean().optional(),
        skip_syntax_check: z.boolean().optional(),
        strict_syntax_check: z.boolean().optional(),
        allow_partial_on_syntax_error: z.boolean().optional(),
        edits: z.array(
          z.strictObject({
            path: z.string(),
            expected_sha256: z.string().optional(),
            delta_id: z.string().trim().min(1).optional(),
            format: z.enum(['selective_hashline', 'search_replace']).optional(),
            action: z.enum(['modify', 'create', 'delete']).optional(),
            create_file: z.boolean().optional(),
            delete_file: z.boolean().optional(),
            content: z.string().optional(),
            overwrite: z.boolean().optional(),
            hunks: z.array(z.strictObject(hunkFields)).optional(),
            ...hunkFields,
          }).refine(e => !(e.create_file && e.delete_file) &&
            (!e.action || e.create_file === undefined || e.create_file === (e.action === 'create')) &&
            (!e.action || e.delete_file === undefined || e.delete_file === (e.action === 'delete')),
            'Conflicting file actions'),
        ),
      }),
    },
    async (args) => {
      try {
        const result = await applyPatchBatch(args || {});
        return jsonToolResult(result);
      } catch (err) {
        return errorToolResult(err);
      }
    },
  );

  server.registerTool(
    'rollback_patch',
    {
      title: 'Rollback Patch Snapshot',
      description:
        'Atomically restores all files modified, created, or deleted by a batch_id from its shadow snapshot. Verifies post-patch SHA-256 unless force: true, and always verifies backup integrity.',
      inputSchema: z.strictObject({
        batch_id: z.string(),
        workspace_root: writeRoot,
        force: z.boolean().optional(),
      }),
    },
    async (args) => {
      try {
        const result = await rollbackPatch(process.env.ONESHOT_WORKSPACE_POLICY === 'fixed'
          ? {...args, workspace_root: resolveWorkspaceRoot(args.workspace_root)} : args);
        return jsonToolResult(result);
      } catch (err) {
        return errorToolResult(err);
      }
    },
  );

  if (ui === 'disabled') return server;
  // ===========================================================================
  // INTERACTIVE MCP APP ENTRYPOINT (Side Pane & Global Sidebar)
  // ===========================================================================

  registerAppTool(
    server,
    'open_packer_ui',
    {
      title: 'OneShot Packer',
      description: 'Open the interactive OneShot Packer side-pane UI to visually select Tier 1/Tier 2 files, monitor token budgets, build bundles, and manage snapshots.',
      inputSchema: z.strictObject({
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
      try {
        const rawRequestedWorkspaceRoot = typeof args?.workspace_root === 'string'
          ? args.workspace_root
          : '';
        const requestedWorkspaceRoot = rawRequestedWorkspaceRoot.trim().length > 0
          ? rawRequestedWorkspaceRoot
          : '';
        const requestedQuery = typeof args?.query === 'string' ? args.query : '';
        const workspaceRoot = resolveWorkspaceRoot(requestedWorkspaceRoot);
        const dataDir = resolvePluginDataDir();
        const discovery = await packContext({
          mode: 'discover',
          workspace_root: workspaceRoot,
          query: requestedQuery,
          max_discover: 150,
          skip_repo_map: true,
        });
        const payload = {
          workspace_root: workspaceRoot,
          workspace_policy: process.env.ONESHOT_WORKSPACE_POLICY || 'dynamic',
          requested_workspace_root: requestedWorkspaceRoot,
          requested_query: requestedQuery,
          plugin_data_dir: dataDir,
          default_token_budget: Number(process.env.DEFAULT_TOKEN_BUDGET || 35000),
          soft_warn_tokens: Number(process.env.SOFT_WARN_TOKENS || 50000),
          hard_cap_tokens: Number(process.env.HARD_CAP_TOKENS || 85000),
          candidates: discovery.candidates,
          search_engine: discovery.search_engine,
          recent_bundles: listSavedBundles(dataDir, 15, { workspaceRoot }),
          recent_batches: listRecentBatches(dataDir, 15, { workspaceRoot }),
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
      } catch (err) {
        return errorToolResult(err);
      }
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
      description: 'List files or use a single non-regex query for hybrid search in the OneShot Packer UI.',
      inputSchema: z.strictObject({
        workspace_root: z.string().optional(),
        query: z.string().optional(),
        regex: z.boolean().optional(),
        include: z.array(z.string()).optional(),
        max_discover: z.number().int().positive().optional(),
      }),
      _meta: { ui: { visibility: ['app'] } },
    },
    async (args) => {
      try {
        const workspaceRoot = resolveWorkspaceRoot(args?.workspace_root);
        const discovery = await packContext({
          mode: 'discover',
          workspace_root: workspaceRoot,
          query: args?.query || '',
          regex: Boolean(args?.regex),
          include: args?.include || [],
          max_discover: args?.max_discover || 200,
          skip_repo_map: true,
        });
        return jsonToolResult({...discovery, workspace_policy: process.env.ONESHOT_WORKSPACE_POLICY || 'dynamic'});
      } catch (err) {
        return errorToolResult(err);
      }
    },
  );

  // Unlike the legacy model input, an invalid UI selection must never turn
  // into a whole-file request. Check keys before record parsing strips them.
  const appSlices = z.preprocess(
    v => v && ['__proto__','prototype','constructor'].some(k => Object.hasOwn(v,k)) ? null : v,
    z.record(z.string().min(1), z.array(
      z.array(z.number().int().positive().refine(Number.isSafeInteger)).length(2).refine(([a,b]) => a <= b),
    ).min(1)).refine(map => {
      const paths = Object.keys(map);
      return paths.length > 0 && paths.every(rel => rel.isWellFormed() && !/[:\\\p{Cc}]/u.test(rel) &&
        rel.split('/').every(p => p && !['.', '..', '__proto__'].includes(p)));
    }),
  ).meta({minProperties:1, description:'Selected Tier 1 paths to 1-based inclusive line ranges.'});
  const appEvidence = {slices:appSlices.optional(), ...evidenceFields};

  registerAppTool(
    server,
    'app_build_bundle',
    {
      title: 'Build Bundle (App Only)',
      description: 'Pack selected files or slices with optional read-only references, tests, contracts and navigation. Returns a pointer, token_count and a Hashline token_advisory.',
      inputSchema: z.strictObject({
        workspace_root: z.string().optional(),
        targets: z.array(z.string()),
        skeletons: z.array(z.string()).optional(),
        ...appEvidence,
        auto_deps: z.boolean().optional(),
        token_budget: z.number().int().positive().optional(),
        format: z.enum(['auto', 'selective_hashline', 'search_replace']).optional(),
      }),
      _meta: { ui: { visibility: ['app'] } },
    },
    async (args) => {
      try {
        if (args.slices) {
          const targets = new Set(args.targets);
          if (Object.keys(args.slices).some(rel => !targets.has(rel))) {
            throw new Error('Each slices path must match a selected Tier 1 target.');
          }
        }
        const options = {};
        for (const key of Object.keys(appEvidence)) {
          if (args[key] !== undefined) options[key] = args[key];
        }
        const result = await packContext({
          ...options,
          mode: 'pack',
          workspace_root: args?.workspace_root,
          targets: args?.targets || [],
          skeletons: args?.skeletons || [],
          auto_deps: args?.auto_deps !== false,
          token_budget: args?.token_budget,
          format: args?.format || 'auto',
        });
        return jsonToolResult(result);
      } catch (err) {
        return errorToolResult(err);
      }
    },
  );

  registerAppTool(
    server,
    'app_list_history',
    {
      title: 'List Bundles & Snapshots (App Only)',
      description: 'Returns saved bundles and recent patch snapshot batches scoped to the workspace for the UI.',
      inputSchema: z.strictObject({
        workspace_root: z.string().optional(),
      }),
      _meta: { ui: { visibility: ['app'] } },
    },
    async (args) => {
      try {
        const dataDir = resolvePluginDataDir();
        // I05: Always scope to an explicit or default workspace root; omitted/blank never degrades to global history
        const rawWs = typeof args?.workspace_root === 'string' && args.workspace_root.trim().length > 0
          ? args.workspace_root
          : '';
        const workspaceRoot = resolveWorkspaceRoot(rawWs);
        return jsonToolResult({
          recent_bundles: listSavedBundles(dataDir, 20, { workspaceRoot }),
          recent_batches: listRecentBatches(dataDir, 20, { workspaceRoot }),
        });
      } catch (err) {
        return errorToolResult(err);
      }
    },
  );

  registerAppTool(
    server,
    'app_rollback_batch',
    {
      title: 'Rollback Snapshot (App Only)',
      description: 'Rolls back a snapshot batch directly from the OneShot Packer UI, enforcing workspace ownership.',
      inputSchema: z.strictObject({
        batch_id: z.string(),
        workspace_root: writeRoot,
        force: z.boolean().optional(),
      }),
      _meta: { ui: { visibility: ['app'] } },
    },
    async (args) => {
      try {
        // I05: Always enforce workspace ownership on App rollback (core rollback_patch retains by-ID contract)
        const rawWs = typeof args?.workspace_root === 'string' && args.workspace_root.trim().length > 0
          ? args.workspace_root
          : '';
        const workspaceRoot = resolveWorkspaceRoot(rawWs);
        const result = await rollbackPatch({
          batch_id: args.batch_id,
          workspace_root: workspaceRoot,
          force: Boolean(args.force),
        });
        return jsonToolResult(result);
      } catch (err) {
        return errorToolResult(err);
      }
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

if (isMainModule(import.meta.url)) {
  try {
    const {pending, unreadable} = scanRecovery();
    if (pending.length || unreadable) console.error(JSON.stringify({
      event:'oneshot_recovery', pending:pending.slice(0,20), total:pending.length,
      unreadable, hint:'Inspect with recover.mjs before recovery. No files restored.',
    }));
  } catch { console.error('OneShot snapshot scan unavailable; inspect private state manually.'); }
  const server = createOneShotServer();
  const transport = new StdioServerTransport();
  await server.connect(transport);
}
