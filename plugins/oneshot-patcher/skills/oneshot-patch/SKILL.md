---
name: oneshot-patch
description: >-
  Hybrid 3-stage token-saving coding pipeline for 3-20 file feature work and
  cross-module refactors. Uses 0-token local MCP packing (ripgrep + Tree-sitter
  skeletons + PageRank repo map) with optional flash curation, single-turn
  flagship patching (Selective Hashline / SEARCH-REPLACE), and 0-token atomic
  apply with snapshots and rollback.
---

# One-Shot Patch Protocol (Hybrid 3-Stage)

Execute these three stages strictly in order. Do NOT waste flagship turns calling `read_file` or grepping file-by-file during Stage 1 or Stage 2.

## Routing Check

- **3–20 files / multi-module feature or refactor (Sweet Spot)**: Run the full 3-stage pipeline below.
- **1–2 file trivial edit with known lines**: Skip `context-curator`; call `pack_context(mode="pack", targets=[...])` directly or use native `edit_file` if it is a 1-line tweak.
- **Unknown-root-cause runtime bug requiring iterative log instrumentation**: Cap incremental delta rounds to ≤ 3, or hand off to native debugging.

## Stage 1: Context Packing (Filesystem Pointer Handoff)

1. **Known targets** (user already `@`-mentioned exact target files):
   - Skip subagents completely (0 extra LLM calls).
   - Call `call_mcp_tool(ServerName="oneshot-patcher_packer", ToolName="pack_context", Arguments={ mode: "pack", workspace_root: "<workspace>", targets: [...], auto_deps: true, format: "auto" })`.
2. **Ambiguous requirement** (files not yet identified):
   - Call `invoke_subagent(TypeName="context-curator", Model="flash", Role="Context Curator", Prompt="...")` with the workspace root and task goal.
   - Wait for its compact JSON pointer manifest (`bundle_id`, `bundle_path`, `token_count`, `edit_format`, `target_files`, `skeleton_files`).
3. **Single Read**:
   - Read `bundle_path` in **ONE** `read_file` call (if the user already attached a pre-packed bundle pointer from the **OneShot Packer** side-pane UI, skip directly to reading `bundle_path`).

## Stage 2: Single-Turn Flagship Decision

1. Carefully read the XML `<oneshot_bundle>` content. Every `<file>` tag includes `path`, `tier` (`editable` or `skeleton`), and `sha256`.
2. **Escape Hatch (`<need_files>` + Append-Only Delta)**:
   - If critical implementation logic was folded inside a Tier 2 skeleton or a dependency is missing, **DO NOT guess or hallucinate**.
   - Call `pack_context` with `append_to_bundle_id: "<bundle_id>"` and `need_files: ["path/to/file.ts:symbolOrStart-End"]` (Append-Only Delta mode). Never re-pack or re-order the initial bundle so your KV prompt cache stays intact.
   - Read ONLY the returned `delta` XML file and proceed.
3. **Complete Multi-File Patch in ONE Turn**:
   - Generate edits for ALL target files in one call using the `edit_format` specified in the bundle manifest:
     - **`selective_hashline`**: Provide `hunks: [{ start_anchor: "line:hh", end_anchor: "line:hh", replacement: "..." }]` (or `after_anchor: "line:hh"` for insertions) using the exact `line:hh|` anchors from Tier 1 files.
     - **`search_replace`**: Provide `hunks: [{ search: "...", replace: "...", start_line: N }]` with 2–3 unique surrounding context lines.

## Stage 3: 0-Token Deterministic Atomic Application

1. Call `call_mcp_tool(ServerName="oneshot-patcher_packer", ToolName="apply_patch_batch", Arguments={ bundle_id, format, edits })` **ONCE**.
2. Handle the deterministic status code cleanly:
   - **`SUCCESS`**: Report the concise list of modified files and `batch_id`. Run targeted verification tests if requested (verbose test logs are automatically compacted).
   - **`PARTIAL_FAIL`**: Do NOT regenerate the whole patch yourself. Wake `invoke_subagent(TypeName="patch-fixer", Model="flash", Role="Patch Fixer", Prompt=...)` passing ONLY the `failed_hunks` array and intended logic for those specific hunks.
   - **`STALE_CONFLICT`**: A file changed on disk since packing. Re-pack only the conflicted file via `append_to_bundle_id` and re-apply.
   - **`SYNTAX_ERROR`**: Tree-sitter caught a newly introduced `ERROR`/`MISSING` AST node before writing to disk; fix the reported syntax error line and re-apply.
   - **Catastrophic test failure**: Call `rollback_patch(batch_id)` to atomically restore every touched file from the shadow snapshot before diagnosing.

## Optional Visual Pre-Review

The user can also click **OneShot Packer** in the side-pane `+` menu (or call `open_packer_ui`) to visually pick Tier 1 / Tier 2 files, watch live token budgets, and roll back snapshots.
