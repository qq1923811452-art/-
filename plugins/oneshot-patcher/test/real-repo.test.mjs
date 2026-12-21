import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { packContext } from '../server/lib/packer.mjs';
import { applyPatchBatch } from '../server/lib/applier.mjs';
import { lineHash2 } from '../server/lib/hashline.mjs';
import { normalizeToLf } from '../server/lib/paths.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const REAL_REPO = process.env.ONESHOT_REAL_REPO || path.resolve(__dirname, '..', '..', '..');

test('Real-repo verification on Mistbell Tavern (890-file Kotlin/Android repo, non-destructive)', async (t) => {
  if (!fs.existsSync(REAL_REPO)) {
    t.skip(`Real repo not present at ${REAL_REPO}`);
    return;
  }

  const dataDir = fs.mkdtempSync(path.join(os.tmpdir(), 'oneshot-realrepo-data-'));
  try {
    // 1. Discover Kotlin files via native ripgrep + PageRank Repo Map
    const t0 = Date.now();
    const disc = await packContext({
      mode: 'discover',
      workspace_root: REAL_REPO,
      plugin_data_dir: dataDir,
      include: ['**/*.kt'],
      max_discover: 60,
    });
    const discMs = Date.now() - t0;

    assert.equal(disc.search_engine, 'ripgrep');
    assert.ok(disc.candidates.length > 10, `Expected >10 .kt files, got ${disc.candidates.length}`);
    assert.ok(!disc.candidates.some((c) => c.path.endsWith('.onnx')), 'Binary .onnx must never be included');
    assert.ok(disc.repo_map.length > 100, 'Expected non-empty PageRank Repo Map');
    assert.ok(disc.repo_map_tokens <= 1500, 'Repo map should stay within <= 1500 tokens');

    // Pick a moderate Kotlin file (~50-400 lines) for non-destructive pack + dry_run apply
    const candidate =
      disc.candidates.find((c) => c.est_tokens > 300 && c.est_tokens < 4000) ||
      disc.candidates[0];
    assert.ok(candidate, 'Must find a Kotlin target file');

    // 2. Pack Tier 1 Kotlin target + auto_deps Tier 2 folded skeletons
    const packed = await packContext({
      mode: 'pack',
      workspace_root: REAL_REPO,
      plugin_data_dir: dataDir,
      targets: [candidate.path],
      auto_deps: true,
      format: 'auto',
    });
    assert.equal(packed.edit_format, 'selective_hashline');
    assert.deepEqual(packed.target_files, [candidate.path]);
    assert.ok(fs.existsSync(packed.bundle_path));
    assert.ok(packed.token_count > 100 && packed.token_count < 50000);

    // 3. Dry-run Selective Hashline + Kotlin Tree-sitter syntax pre-check (zero disk mutation!)
    const targetAbs = path.join(REAL_REPO, candidate.path);
    const origContent = fs.readFileSync(targetAbs, 'utf8');
    const lines = normalizeToLf(origContent).split('\n');
    const firstLine = lines[0];
    const anchor1 = `1:${lineHash2(firstLine)}`;

    const dryRes = await applyPatchBatch({
      bundle_id: packed.bundle_id,
      plugin_data_dir: dataDir,
      format: 'selective_hashline',
      dry_run: true,
      edits: [
        {
          path: candidate.path,
          hunks: [
            {
              start_anchor: anchor1,
              replacement: `// oneshot dry-run verification\n${firstLine}`,
            },
          ],
        },
      ],
    });
    assert.equal(dryRes.status, 'DRY_RUN_OK');
    assert.deepEqual(dryRes.applied_files, [candidate.path]);
    assert.equal(dryRes.syntax_errors.length, 0);
    // Verify real repo was NOT modified
    assert.equal(fs.readFileSync(targetAbs, 'utf8'), origContent);

    console.log(
      `[real-repo] mistbell-tavern verified in ${discMs}ms: target=${candidate.path}, skeletons=${packed.skeleton_files.length}, bundle_tokens=${packed.token_count}`,
    );
  } finally {
    fs.rmSync(dataDir, { recursive: true, force: true });
  }
});
