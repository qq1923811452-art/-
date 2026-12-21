# OneShot Patcher

Only for OneShot work:

- Discover the active editor or strict verifier. Never cross from staging to writing.
- On attach, restart or compression, resume by ID and workspace only. Require
  a verified chain. Read main then ordered deltas; for a retained verified
  prefix read just its new tail. Missing context or drift requires a repack.
- Respect each file's format, original lines and visible segments. Skeletons,
  folded gaps, redactions and repair deltas are not write grants.
- Report dry run, staging, syntax, tests and commits separately. Never grant
  approval, force rollback, guess anchors or bypass a refusal with another tool.
