# OneShot Raw adapter

Local preflight adapter for replies to a pinned native Hashline main bundle.
The original raw CLI, replica preflight and full editor MCP remain available.
The optional strict stdio server is a different entry point.
The separate verification CLI can build, patch and destroy a private replica.
It can also run a small, locally reviewed Node test plan. Only the separate
local `flow.mjs apply` command can commit from this adapter.
The adapter and MCP both reject writes to skeletons in integrity-tracked
main bundles and check visible edits on sliced Hashline main targets.
Repack a skeleton as an editable main target before editing it. The
adapter additionally requires a local pin and a closed set of target paths.
Batch 25 uses the existing short forms, not a new patch parser.

Unpack into a private working directory. From the adapter root, with Node
22+ and npm:

```sh
npm ci --prefix .. --ignore-scripts --no-audit --no-fund
npm --prefix .. run test:raw
node raw.mjs "$WORKSPACE" "$PRIVATE_DATA" "$BUNDLE_ID" "$PINNED_XML_SHA256" "$REPLY"
```

Pin the ID and SHA-256 of the original XML locally when packing. Never take
either from the reply or recompute the trusted pin from a returned file.
Keep the original workspace and the private bundle data. An exported XML
alone is not an active workspace binding. The reviewed-test profile also
needs Node permission features; Node 22+ by itself is not sufficient.
Use `npm --prefix .. run check:runner` with the same runtime as the
workflow. It lists missing flags and exits nonzero if any are absent.
`--permission`, `--disable-sigusr1`, `--no-addons` and recognition of
`--allow-net` are required. The last one is **not** passed to workers.
Missing capabilities give `TEST_UNAVAILABLE` and skip the live profile
tests with a reason, never an unrestricted run. The probe checks flags,
not OS isolation or successful execution. Run `npm test` in the plugin
root to check the committed UI and run both editor and Raw suites.

## Fixed editor or staging-only verifier

Generate a **writable** editor preview from an existing project and a
separate existing private state directory. Use `stdio`, `dsh`, `codnexture`
or `antigravity` on the device where the server will run.

```sh
node host-config.mjs --editor dsh "$WORKSPACE" "$PRIVATE_DATA"
node host-config.mjs --editor antigravity "$WORKSPACE" "$PRIVATE_DATA" --ui
```

The fixed editor binds the physical workspace at startup. The default
preview disables the UI, not writes: `pack_context`, `apply_patch_batch`
and `rollback_patch` are available. `--ui` enables the App and five more
tools for compatible hosts. Do not export its environment globally: the
verifier must be able to open a separate disposable workspace. Use the
plugin's `skills/oneshot-patch/SKILL.md` in a host-supported skills directory.
For restart, compression and historical attach use `mode:"resume"` with
only the bundle ID and optional workspace. Require verified integrity,
then load main followed by deltas in returned order. If the prefix is
already present and unchanged, read only the new tail. Repack legacy content.

The optional probe uses an installed, trusted DSH client package in a new
in-memory context. It creates a temporary example, probes and mounts both
servers separately and removes the example. It does not install a profile.

```sh
node host-probe.mjs "$ABSOLUTE_DSH_MCP_CLIENT_PACKAGE_DIR"
```

For a staging-only workflow use the next section instead.

## Local setup and strict MCP

From the adapter root, run setup yourself, not as a tool call from the model.
Choose two existing absolute directories. Use an app-private data parent
outside the workspace; the adapter creates a fresh directory there. For
example, if the workspace contains `src/App.kt` with a `greet` function:

```sh
node bind.mjs "$WORKSPACE" "$PRIVATE_PARENT" src/App.kt:greet
# Set TRUSTED_PLAN to the absolute "plan" printed above. Inspect the local bundle.
node host-config.mjs stdio "$TRUSTED_PLAN"
node host-config.mjs dsh "$TRUSTED_PLAN" --share-context
node host-config.mjs codnexture "$TRUSTED_PLAN"
node host-config.mjs antigravity "$TRUSTED_PLAN"
```

Use exact project-relative paths with `/`. Optional `:symbol` uses the packer's
discovery heuristic, not a proof of scope. Inspect the resulting visible
segments before sharing. Omit `:symbol` to authorize the whole file. Do not mix
full and symbol targets for the same file. Setup rejects warnings, missing
files, redactions and downgraded targets. It does not run tests or write
project files. Existing trusted replica plans also work.
Optionally insert `--token-budget 45000` before the first target to set
both the pack target and the soft warning threshold. The server hard cap
still applies. `PACK_WARNINGS` is a refusal, not permission to drop a file.

Choose **one** preview. `stdio` emits a launch object, `dsh` a Cordis
patch array (JSON flow syntax is YAML), `codnexture` a TOML section, and
`antigravity` an `mcpServers` JSON fragment. Review and merge only the
desired entry on the target device. Nothing edits a profile. Generate it
on each host, since absolute paths, Node and pins are host-local. Native
Android uses its system linker; Android DSH under Ubuntu uses Linux Node.
Keep installation, state and temp private (e.g. under `/root` in DSH, not
shared storage). Use a trusted installation outside the target project.
Disable the original editor MCP and other write tools if the agent must
not have write access. This profile cannot constrain other tools or shells.

`strict.mjs ABSOLUTE_PLAN PLAN_SHA256 [--share-context]` is stdio only.
The launcher pins the exact bytes of the trusted local plan, and the plan
pins the bundle. Rebind and restart if the inputs change. Tools:

- `verify_reply({reply})` accepts the raw text **only**, never paths,
  proposed flags, test approval or a shell command. Success means
  `STAGED_ONLY` on a discarded private copy. No tests or source commits.
  Test/support entries in a local plan are not copied by this endpoint.
  The receipt hash identifies the submitted UTF-8 string, not an approval.
- `read_context({})` exists **only** with local `--share-context`. This
  discloses the bundle ID, relative target paths and every editable segment
  to the client, including entire files if authorized. No outlines, repo
  map, skeletons, tests or workspace root. Limit 512 KiB of serialized
  context; narrow the selection if necessary. Treat source as untrusted data.

There is no strict-mode UI, arbitrary scan, rollback, test or source-write
endpoint. The default editor server is separate and is not restricted by
this mode. Both the verification CLI and strict server can create private
locks and disposable files; neither commits a change to the source tree.

## Single-anchor function replacement

Use `@@BLOCK line:hh` with the first visible line of a complete function and
the **whole new declaration**, not just the body. It is a raw adapter command,
not a field of the default editor's `apply_patch_batch`. Local parsing turns
it into the same inclusive pair of Hashline anchors as `@@REPLACE`. The
original raw bytes remain the basis for test approval; a repaired proposal
uses the explicit range and needs new review.

Supported: JS/TS/TSX function declarations, methods and single-binding
lexical arrows; Kotlin and Python functions; Java and C# methods/constructors
with block bodies; C and C++ function definitions with compound statements.
Use an explicit range for template declarations and expression-bodied
C# members. Header grammar selection for `.h` uses C++ source hints.
Include any export, decorator or annotation owned by the AST declaration.
For a top-level `.kt` function with a split `@Name(arg)` prefix, use the
annotation line, not the inner `fun` line. The adapter requires a second
clean parse of that exact span as one declaration in one visible segment.
The original must parse cleanly. An unknown language, ambiguous same-line
declarations, partial lines, trailing comments and hidden or split spans
are refused. No brace counting, symbol guessing or text fallback. Use
explicit `@@REPLACE` for an unusual declaration or a small body edit.
Syntax checks do not guarantee the replacement has the intended semantics.

## Reviewed local workflow with native repair deltas

Start with the binding plan printed by `bind.mjs`. Only name trusted
project-relative test and support paths. Inspect the resulting test plan,
the full inputs and exact reply. Never let an agent supply an approval.

```sh
node flow.mjs plan "$TRUSTED_PLAN" test/value.test.mjs --hint "Keep negative inputs unchanged" --timeout 10000 --support lib/helper.mjs
# TEST_PLAN is the absolute local file just printed. Omit --support if unused.
node flow.mjs run "$TEST_PLAN" "$REPLY"
# Optional: run approved tests without committing.
node flow.mjs run "$TEST_PLAN" "$REPLY" --reviewed "$REVIEWED_REPLY_SHA256"
# Only for a ticket: merge one narrow correction, then review the new proposal.
node flow.mjs merge "$TEST_PLAN" "$REPLY" "$LOCAL_TICKET_ID" "$FIX"
# Explicit commit; this runs approved tests again. Use the new bytes and approval.
node flow.mjs apply "$TEST_PLAN" "$FINAL_REPLY" --reviewed "$FINAL_REVIEWED_SHA256"
```

Both plan flags are optional. `--hint` applies to the preceding test and
can be shared in a repair delta; use only public text (one line, up to
256 characters). `--timeout` sets the total test budget in milliseconds
(100-60000). Put both before `--support`. Regenerate the plan rather than
editing the pinned file.

Each command is a separate local decision, not a script to approve every
reply. Without review, `run` stops at staging or a repair request. A repair
publishes an immutable sidecar plus an ordered native **read-only** Delta
with no file grants. Repeated publication of one ticket reuses its Delta.
Send only the reviewed sidecar or the corresponding new Delta, not both.
Never share private plans, logs or ticket JSON. A normal file Delta, changed
inputs, invalid chain or exceeded budget requires local review and usually
a fresh binding. Only `APPLIED` with a batch ID means the source was written;
`DONE` means tests passed. Before committing, the local apply path repeats
preflight and checks the pinned chain, inputs and syntax under the editor's
locks. Other filesystem writers are not bound by these locks.

## Lower-level local repair loop

For a disposable demo run `node trials.mjs` from this directory after the
private dependency install. `minutes`, `tickets` and `score` can also be
selected individually, e.g. `node trials.mjs score`. These use generated
toy projects, not your repository. The first two need the Node test profile
described below. No website, service credentials or model calls are needed.

Use the same **local** plan and exact raw reply as for replica verification.
Choose one of the first two commands; do not automatically approve code.

```sh
node repair.mjs prepare "$TRUSTED_PLAN" "$REPLY"
node repair.mjs prepare "$TRUSTED_PLAN" "$REPLY" --reviewed "$REVIEWED_REPLY_SHA256"
```

`prepare` runs verification itself, never accepts a submitted failure report,
and does not repeat a test after it fails. The receipt determines `action`:

- `DONE`: reviewed tests passed; `REVIEW`: staged only. No automatic commit.
- `REPACK`: recheck stale sources, pins or native bundle chain.
- `CHECK_REPLY`, `CHECK_LOCAL`: fix format, environment or policy locally.
- `REPAIR_SYNTAX`, `REPAIR_TEST`: a new repair sidecar is available.
- `NARROW_SCOPE`: the useful candidate set exceeds the bounded profile.
  Split the original change; no cut-off source or partial authorization.

The CLI returns a local `ticket_id` and `xml_sha256` on a repair request.
Find `repair-<ticket_id>.xml` and `repair-<ticket_id>.json` in the private
source **data** directory. Keep the ticket JSON, plan and pins local.
Inspect the XML before sharing it; it includes short excerpts of already
visible original code. It never includes private test source, logs, previous
replacement bodies or workspace paths as metadata. For a useful assertion
hint, an individual `tests` entry may include `public_hint`, a single line
of at most 256 characters **explicitly intended for sharing**. It is never
derived from console output. Omit it if in doubt.

Append only the XML to the same conversation containing the original task
and raw reply. Its final task includes the prompt. This is an **advisory
repair delta**, not a native `append_delta`: it neither mutates the main
bundle chain nor expands grants. Use `flow.mjs` instead to also publish a
verified native repair Delta. Native file deltas require repacking for this
adapter. Nothing depends on a server-side prompt cache hit.

Syntax positions are mapped through line shifts to the nearest previous
edit(s) in the affected file. A deletion contributes a seam. The nearest
edit is a candidate, not guaranteed to be the cause. Test failure positions
are declarations in a test, never coordinates in source. For such failures
the candidates are the previous edits, up to 12. No adjacent slice grants
are joined. The final XML is limited to an estimated 3500 tokens.

The correction consists of one or more whole replacement bodies using
zero-based file and hunk indexes **from the first reply**, not line numbers:

```text
@@REPAIR <ticket_id>
@@FIX 0:1
corrected code
@@END
@@DONE
```

Pass just this text, without Markdown fences, to `merge`. Use the ticket ID
from the trusted local receipt, never one selected by an incoming fix.

```sh
node repair.mjs merge "$TRUSTED_PLAN" "$REPLY" "$LOCAL_TICKET_ID" "$FIX"
```

Unlisted slots, repeats, empty bodies, unchanged replacements, new paths,
new anchors and trailing text are rejected. Escape a literal leading `@@`
as `@@@@`. A previous deletion may become a replacement at the same range.
Other hunks stay intact. The full proposal is re-parsed, compared with the
intended edits, double-preflighted and staged in a new disposable replica.
Only success publishes `proposal-<reply_sha256>.txt` in private data.
Check the **whole proposal** before approving it for a new verification.
The previous approval never transfers. The original source stays unchanged.

Artifacts are immutable and persist for review; remove obsolete ones from
private data when no longer needed. CLI exit codes: 0 passed, 2 staged only,
3 repair sidecar ready, 1 other. Node API in `repair.mjs`:
`prepareRepair(plan, replyBuffer, approvedReplySha256?)` and
`mergeRepair(plan, replyBuffer, trustedTicketId, fixBuffer)`. They publish
the same artifacts and return the same structured results.

## Disposable replica verification

Use a trusted local plan, not a model response, as the first argument.
The paths of `source` are absolute; tests and support are relative to that
workspace. Replace the illustrative values below with the original local pack
binding and the SHA-256 of the reviewed bytes of each additional file.

```json
{
  "source": {
    "workspace": "/private/project",
    "data": "/private/project-data",
    "id": "bnd_20261221163552_1db694",
    "pin": "<original bundle_xml_sha256>"
  },
  "tests": [{"path":"test/value.test.mjs","sha256":"<local test sha256>"}],
  "support": [{"path":"lib/helper.mjs","sha256":"<local support sha256>"}],
  "timeoutMs": 10000
}
```

```sh
# Patch a disposable copy only. STAGED_ONLY exits 2, not 0.
node verify.mjs "$TRUSTED_PLAN" "$REPLY"

# Only after reviewing all code, including the exact reply bytes:
node verify.mjs "$TRUSTED_PLAN" "$REPLY" --reviewed "$REVIEWED_REPLY_SHA256"
```

```js
import {verifyReplica} from './verify.mjs';
const receipt = await verifyReplica(localPlan, replyBuffer, reviewedReplySha256);
```

Omit the third parameter for a stage-only check. A reviewed digest is the
lowercase SHA-256 of the exact reply Buffer (including BOM and line endings),
not the XML pin. It cannot be supplied via the plan. Never automatically
approve a fresh reply by hashing it on arrival. A digest binds bytes, it is
not proof of review. Review the tests, support files, all target files
(including hidden lines), binding and plan together before allowing execution.

1. Verify the original main XML and all editable grants, even unedited ones.
   Only those whole files plus pinned `tests` and `support` are copied.
   No skeletons, directory walks, dependency installation or source links.
   Keep these inputs disjoint; tests and support cannot be editable targets.
2. Pack the replica independently. Require identical grants and both
   preflights. Apply only to the replica and require `ok` syntax coverage
   for every edited path. No model-provided flags or commands are accepted.
3. Only with explicit approval, run each listed `.test.mjs` in order in a
   fresh permission-limited Node process. The profile supports self-contained
   `node:test` files and read-only fixtures. No shell, npm, external packages,
   filesystem write grant, child or network grant. The worker environment
   sets `HOME` and `TMPDIR` to the replica and only forwards `SystemRoot`
   on Windows when present.
   There is no unrestricted fallback when runtime protections are missing.
4. Recheck the source binding and hashes before returning the receipt. The
   replica, its data and snapshots are removed on normal completion or error.
   This is not an atomic snapshot; keep roots and bindings stable. If the
   parent is forcibly stopped, abandoned private temp directories may remain.

The test profile was exercised on Android arm64 with Node 26.15.0. Node 22+
for the original adapter does not imply support for test execution. Use a
private temporary directory outside source and data. The two original roots
must be disjoint. Maximum: 128 files, 2 MiB per UTF-8 file and reply, 16 MiB
of copied text in total, 8 test files, 100-60000 ms total test time, 64 KiB
combined output per worker, 1 KiB report. Hidden paths, `node_modules`,
links, blocked credential filenames and detected secret material are rejected.
This is defense in depth, **not a sandbox for untrusted code**, proof that
secrets are absent, or independent attestation of test results. Reviewed
JavaScript shares a process with the test reporter. Use a separate OS-level
isolation boundary to run untrusted code. Use a patched runtime and do not
share an OS account with privileged services.

The CLI emits one JSON receipt. Exit 0 is reserved for `PASS`, 2 is
`STAGED_ONLY` (already discarded, tests not run), 1 covers all other outcomes.
`TEST_FAILED`, `TEST_INCOMPLETE` (empty, skipped, TODO), `TEST_TIMEOUT`,
`TEST_OUTPUT_LIMIT`, `TEST_CRASH` and `TEST_UNAVAILABLE` never count as passes.
Tests stop on the first non-passing file. Its `test_index` is zero-based;
`prior_passed` counts previous files' passing cases. A failure's `line` and
`column`, when known, locate the test declaration, not the faulty source.
`SYNTAX_ERROR` coordinates refer to proposed source and `SYNTAX_UNVERIFIED`
denotes missing coverage. `reply_line` is a parser location. `file_index`
on copy conflicts counts XML editable files, then tests, then support, from
zero. `SOURCE_CHANGED` invalidates any preliminary success. No logs, source,
test names, stack traces or local paths are included.

## Lower-level replica check (Node API only)

```js
import {preflightReplica} from './raw.mjs';

// Bindings and pins come from trusted local pack results, not the reply.
const source = {workspace: sourceRoot, data: sourceData, id: sourceId, pin: sourcePin};
const replica = {workspace: copyRoot, data: copyData, id: copyId, pin: copyPin};
const request = await preflightReplica(source, replica, replyBuffer);
```

Prepare both trees locally, pack each independently and keep both bindings
stable for the entire call. The two IDs must differ. All four directories
must exist and be pairwise disjoint after resolving links. Neither canonical
data directory may contain the unresolved literal `${PLUGIN_DATA}`.

Pass a Buffer containing the original reply with the source ID. The adapter
snapshots it, preflights the source, then changes only the initial `@@BEGIN`
ID in a private copy before preflighting the replica. The returned replica
request has `dry_run: true`. Both requests must match exactly except for the
top-level `workspace_root` and `bundle_id`, including full-file baseline
hashes for all edited paths. A mismatch rejects the call.

This check does not create a replica, commit edits or run project commands.
It is not a sandbox, a write authorization or a comparison of unedited files
and runtime environments. The two checks are sequential, not an atomic
snapshot across both trees. Repack after changes.

## Reply format and original raw CLI

The input is the plain code block content (no Markdown fences), UTF-8 up to
2 MiB. Raw preflight requires regular, single-link inputs. Edited sources
are limited to 2 MiB each; bundle metadata and each XML to 4 MiB each.
Keep private directories stable during verification. The following
placeholders are illustrative, not executable anchors:

```text
@@BEGIN <bundle_id>
@@FILE <exact path in XML>
@@AFTER <line:hh>
inserted lines only
@@END
@@REPLACE <line:hh>
new content for a single original line
@@END
@@REPLACE <start_line:hh> <end_line:hh>
literal replacement for an inclusive range
@@END
@@BLOCK <first_line:hh>
complete replacement declaration
@@END
@@DELETE <start_line:hh> <end_line:hh>
@@DONE
```

Prefer `@@AFTER` for pure insertions; do not echo the anchor line. The
anchor and its successor are reserved against other edits. Use one anchor
for one changed line. Keep independent ranges disjoint. A delete has no
body. Escape a literal `@@` prefix as `@@@@` after any leading spaces
or tabs, in both initial and repair bodies. Indentation is preserved.
A blank line is not a deletion.

The CLI prints only a dry-run JSON request on success; failures return a
nonzero exit status. It never commits. Inspect the diff and submit the
same edits only through a trusted local process. Do not pipe untrusted
JSON into a writer. Repack if the workspace changed.

When the engine returns a rejected result, the adapter emits one line, e.g.
`Rejected: SYNTAX_ERROR entry=1 line=2 column=13`. Entry and hunk numbers
start at zero and follow reply order. Line and column start at one in the
proposed source. `UNCHANGED` means a requested target would not change in
an otherwise successful dry run. A whole-batch no-op reports `NO_OP`.
Unrecognized results report `UNKNOWN`. Earlier validation exceptions are
unchanged; the one-line receipt rule does not apply to them.

Missing positions mean unknown, not zero. For direct MCP clients,
`failed_hunks[].hunk_index` is optional on file or entry failures, and
`PARSER_ERROR` has no synthetic line or column. A valid index of 0 or
source coordinate of 1 is still meaningful. A passing dry run is not
proof of parser availability, test success, or functional correctness.

The engine's `applyPatchBatch` and MCP `apply_patch_batch` results include
`syntax_checks`, an ordered list of `{path, status}` for files reaching
the syntax stage. This is **not** an extra parameter in the CLI request.
Unchanged text counts, but deletes and early refusals have no row. A row
does not mean the file was committed. `ok` means no new syntax errors
detected relative to the baseline, not necessarily a clean file.
`syntax_error` reports a failed syntax comparison. `unsupported_language`,
`parser_unavailable`, `parse_error` and `skipped` are not successful checks.
Only `parse_error` among those four becomes a syntax failure under
`strict_syntax_check`. Existing errors and exception handling are unchanged.

Only verified, pinned main bundles without file deltas and with unredacted
Hashline targets are supported. The adapter rejects skeletons, unknown
paths, overlapping grants, hidden anchors and spans crossing slice gaps.
An after-insertion needs a visible successor in the same segment or real
EOF. A single UTF-8 BOM is preserved, including when editing line one.
Repeated BOMs, mixed line endings and tail deletions that would
strip a hidden line ending are refused for slices. There is no create,
whole-file delete, search/replace, guessed anchor or fuzzy fallback.

These are **write-range** checks, not a sandbox or a semantic guarantee.
Visible code can still change behavior elsewhere. Direct MCP calls
without this kind of bound main target (including unbound and legacy
calls), other tools and local filesystem access are outside this policy.

## Offline usage and cost report

The host must supply its actual request prefix and/or counters. There is
no automatic collection, model call, cache warming, network access or
built-in price list. Compute SHA-256 on a stable prefix boundary of the
actual ordered request bytes (including instructions and tools), not the
bundle fingerprint. Keep request bytes private. A changed boundary is also
a different hash. Use the `prefixFingerprint(Buffer)` API or pipe bytes
to `node usage.mjs prefix`. Analyze one JSON object per line on stdin:

```sh
node usage.mjs < "$PRIVATE_USAGE_NDJSON"
```

Illustrative records, not prices or measurements:

```json
{"task":"t1","model":"m","round":1,"outcome":"retry","generated":true,"tests_passed":false,"test_runs":1,"usage":{"input":100,"cached_input":60,"output":15,"thinking":5},"usd_per_million":{"input":2,"cached_input":1,"output":3,"thinking":4}}
{"task":"t1","model":"m","round":2,"outcome":"pass","test_runs":1,"reported_usd":0.001,"usageMetadata":{"promptTokenCount":110,"cachedContentTokenCount":0,"candidatesTokenCount":12,"thoughtsTokenCount":4}}
```

Use opaque task and model IDs, ordered rounds starting at 1 and optional
`prefix_sha256`. `pass`/`fail` close a task, `retry` leaves it open and
`pending` is undecided. Record the first generation result, first test result
and overall first outcome separately. Final success excludes unfinished tasks;
all ratios include denominators and unknown counts. No duplicate rounds.
`input` includes cached input; `output` **excludes** thinking. Normalize
inclusive provider counters before import. Omitted values stay unknown,
including cached input and thinking. `hit` means a positive reported count;
`zero` is not proof of eviction. A drop compares successive same-model
counts, not causes. Estimates require all counters and four supplied USD
rates per million. Host-reported USD is separate. `subtotal` covers known
rows only, `total` requires complete data. No prompt or task text is emitted.
