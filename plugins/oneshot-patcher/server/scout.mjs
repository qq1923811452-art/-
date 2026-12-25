#!/usr/bin/env node
// Separate stdio entry: no editor, recovery scan, UI or history handlers.
import fs from 'node:fs';
import path from 'node:path';
import { McpServer } from '@modelcontextprotocol/sdk/server/mcp.js';
import { StdioServerTransport } from '@modelcontextprotocol/sdk/server/stdio.js';
import { z } from 'zod';
import { packContext } from './lib/packer.mjs';
import { evidenceFields } from './lib/pack-schema.mjs';
import { disjointRoots, isMainModule, isPrivateStoragePath, resolveWorkspaceRoot } from './lib/paths.mjs';

function bindScout() {
  const dir = process.env.PLUGIN_DATA_DIR;
  if (process.env.ONESHOT_WORKSPACE_POLICY !== 'fixed' || !dir || !path.isAbsolute(dir) || dir.includes('${')) {
    throw new Error('Expected a fixed workspace and a separate absolute PLUGIN_DATA_DIR');
  }
  const workspace = resolveWorkspaceRoot();
  const data = fs.realpathSync(dir);
  if (!isPrivateStoragePath(data) || !disjointRoots(workspace, data) || data.includes('${')) {
    throw new Error('Use separate private storage');
  }
  const bundles = path.join(data, 'bundles');
  const store = fs.statSync(data, { bigint: true });
  let history;
  function scoutGuard() {
    const now = fs.lstatSync(data, { bigint: true });
    const current = fs.lstatSync(bundles, { bigint: true, throwIfNoEntry: false });
    if (resolveWorkspaceRoot() !== workspace || fs.realpathSync(dir) !== data ||
        !now.isDirectory() || now.dev !== store.dev || now.ino !== store.ino ||
        (current && (!current.isDirectory() || fs.realpathSync(bundles) !== bundles)) ||
        (history && (current?.dev !== history.dev || current?.ino !== history.ino))) {
      throw new Error('Scout binding changed');
    }
    history ??= current;
  }
  scoutGuard();
  return { data, workspace, scoutGuard };
}

const text = z.string().min(1).max(512);
const patterns = z.array(text).max(128).optional();
const search = {
  query: text.optional(), queries: z.array(text).min(1).max(32).optional(),
  regex: z.boolean().optional(), max_discover: z.number().int().positive().max(100).optional(),
};
const selection = {
  targets: z.array(z.string().min(1).max(641)).min(1).max(32).optional(),
  skeletons: z.array(text).max(32).optional(),
  slices: evidenceFields.reference_slices.describe('Editable target ranges, 1-based inclusive.'),
  ...evidenceFields,
  auto_deps: z.boolean().optional(), token_budget: z.number().int().positive().optional(),
  format: z.enum(['auto', 'selective_hashline', 'search_replace']).optional(),
};
const inputSchema = z.strictObject({
  mode: z.enum(['discover', 'pack']), workspace_root: z.string().refine(path.isAbsolute).optional(),
  include: patterns, exclude: patterns, skip_repo_map: z.literal(true).optional(),
  ...search, ...selection,
});

function result(payload, isError = false) {
  return { isError, structuredContent: payload, content: [{ type: 'text', text: JSON.stringify(payload) }] };
}

function createScout() {
  const { data, workspace, scoutGuard } = bindScout();
  const server = new McpServer({ name: 'oneshot-scout', version: '1.2.0' });
  server.registerTool('pack_context', {
    title: 'OneShot Scout',
    description: 'Fixed project only. Discover candidates without source or pack selected relative targets into a new local bundle. Returns a pointer for the parent editor. No resume, Delta, writes to project or UI.',
    inputSchema,
  }, async args => {
    const discover = args.mode === 'discover';
    if (Object.keys(discover ? selection : search).some(k => Object.hasOwn(args, k)) ||
        (!discover && !args.targets)) {
      return result({ error: 'INVALID_SELECTION_OR_MODE' }, true);
    }
    try {
      scoutGuard();
      resolveWorkspaceRoot(args.workspace_root);
      const packed = await packContext({
        auto_deps: false, ...args, skip_repo_map: true, workspace_root: workspace, plugin_data_dir: data,
      }, { scoutGuard });
      scoutGuard();
      // Use explicit projections: no XML, map, local paths or per-file digests.
      const { mode, warnings } = packed;
      if (discover) {
        const { candidates, search_stats, matched_count } = packed;
        return result({ mode, candidates, matched_count, ...(search_stats && { search_stats }), warnings });
      }
      const { bundle_id, bundle_xml_sha256, context_fingerprint, edit_format, token_count,
        token_advisory, target_files, skeleton_files } = packed;
      return result({ mode, bundle_id, bundle_xml_sha256, context_fingerprint, edit_format,
        token_count, token_advisory, target_files, skeleton_files, warnings });
    } catch {
      return result({ error: 'SCOUT_REFUSED' }, true);
    }
  });
  return server;
}

if (isMainModule(import.meta.url)) {
  await createScout().connect(new StdioServerTransport());
}
