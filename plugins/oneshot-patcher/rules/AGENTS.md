# OneShot Patcher

Only active when running `/oneshot-patch` or reading an `<oneshot_bundle>`:
- Never guess folded `<file tier="skeleton">` bodies; expand via `pack_context(append_to_bundle_id=..., need_files=[...])` (append-only to keep KV cache).
- Pass `bundle_id` to `apply_patch_batch`; on `PARTIAL_FAIL`, delegate only `failed_hunks` to `patch-fixer`.
