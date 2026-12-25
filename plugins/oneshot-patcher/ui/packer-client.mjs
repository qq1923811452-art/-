import {
  App,
  applyDocumentTheme,
  applyHostStyleVariables,
} from '@modelcontextprotocol/ext-apps';

const app = new App({ name: 'OneShot Packer', version: '1.2.0' }, {});

function newEvidence() {
  return { auto: false, task: '', symbol: '', symbolPath: '',
    navigation: false, tests: false, contracts: false, expanded: false, json: '' };
}

const state = {
  tab: 'packer',
  workspaceRoot: '',
  fixedWorkspace: false,
  activeWorkspaceRoot: '',
  activeWorkspaceKey: '',
  workspaceGen: 0,
  scanSeq: 0,
  packSeq: 0,
  rollbackSeq: 0,
  rollbackOpSeq: 0,
  activeRollbackId: 0,
  historySeq: 0,
  appliedHistorySeq: 0,
  pendingHostInput: null, // { workspaceGen, scanSeq, historySeq, workspaceKey, query }
  query: '',
  includeGlob: '',
  autoDeps: true,
  evidence: newEvidence(),
  searchNote: '',
  format: 'auto',
  tokenBudget: 35000,
  softWarn: 50000,
  hardCap: 85000,
  candidates: [],
  tier1: new Set(),
  tier2: new Set(),
  selectedMeta: new Map(), // path -> { est_tokens, language } preserved across re-scans of the SAME workspace
  lastBundle: null,
  recentBundles: [],
  recentBatches: [],
  pendingForceRollback: null, // { batchId, conflicts, workspaceGen, rollbackSeq, workspaceRoot }
  statusText: 'Ready',
  busy: false,
  scanBusy: false,
  packBusy: false,
  rollbackBusy: false,
  taskPrompt: '',
  capabilities: {},
};

const els = {
  root: document.getElementById('app'),
};

function syncBusy() {
  state.busy = state.scanBusy || state.packBusy || state.rollbackBusy;
}

function esc(str) {
  return String(str ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

function nonBlankRoot(ws) {
  const raw = ws === undefined || ws === null ? '' : String(ws);
  return raw.trim().length > 0 ? raw : '';
}

function normalizeWsKey(ws) {
  const raw = nonBlankRoot(ws);
  if (!raw) return '';
  if (/^\/+$/ .test(raw)) return '/';
  if (/^[A-Za-z]:\/+$/ .test(raw)) return `${raw.slice(0, 2)}/`;
  const stripped = raw.replace(/\/+$/, '');
  if (stripped.trim().length === 0) {
    return `${stripped}/`;
  }
  return stripped;
}

function getRequestWorkspaceRoot() {
  return nonBlankRoot(state.activeWorkspaceRoot) || nonBlankRoot(state.workspaceRoot);
}

/**
 * Splits comma-separated include globs ONLY outside `{...}` braces and `[...]` char classes
 * so `**\/*.{js,ts},src/**` stays `["**\/*.{js,ts}", "src/**"]` (H11).
 */
function splitGlobList(raw) {
  const text = String(raw || '');
  const out = [];
  let cur = '';
  let braceDepth = 0;
  let inBracket = false;
  for (let i = 0; i < text.length; i++) {
    const ch = text[i];
    if (ch === '\\' && i + 1 < text.length) {
      cur += ch + text[++i];
      continue;
    }
    if (inBracket) {
      if (ch === ']') inBracket = false;
      cur += ch;
      continue;
    }
    if (ch === '[') {
      inBracket = true;
      cur += ch;
      continue;
    }
    if (ch === '{') {
      braceDepth++;
      cur += ch;
      continue;
    }
    if (ch === '}' && braceDepth > 0) {
      braceDepth--;
      cur += ch;
      continue;
    }
    if (ch === ',' && braceDepth === 0) {
      const trimmed = cur.trim();
      if (trimmed) out.push(trimmed);
      cur = '';
      continue;
    }
    cur += ch;
  }
  const tail = cur.trim();
  if (tail) out.push(tail);
  return out;
}

/**
 * Resets all workspace-scoped UI state (selections, scan results, bundle, history, taskPrompt,
 * pending rollback confirmation) and invalidates any in-flight scan/pack/rollback/history/host calls
 * so late successes or failures from a previous workspace can never clobber the active one (H03–H06).
 */
function resetForWorkspaceSwitch(nextWorkspaceRoot, { invalidateHost = true, force = false } = {}) {
  const nextRaw = nonBlankRoot(nextWorkspaceRoot);
  const nextKey = normalizeWsKey(nextRaw);
  const prevKey = state.activeWorkspaceKey;
  if (!force && prevKey && nextKey && prevKey === nextKey) {
    return false;
  }
  if (!force && !prevKey && !nextKey) {
    return false;
  }
  state.workspaceGen++;
  state.scanSeq++;
  state.packSeq++;
  state.rollbackSeq++;
  state.historySeq++;
  state.appliedHistorySeq = 0;
  if (invalidateHost) {
    state.pendingHostInput = null;
  }
  state.activeRollbackId = 0;
  state.scanBusy = false;
  state.packBusy = false;
  state.rollbackBusy = false;
  syncBusy();
  state.activeWorkspaceRoot = nextRaw;
  state.activeWorkspaceKey = nextKey;
  state.candidates = [];
  state.tier1.clear();
  state.tier2.clear();
  state.evidence = newEvidence();
  state.searchNote = '';
  state.selectedMeta.clear();
  state.lastBundle = null;
  state.recentBundles = [];
  state.recentBatches = [];
  state.pendingForceRollback = null;
  state.taskPrompt = '';
  return true;
}

function indexCandidatesMeta(list) {
  for (const c of list || []) {
    if (c?.path) {
      state.selectedMeta.set(c.path, {
        est_tokens: c.est_tokens || 0,
        language: c.language || 'text',
      });
    }
  }
}

function estimateSelectedTokens() {
  let t1 = 0;
  let t2 = 0;
  for (const p of state.tier1) {
    t1 += state.selectedMeta.get(p)?.est_tokens || 0;
  }
  for (const p of state.tier2) {
    t2 += Math.ceil((state.selectedMeta.get(p)?.est_tokens || 0) * 0.35);
  }
  const baseOverhead = state.tier1.size + state.tier2.size > 0 ? 1200 : 0;
  return { t1, t2, total: t1 + t2 + baseOverhead };
}

function getStructured(result) {
  if (result?.structuredContent) return result.structuredContent;
  const text = result?.content?.[0]?.text;
  if (text) {
    try {
      return JSON.parse(text);
    } catch {}
  }
  return null;
}

function searchNotice(stats) {
  if (!stats) return '';
  const notes = [];
  if (stats.low_confidence) notes.push('Low confidence');
  if (stats.truncated || stats.list_truncated || stats.search_truncated || stats.result_truncated) notes.push('Truncated');
  return notes.length ? `${notes.join(' / ')} - refine the query or check likely paths.` : '';
}

function toolError(res, data, fallback) {
  const reason = data?.error || (res?.isError && res.content?.[0]?.text);
  return reason ? String(reason).slice(0,320).replace(/\p{Cc}+/gu,' ') : fallback;
}

async function scanWorkspace() {
  // I07: A manual scan supersedes any still-pending initial host tool result even in the same workspace
  state.pendingHostInput = null;
  const requestedRoot = nonBlankRoot(state.workspaceRoot);
  const requestedKey = normalizeWsKey(requestedRoot);
  if (
    state.activeWorkspaceKey &&
    requestedKey &&
    requestedKey !== state.activeWorkspaceKey
  ) {
    resetForWorkspaceSwitch(requestedRoot);
  }

  let reqSeq = ++state.scanSeq;
  state.scanBusy = true;
  state.searchNote = '';
  syncBusy();
  state.statusText = 'Scanning workspace...';
  render();
  try {
    const include = splitGlobList(state.includeGlob);
    const res = await app.callServerTool({
      name: 'app_scan_workspace',
      arguments: {
        workspace_root: requestedRoot || undefined,
        query: state.query || undefined,
        include: include.length ? include : undefined,
        max_discover: 200,
      },
    });
    // Ignore stale response if a newer scan or workspace switch occurred while in flight
    if (reqSeq !== state.scanSeq) return;

    const data = getStructured(res);
    if (res?.isError || data?.error || !Array.isArray(data?.candidates)) {
      state.statusText = `Scan error: ${toolError(res, data, 'Invalid scan response.')}`;
    } else {
      const resolvedRoot = nonBlankRoot(data.workspace_root) || requestedRoot || nonBlankRoot(state.workspaceRoot);
      const resolvedKey = normalizeWsKey(resolvedRoot);
      if (
        state.activeWorkspaceKey &&
        resolvedKey &&
        resolvedKey !== state.activeWorkspaceKey
      ) {
        // Invalidate old packs and pointer requests, not just the visible chips.
        resetForWorkspaceSwitch(resolvedRoot);
        reqSeq = state.scanSeq;
      }
      state.workspaceRoot = resolvedRoot;
      if (data.workspace_policy === 'fixed') state.fixedWorkspace = true;
      state.activeWorkspaceRoot = resolvedRoot;
      state.activeWorkspaceKey = resolvedKey;
      state.candidates = data.candidates;
      indexCandidatesMeta(state.candidates);
      state.searchNote = searchNotice(data.search_stats);
      state.statusText = `Found ${state.candidates.length} files via ${data.search_engine || 'scanner'}`;
    }
  } catch (err) {
    // Ignore stale errors from superseded scans or old workspaces
    if (reqSeq !== state.scanSeq) return;
    state.statusText = `Scan error: ${err?.message || err}`;
  } finally {
    if (reqSeq === state.scanSeq) {
      state.scanBusy = false;
      syncBusy();
      render();
    }
  }
}

function buildArguments() {
  const {auto, task, symbol, symbolPath, navigation, tests, contracts, json} = state.evidence;
  const out = {
    workspace_root: nonBlankRoot(state.workspaceRoot) || undefined,
    targets: [...state.tier1],
    skeletons: [...state.tier2],
    token_budget: state.tokenBudget,
    format: state.format,
  };
  if (auto) {
    out.strategy = 'auto';
    if (task.trim()) {
      if (task.length > 240 || /[\p{Cc}\p{Cs}\u2028\u2029]/u.test(task)) throw new Error('Use a short, single-line goal.');
      out.task = task.trim();
    }
    if (symbol.trim()) {
      if (out.targets.length !== 1 || out.targets[0] !== symbolPath || !/^[A-Za-z_$][\w$]{0,79}$/.test(symbol.trim())) {
        throw new Error('Clear or re-enter the symbol for one selected T1 path.');
      }
      out.targets[0] += ':' + symbol.trim();
    }
  } else out.auto_deps = state.autoDeps;
  if (navigation) out.include_navigation = true;
  if (tests) out.include_test_contracts = true;
  if (contracts) out.include_contracts = true;
  if (!json.trim()) return out;
  let input;
  try { input = JSON.parse(json); }
  catch { throw new Error('Invalid JSON in advanced options.'); }
  const record = v => v !== null && typeof v === 'object' && !Array.isArray(v);
  if (!record(input) || Object.keys(input).some(k =>
      !['slices','reference_slices','test_hint','mentioned_refs'].includes(k))) {
    throw new Error('Use only the four listed advanced options.');
  }
  const canonical = rel => rel !== 'constructor' && rel !== 'prototype' && !/[:\\\p{Cc}\p{Cs}]/u.test(rel) &&
    rel.split('/').every(p => p && !['.','..','__proto__'].includes(p));
  const referencePath = rel => canonical(rel) && rel.length <= 512 && !/[*?"<>|]/.test(rel) &&
    rel.split('/').every(p => !p.startsWith('.') && !/[. ]$/.test(p));
  function readRanges(key) {
    const map = input[key], readOnly = key === 'reference_slices';
    if (!record(map) || !Object.keys(map).length) throw new Error(`${key} needs a path to ranges map.`);
    const clean = {};
    let total = 0;
    if (readOnly && Object.keys(map).length > 32) throw new Error('Use at most 32 reference files.');
    for (const [rel,ranges] of Object.entries(map)) {
      if (!(readOnly ? referencePath(rel) : canonical(rel))) {
        throw new Error(`Use canonical relative paths in ${key}.`);
      }
      if (!readOnly && !state.tier1.has(rel)) throw new Error('Select each slices path in Tier 1.');
      if (readOnly && (state.tier1.has(rel) || state.tier2.has(rel))) {
        throw new Error('Reference paths must be outside your T1/T2 selection.');
      }
      if (!Array.isArray(ranges) || !ranges.length || !ranges.every(pair => Array.isArray(pair) &&
          pair.length === 2 && pair.every(Number.isSafeInteger) && pair[0] > 0 && pair[0] <= pair[1])) {
        throw new Error(`${key} needs nonempty lists of [start,end] line pairs.`);
      }
      total += ranges.length;
      if (readOnly && total > 128) throw new Error('Use at most 128 reference ranges in total.');
      clean[rel] = ranges.map(([start,end]) => [start,end]);
    }
    return clean;
  }
  if (input.slices !== undefined) {
    if (auto && symbol.trim()) throw new Error('Choose a symbol or line slices, not both.');
    out.slices = readRanges('slices');
  }
  if (input.reference_slices !== undefined) out.reference_slices = readRanges('reference_slices');
  const {test_hint: hint, mentioned_refs: refs} = input;
  if (hint !== undefined) {
    if (!(tests || auto) || typeof hint !== 'string' || !hint.trim() || hint.length > 160 || /[\p{Cc}\p{Cs}\u2028\u2029]/u.test(hint)) {
      throw new Error('test_hint needs Tests and a short nonblank literal.');
    }
    out.test_hint = hint;
  }
  if (refs !== undefined) {
    if (!(contracts || auto) || !Array.isArray(refs) || !refs.length || refs.length > 8 || new Set(refs).size !== refs.length ||
        !refs.every(s => typeof s === 'string' && s.length <= 641 && /^[^:]+:[A-Za-z_$][\w$]{0,127}$/u.test(s) &&
          referencePath(s.split(':')[0]))) {
      throw new Error('mentioned_refs needs Contracts and 1-8 path:name strings.');
    }
    out.mentioned_refs = refs.slice();
  }
  return out;
}

async function buildBundle() {
  if (state.tier1.size === 0) {
    state.statusText = 'Select at least one Tier 1 editable target file first.';
    render();
    return;
  }
  // A local input error must not supersede an in-flight verified attachment.
  let args;
  try { args = buildArguments(); }
  catch (err) {
    state.statusText = `Pack error: ${err.message}`;
    render();
    return;
  }
  const reqGen = state.workspaceGen;
  const reqPackSeq = ++state.packSeq;
  state.packBusy = true;
  syncBusy();
  state.statusText = 'Packing tiered XML bundle...';
  render();
  try {
    const res = await app.callServerTool({name:'app_build_bundle', arguments:args});
    if (reqGen !== state.workspaceGen || reqPackSeq !== state.packSeq) return;

    const data = getStructured(res);
    if (res?.isError || data?.error || !data?.bundle_id) {
      state.statusText = `Pack error: ${toolError(res, data, 'Request rejected. Check selections and options.')}`;
    } else {
      state.lastBundle = data;
      state.statusText = `Packed ${data.bundle_id} (~${data.token_count} tok, ${data.edit_format})`;
      await refreshHistory();
      if (reqGen !== state.workspaceGen || reqPackSeq !== state.packSeq) return;
    }
  } catch (err) {
    if (reqGen !== state.workspaceGen || reqPackSeq !== state.packSeq) return;
    state.statusText = `Pack error: ${err?.message || err}`;
  } finally {
    if (reqGen === state.workspaceGen && reqPackSeq === state.packSeq) {
      state.packBusy = false;
      syncBusy();
      render();
    }
  }
}

async function refreshHistory() {
  const ws = getRequestWorkspaceRoot();
  // I05 / L08: Do not fetch global history or advance historySeq when workspace is empty or pending default root
  if (!ws) {
    state.recentBundles = [];
    state.recentBatches = [];
    state.pendingForceRollback = null;
    if (!state.pendingHostInput) {
      state.statusText = 'Enter a workspace path and click Scan to view history.';
    }
    return;
  }
  const reqGen = state.workspaceGen;
  const reqHistSeq = ++state.historySeq;
  try {
    const res = await app.callServerTool({
      name: 'app_list_history',
      arguments: { workspace_root: ws },
    });
    if (reqGen !== state.workspaceGen || reqHistSeq !== state.historySeq || reqHistSeq < state.appliedHistorySeq) return;
    const data = getStructured(res);
    if (data && !data.error) {
      state.recentBundles = data.recent_bundles || [];
      state.recentBatches = data.recent_batches || [];
      state.appliedHistorySeq = reqHistSeq;
    }
  } catch {}
}

async function rollbackBatch(batchId, force = false, expectedConfirmation = null) {
  if (expectedConfirmation) {
    // H03: Disallow reusing any stale/cancelled/cross-workspace Force Rollback button handler
    if (
      state.pendingForceRollback !== expectedConfirmation ||
      expectedConfirmation.workspaceGen !== state.workspaceGen ||
      expectedConfirmation.rollbackSeq !== state.rollbackSeq
    ) {
      return;
    }
  }

  const reqRoot = getRequestWorkspaceRoot();
  // I05: Refuse unscoped rollback when no active workspace is set
  if (!reqRoot) {
    state.pendingForceRollback = null;
    state.statusText = 'Enter a workspace path and click Scan before rolling back.';
    render();
    return;
  }

  const reqGen = state.workspaceGen;
  const reqRbSeq = ++state.rollbackSeq;
  const reqOpId = ++state.rollbackOpSeq;

  state.activeRollbackId = reqOpId;
  state.rollbackBusy = true;
  syncBusy();
  state.pendingForceRollback = null;
  state.statusText = `${force ? 'Force rolling' : 'Rolling'} back ${batchId}...`;
  render();
  try {
    const res = await app.callServerTool({
      name: 'app_rollback_batch',
      arguments: {
        batch_id: batchId,
        workspace_root: reqRoot || undefined,
        force,
      },
    });
    // H03: Ignore late rollback responses (including MODIFIED_SINCE_BATCH) after workspace switch or newer rollback
    if (reqGen !== state.workspaceGen || reqRbSeq !== state.rollbackSeq) return;

    const data = getStructured(res);
    if (data?.error) {
      state.statusText = `Rollback error: ${data.error}`;
    } else if (data?.status === 'MODIFIED_SINCE_BATCH' && data?.interrupted) {
      state.statusText = 'Interrupted transaction: inspect manually. No force recovery.';
    } else if (data?.status === 'MODIFIED_SINCE_BATCH') {
      state.pendingForceRollback = {
        batchId,
        conflicts: data.conflicts || [],
        workspaceGen: reqGen,
        rollbackSeq: reqRbSeq,
        workspaceRoot: reqRoot,
      };
      state.statusText = `Safety stop: ${(data.conflicts || []).length} file(s) edited since ${batchId}. Click Force Rollback to overwrite.`;
    } else {
      state.statusText = data
        ? `Restored ${(data.restored_files || []).length} file(s) from ${batchId}`
        : `Rollback finished for ${batchId}`;
      await refreshHistory();
      if (reqGen !== state.workspaceGen || reqRbSeq !== state.rollbackSeq) return;
    }
  } catch (err) {
    if (reqGen !== state.workspaceGen || reqRbSeq !== state.rollbackSeq) return;
    state.statusText = `Rollback error: ${err?.message || err}`;
  } finally {
    if (state.activeRollbackId === reqOpId) {
      state.activeRollbackId = 0;
      state.rollbackBusy = false;
      syncBusy();
      render();
    }
  }
}

// A late resume must not publish an old workspace or win over a newer click.
let pointerSeq = 0;
let publishing = Promise.resolve();
async function publishPointer(bundle, send) {
  if (!bundle || !nonBlankRoot(state.workspaceRoot) || state.packBusy) return;
  const seq = ++pointerSeq;
  const {workspaceGen, workspaceRoot, packSeq, taskPrompt} = state;
  const id = bundle.bundle_id;
  const current = () => seq === pointerSeq && workspaceGen === state.workspaceGen &&
    workspaceRoot === state.workspaceRoot && packSeq === state.packSeq && (!send || taskPrompt === state.taskPrompt);
  try {
    const result = await app.callServerTool({name:'pack_context', arguments:{
      mode:'resume', bundle_id:id, workspace_root:workspaceRoot,
    }});
    if (!current()) return;
    const chain = getStructured(result);
    if (result?.isError || chain?.mode !== 'resume' || chain.bundle_id !== id ||
        chain.integrity_status !== 'verified' || !chain.bundle?.path || !Array.isArray(chain.deltas)) {
      throw new Error('Cannot verify bundle chain. Repack before sharing.');
    }
    const {bundle_id, bundle:main, deltas, total_token_count, context_fingerprint} = chain;
    const pointer = JSON.stringify({bundle_id, bundle_path:main.path, bundle:main, deltas,
      total_token_count, context_fingerprint});
    const text = `Resume and check this pointer before editing. Read main then deltas in order; ` +
      `use each file format in edits[].format, not the root default.\n${pointer}`;
    const publish = async () => {
      if (!current()) return;
      if (send) {
        const goal = taskPrompt.trim() || 'Implement the requested changes using this bundle.';
        await app.sendMessage({role:'user', content:[{type:'text', text:`/oneshot-patch ${goal}\n\n${text}`}]});
      } else {
        await app.updateModelContext({content:[{type:'text', text, _meta:{
          'com.google.antigravity/ui':{label:`OneShot ${id} (${total_token_count} tok)`},
        }}]});
      }
    };
    const job = publishing.then(publish);
    publishing = job.catch(() => {});
    await job;
    if (!current()) return;
    state.statusText = `${send ? 'Sent' : 'Attached'} ${id} + ${deltas.length} delta(s).`;
  } catch (err) {
    if (!current()) return;
    state.statusText = `Resume failed: ${err?.message || err}`;
  }
  render();
}

const attachPointerContext = bundle => publishPointer(bundle, false);
const sendOneShotPrompt = bundle => publishPointer(bundle, true);

function toggleTier(filePath, targetTier) {
  if (targetTier === 1) {
    if (state.tier1.has(filePath)) state.tier1.delete(filePath);
    else {
      state.tier2.delete(filePath);
      state.tier1.add(filePath);
    }
  } else {
    if (state.tier2.has(filePath)) state.tier2.delete(filePath);
    else {
      state.tier1.delete(filePath);
      state.tier2.add(filePath);
    }
  }
  render();
}

function removeSelected(filePath) {
  state.tier1.delete(filePath);
  state.tier2.delete(filePath);
  render();
}

function advisoryLine(info) {
  if (!Number.isSafeInteger(info?.estimated_tokens) || info.estimated_tokens < 0 ||
      !Number.isSafeInteger(info.hashline_rows) || info.hashline_rows < 0 ||
      typeof info.over_budget !== 'boolean' || typeof info.over_soft_limit !== 'boolean') return '';
  const flags = [];
  if (info.over_budget) flags.push('Over budget');
  if (info.over_soft_limit) flags.push('Over soft limit');
  return `<span${flags.length ? ' class="warnings-box"' : ''}>Advisory ~${info.estimated_tokens.toLocaleString()} tok` +
    ` (${info.hashline_rows.toLocaleString()} Hashline rows)${flags.length ? ' - ' + flags.join(' / ') : ''}</span>`;
}

function selectionLine(bundle) {
  const plan = bundle?.selection_plan;
  if (!plan) return '';
  const parts = [`Auto: ${plan.profile}`, `${plan.sliced_targets} sliced`, `${plan.auto_skeletons} neighbors`];
  if (plan.include_test_contracts) parts.push(`${bundle.test_contract_stats?.cases ?? 0} test cases`);
  if (plan.include_contracts) parts.push(`${bundle.contract_stats?.files ?? 0} contract files`);
  return `<span>${esc(parts.join(' / '))}</span>`;
}

function targetLines(stats) {
  if (!Array.isArray(stats) || !stats.length || !stats.every(s => typeof s?.path === 'string' &&
      typeof s.sliced === 'boolean' && Number.isSafeInteger(s.shown_lines) && s.shown_lines >= 0 &&
      Number.isSafeInteger(s.total_lines) && s.total_lines >= 0)) return '';
  const rows = stats.map(s => `<div>${esc(s.path)}: ${s.shown_lines}/${s.total_lines} lines (${s.sliced ? 'sliced' : 'whole'})</div>`).join('');
  return stats.length === 1 ? rows : `<details><summary>T1 lines by file</summary>${rows}</details>`;
}

function render() {
  const prevFileScroll = els.root.querySelector('.file-list')?.scrollTop || 0;
  const prevHistScroll = els.root.querySelector('.history-list')?.scrollTop || 0;

  const est = estimateSelectedTokens();
  const pct = Math.min(100, Math.round((est.total / state.softWarn) * 100));
  const meterClass = est.total > state.softWarn ? 'danger' : est.total > state.tokenBudget ? 'warn' : 'ok';
  const canMsg = Boolean(state.capabilities?.message);
  const canCtx = Boolean(state.capabilities?.updateModelContext);

  const selectedChips = [
    ...[...state.tier1].map((p) => ({ path: p, tier: 1 })),
    ...[...state.tier2].map((p) => ({ path: p, tier: 2 })),
  ];
  const bundleWarnings = Array.isArray(state.lastBundle?.warnings) ? state.lastBundle.warnings : [];
  const evidence = state.evidence;

  els.root.innerHTML = `
    <div class="shell" style="overflow:auto">
      <header class="topbar">
        <div class="brand">
          <span class="dot"></span>
          <strong>OneShot Packer</strong>
          <span class="pill">Local packer</span>
        </div>
        <div class="tabs">
          <button class="tab ${state.tab === 'packer' ? 'active' : ''}" data-tab="packer">Packer (${state.tier1.size}/${state.tier2.size})</button>
          <button class="tab ${state.tab === 'history' ? 'active' : ''}" data-tab="history">Bundles & Snapshots</button>
        </div>
      </header>

      ${state.tab === 'packer' ? `
      <section class="controls" style="max-height:50vh;overflow:auto;flex-shrink:0">
        <div class="row">
          <input id="inp-root" type="text" placeholder="Workspace root path..." value="${esc(state.workspaceRoot)}" ${state.fixedWorkspace ? 'readonly title="Fixed workspace"' : ''} />
          <button id="btn-scan" class="btn secondary" ${state.busy ? 'disabled' : ''}>Scan</button>
        </div>
        <div class="row">
          <input id="inp-query" type="text" placeholder="Hybrid search: keyword / symbol..." value="${esc(state.query)}" />
          <input id="inp-glob" type="text" placeholder="Glob filter (e.g. **/*.kt,src/**)" value="${esc(state.includeGlob)}" />
        </div>
        ${state.searchNote ? `<div class="warnings-box" role="status">${esc(state.searchNote)}</div>` : ''}
        <div class="row compact">
          <label class="chk"><input id="chk-auto" type="checkbox" ${evidence.auto ? 'checked' : ''} /> Auto context</label>
          ${evidence.auto ? '' : `<label class="chk"><input id="chk-autodeps" type="checkbox" ${state.autoDeps ? 'checked' : ''} /> Auto-Deps (Tier 2)</label>`}
          <select id="sel-format">
            <option value="auto" ${state.format === 'auto' ? 'selected' : ''}>Format: Auto</option>
            <option value="selective_hashline" ${state.format === 'selective_hashline' ? 'selected' : ''}>Selective Hashline</option>
            <option value="search_replace" ${state.format === 'search_replace' ? 'selected' : ''}>SEARCH/REPLACE</option>
          </select>
          <input id="inp-budget" type="number" min="5000" max="85000" step="5000" value="${state.tokenBudget}" title="Token budget" style="width:92px" />
          <button id="btn-clear" class="btn ghost">Clear</button>
        </div>
        ${evidence.auto ? `
        <div class="row">
          <input id="inp-goal" type="text" maxlength="240" placeholder="Short goal: fix bug / cross-file refactor..." aria-label="Selection hint (no secrets)" value="${esc(evidence.task)}" />
        </div>
        ${state.tier1.size === 1 || evidence.symbol ? `<div class="row">
          <input id="inp-symbol" type="text" maxlength="80" placeholder="Optional exact symbol to slice one T1 file" value="${esc(evidence.symbol)}" />
        </div>` : ''}
        <div class="file-sub" style="white-space:normal">Only your T1 selection is editable. Auto chooses read-only context; check extras to request them too.</div>` : ''}
        <div class="row compact">
          <label class="chk"><input id="chk-navigation" type="checkbox" ${evidence.navigation ? 'checked' : ''} /> Navigation</label>
          <label class="chk"><input id="chk-tests" type="checkbox" ${evidence.tests ? 'checked' : ''} /> Tests</label>
          <label class="chk"><input id="chk-contracts" type="checkbox" ${evidence.contracts ? 'checked' : ''} /> Contracts</label>
        </div>
        <details id="advanced" ${evidence.expanded ? 'open' : ''}>
          <summary>Line slices &amp; read-only evidence ${evidence.json.trim() ? '(configured)' : ''}</summary>
          <div class="file-sub" style="white-space:normal;overflow-wrap:anywhere">
            Optional JSON. 1-based inclusive slices limit selected T1 edits; other T1 files remain whole.
            reference_slices adds read-only files outside T1/T2. In manual mode test_hint needs Tests; mentioned_refs needs Contracts.
          </div>
          <textarea id="inp-evidence" rows="4" style="width:100%;font:inherit" aria-label="Pack options JSON"
            placeholder='{"slices":{"Api.kt":[[2,5]]},"reference_slices":{"notes.txt":[[1,3]]},"test_hint":"retry","mentioned_refs":["Types.kt:Receipt"]}'>${esc(evidence.json)}</textarea>
        </details>
        <div class="meter-wrap">
          <div class="meter-head">
            <span>Before packing: <strong>~${est.total.toLocaleString()}</strong> tok (T1: ${est.t1.toLocaleString()}, T2: ${est.t2.toLocaleString()})</span>
            <span>Budget ${state.tokenBudget.toLocaleString()} / Soft ${state.softWarn.toLocaleString()}</span>
          </div>
          <div class="meter"><div class="meter-bar ${meterClass}" style="width:${pct}%"></div></div>
        </div>
        ${selectedChips.length > 0 ? `
          <div class="selected-bar" title="Pinned selections kept across searches in the active workspace">
            ${selectedChips.map((item) => `
              <span class="sel-chip ${item.tier === 1 ? 'c-t1' : 'c-t2'}">
                <span>${item.tier === 1 ? 'T1' : 'T2'} ${esc(item.path.split('/').pop())}</span>
                <button class="chip-x" data-rm="${esc(item.path)}" title="Remove ${esc(item.path)}">&times;</button>
              </span>
            `).join('')}
          </div>
        ` : ''}
      </section>

      <section class="file-list">
        ${state.candidates.length === 0
          ? `<div class="empty">No files listed yet. Enter a workspace path and click <strong>Scan</strong>.</div>`
          : state.candidates.map((c) => {
              const isT1 = state.tier1.has(c.path);
              const isT2 = state.tier2.has(c.path);
              return `
                <div class="file-row ${isT1 ? 't1' : isT2 ? 't2' : ''}">
                  <div class="file-meta">
                    <div class="file-path" title="${esc(c.path)}">${esc(c.path)}</div>
                    <div class="file-sub">${esc(c.language || 'text')} · ~${(c.est_tokens || 0).toLocaleString()} tok${c.rank ? ` · PR ${(c.rank * 100).toFixed(1)}` : ''}</div>
                  </div>
                  <div class="tier-btns">
                    <button class="tbtn ${isT1 ? 'on-t1' : ''}" data-path="${esc(c.path)}" data-tier="1">T1 Edit</button>
                    <button class="tbtn ${isT2 ? 'on-t2' : ''}" data-path="${esc(c.path)}" data-tier="2">T2 Skel</button>
                  </div>
                </div>`;
            }).join('')}
      </section>

      <footer class="footer">
        ${state.lastBundle ? `
          <div class="bundle-card">
            <div class="bundle-info">
              <strong>${esc(state.lastBundle.bundle_id)}</strong>
              <span>~${esc((state.lastBundle.token_count || 0).toLocaleString())} tok · ${esc(state.lastBundle.edit_format)} · T1:${(state.lastBundle.target_files || []).length} / T2:${(state.lastBundle.skeleton_files || []).length}</span>
              ${advisoryLine(state.lastBundle.token_advisory)}
              ${selectionLine(state.lastBundle)}
              ${targetLines(state.lastBundle.target_stats)}
            </div>
            <div class="bundle-actions">
              ${canCtx ? `<button id="btn-attach" class="btn secondary">Attach Pill</button>` : ''}
              ${canMsg ? `<button id="btn-launch" class="btn primary">Run /oneshot-patch</button>` : ''}
            </div>
          </div>
          ${bundleWarnings.length > 0 ? `
            <div class="warnings-box">
              <strong>Warnings (${bundleWarnings.length}):</strong>
              ${bundleWarnings.slice(0, 4).map((w) => `<div>• ${esc(w)}</div>`).join('')}
              ${bundleWarnings.length > 4 ? `<div>• ...and ${bundleWarnings.length - 4} more</div>` : ''}
            </div>
          ` : ''}
          ${canMsg ? `<input id="inp-task" type="text" placeholder="Task goal for single-turn flagship patch..." value="${esc(state.taskPrompt)}" />` : ''}
        ` : ''}
        <div class="footer-bar">
          <span class="status" style="white-space:normal;overflow-wrap:anywhere">${esc(state.statusText)}</span>
          <button id="btn-pack" class="btn primary" ${state.busy || state.tier1.size === 0 ? 'disabled' : ''}>Build Bundle</button>
        </div>
      </footer>
      ` : `
      <section class="history-list">
        ${state.pendingForceRollback ? `
          <div class="warnings-box">
            <strong>Post-patch edits detected for ${esc(state.pendingForceRollback.batchId)}:</strong>
            ${state.pendingForceRollback.conflicts.map((c) => `<div>• ${esc(c.path)}: ${esc(c.reason)}</div>`).join('')}
            <div style="margin-top:6px;display:flex;gap:6px;">
              <button id="btn-force-rb" class="btn danger-outline">Force Rollback (Overwrite)</button>
              <button id="btn-cancel-rb" class="btn ghost">Cancel</button>
            </div>
          </div>
        ` : ''}

        <div class="status">${esc(state.statusText)}</div>
        <h4>Recent Bundles (${state.recentBundles.length})</h4>
        ${state.recentBundles.length === 0 ? '<div class="empty">No bundles built yet.</div>' : state.recentBundles.map((b) => `
          <div class="hist-row">
            <div>
              <strong>${esc(b.bundle_id)}</strong>
              <div class="file-sub">~${(b.total_token_count || b.token_count || 0).toLocaleString()} tok · ${esc(b.edit_format)} · ${(b.target_files || []).length} T1 / ${(b.skeleton_files || []).length} T2</div>
            </div>
            ${canCtx ? `<button class="btn secondary btn-reattach" data-bid="${esc(b.bundle_id)}">Attach</button>` : ''}
          </div>
        `).join('')}

        <h4>Atomic Patch Snapshots (${state.recentBatches.length})</h4>
        ${state.recentBatches.length === 0 ? '<div class="empty">No patch snapshots yet.</div>' : state.recentBatches.map((s) => `
          <div class="hist-row">
            <div>
              <strong>${esc(s.batch_id)}</strong> ${esc(s.status || '')} ${s.rolled_back ? '<span class="pill">Restored</span>' : ''}
              <div class="file-sub">${(s.files || []).length} file(s) · ${esc((s.created_at || '').slice(0, 19).replace('T', ' '))}</div>
            </div>
            ${['PREPARED','COMMITTING','ROLLING_BACK','RECOVERY_REQUIRED'].includes(s.status)
              ? '<span class="pill">Inspect locally before recovery</span>'
              : `<button class="btn danger-outline btn-rollback" data-batch="${esc(s.batch_id)}" ${state.busy || s.rolled_back ? 'disabled' : ''}>Rollback</button>`}
          </div>
        `).join('')}
      </section>
      <footer class="footer"><div class="footer-bar"><span class="status">${esc(state.statusText)}</span></div></footer>
      `}
    </div>
  `;

  const nextFileList = els.root.querySelector('.file-list');
  if (nextFileList) nextFileList.scrollTop = prevFileScroll;
  const nextHistList = els.root.querySelector('.history-list');
  if (nextHistList) nextHistList.scrollTop = prevHistScroll;

  els.root.querySelectorAll('[data-tab]').forEach((btn) => {
    btn.onclick = async () => {
      state.tab = btn.dataset.tab;
      if (state.tab === 'history') await refreshHistory();
      render();
    };
  });

  const inpRoot = document.getElementById('inp-root');
  if (inpRoot && !state.fixedWorkspace) {
    inpRoot.onchange = () => {
      const next = inpRoot.value.trim().length > 0 ? inpRoot.value : '';
      state.workspaceRoot = next;
      if (resetForWorkspaceSwitch(next)) {
        state.statusText = 'Workspace changed; click Scan to load files.';
        render();
      }
    };
    inpRoot.onkeydown = (e) => {
      if (e.key === 'Enter') {
        const next = inpRoot.value.trim().length > 0 ? inpRoot.value : '';
        state.workspaceRoot = next;
        resetForWorkspaceSwitch(next);
        scanWorkspace();
      }
    };
  }
  const inpQuery = document.getElementById('inp-query');
  if (inpQuery) {
    inpQuery.oninput = () => { state.query = inpQuery.value; };
    inpQuery.onkeydown = (e) => { if (e.key === 'Enter') scanWorkspace(); };
  }
  const inpGlob = document.getElementById('inp-glob');
  if (inpGlob) inpGlob.oninput = () => { state.includeGlob = inpGlob.value; };
  const chkAuto = document.getElementById('chk-autodeps');
  if (chkAuto) chkAuto.onchange = () => { state.autoDeps = chkAuto.checked; };
  const autoContext = document.getElementById('chk-auto');
  if (autoContext) autoContext.onchange = () => {
    if (!autoContext.checked && evidence.symbol.trim()) {
      state.statusText = 'Clear the symbol before switching to manual whole-file selection.';
    } else evidence.auto = autoContext.checked;
    render();
  };
  const goal = document.getElementById('inp-goal');
  if (goal) goal.oninput = () => { evidence.task = goal.value; };
  const symbol = document.getElementById('inp-symbol');
  if (symbol) symbol.oninput = () => {
    evidence.symbol = symbol.value;
    evidence.symbolPath = state.tier1.size === 1 ? [...state.tier1][0] : '';
  };
  for (const key of ['navigation','tests','contracts']) {
    const box = document.getElementById(`chk-${key}`);
    if (box) box.onchange = () => { evidence[key] = box.checked; };
  }
  const advanced = document.getElementById('advanced');
  if (advanced) advanced.ontoggle = () => { if (advanced.isConnected) evidence.expanded = advanced.open; };
  const inpEvidence = document.getElementById('inp-evidence');
  if (inpEvidence) inpEvidence.oninput = () => { evidence.json = inpEvidence.value; };
  const selFmt = document.getElementById('sel-format');
  if (selFmt) selFmt.onchange = () => { state.format = selFmt.value; };
  const inpBudget = document.getElementById('inp-budget');
  if (inpBudget) {
    inpBudget.onchange = () => {
      const val = Number(inpBudget.value) || 35000;
      state.tokenBudget = Math.min(state.hardCap, Math.max(1000, val));
      render();
    };
  }
  const inpTask = document.getElementById('inp-task');
  if (inpTask) inpTask.oninput = () => { state.taskPrompt = inpTask.value; };

  const btnScan = document.getElementById('btn-scan');
  if (btnScan) btnScan.onclick = scanWorkspace;
  const btnPack = document.getElementById('btn-pack');
  if (btnPack) btnPack.onclick = buildBundle;
  const btnClear = document.getElementById('btn-clear');
  if (btnClear) btnClear.onclick = () => {
    state.tier1.clear(); state.tier2.clear();
    state.evidence = newEvidence();
    render();
  };
  const btnAttach = document.getElementById('btn-attach');
  if (btnAttach) btnAttach.onclick = () => attachPointerContext(state.lastBundle);
  const btnLaunch = document.getElementById('btn-launch');
  if (btnLaunch) btnLaunch.onclick = () => sendOneShotPrompt(state.lastBundle);

  const btnForceRb = document.getElementById('btn-force-rb');
  if (btnForceRb && state.pendingForceRollback) {
    const confirmation = state.pendingForceRollback;
    btnForceRb.onclick = () => rollbackBatch(confirmation.batchId, true, confirmation);
  }
  const btnCancelRb = document.getElementById('btn-cancel-rb');
  if (btnCancelRb) {
    btnCancelRb.onclick = () => {
      state.rollbackSeq++;
      state.pendingForceRollback = null;
      render();
    };
  }

  els.root.querySelectorAll('.tbtn').forEach((btn) => {
    btn.onclick = () => toggleTier(btn.dataset.path, Number(btn.dataset.tier));
  });
  els.root.querySelectorAll('.chip-x').forEach((btn) => {
    btn.onclick = () => removeSelected(btn.dataset.rm);
  });
  els.root.querySelectorAll('.btn-reattach').forEach((btn) => {
    btn.onclick = () => {
      const b = state.recentBundles.find((x) => x.bundle_id === btn.dataset.bid);
      if (b) attachPointerContext(b);
    };
  });
  els.root.querySelectorAll('.btn-rollback').forEach((btn) => {
    btn.onclick = () => rollbackBatch(btn.dataset.batch, false);
  });
}

function hydrateFromResult(data) {
  if (!data) return;
  const incomingRootRaw = nonBlankRoot(data.workspace_root);
  const incomingRootKey = normalizeWsKey(incomingRootRaw);
  const hasEchoedRoot = Object.hasOwn(data, 'requested_workspace_root') && typeof data.requested_workspace_root === 'string';
  const echoedRootKey = hasEchoedRoot ? normalizeWsKey(data.requested_workspace_root) : '';
  const hasEchoedQuery = Object.hasOwn(data, 'requested_query') && typeof data.requested_query === 'string';
  const echoedQuery = hasEchoedQuery ? data.requested_query : '';
  const pending = state.pendingHostInput;

  if (pending) {
    // Reject stale host result if user already switched workspaces or started a manual scan
    if (pending.workspaceGen !== state.workspaceGen || pending.scanSeq !== state.scanSeq) return;
    if (hasEchoedRoot) {
      // Distinguish explicit empty echo "" (default root) from explicit requested roots (including ".")
      if (echoedRootKey !== pending.workspaceKey) return;
    } else if (pending.workspaceKey) {
      // Legacy response compatibility (no requested_workspace_root field)
      if (!incomingRootKey || incomingRootKey !== pending.workspaceKey) return;
    }
    if (hasEchoedQuery) {
      // Distinguish explicit empty echo "" from non-empty queries; accept only matching query
      if (echoedQuery !== pending.query) return;
    }
    state.pendingHostInput = null;
  } else {
    // No pending host input: allow cold initial hydration, but ignore late host results after user already took over
    const alreadyInitialized = Boolean(state.activeWorkspaceKey) || state.scanSeq > 0 || state.workspaceGen > 0;
    if (alreadyInitialized) return;
  }

  // A newer history refresh supersedes the host snapshot only within the same root.
  const switched = incomingRootKey && state.activeWorkspaceKey && incomingRootKey !== state.activeWorkspaceKey;
  if (switched) resetForWorkspaceSwitch(incomingRootRaw);
  const hostHistorySeq = pending ? pending.historySeq : null;
  const canApplyHistory =
    switched || hostHistorySeq === null ||
    (hostHistorySeq === state.historySeq && hostHistorySeq >= state.appliedHistorySeq);

  if (incomingRootRaw) {
    if (data.workspace_policy === 'fixed') state.fixedWorkspace = true;
    state.workspaceRoot = incomingRootRaw;
    state.activeWorkspaceRoot = incomingRootRaw;
    state.activeWorkspaceKey = incomingRootKey;
  }
  if (data.default_token_budget) state.tokenBudget = data.default_token_budget;
  if (data.soft_warn_tokens) state.softWarn = data.soft_warn_tokens;
  if (data.hard_cap_tokens) state.hardCap = data.hard_cap_tokens;
  if (Array.isArray(data.candidates)) {
    state.candidates = data.candidates;
    indexCandidatesMeta(state.candidates);
  }
  if (canApplyHistory) {
    if (Array.isArray(data.recent_bundles)) state.recentBundles = data.recent_bundles;
    if (Array.isArray(data.recent_batches)) state.recentBatches = data.recent_batches;
    if (hostHistorySeq !== null) state.appliedHistorySeq = state.historySeq;
  }
  state.searchNote = searchNotice(data.search_stats);
  state.statusText = `Loaded ${state.candidates.length} candidate files`;
  render();
}

app.ontoolinput = ({ arguments: args } = {}) => {
  const nextRoot = nonBlankRoot(typeof args?.workspace_root === 'string' ? args.workspace_root : '');
  const nextRootKey = normalizeWsKey(nextRoot);
  const nextQuery = typeof args?.query === 'string' ? args.query : '';

  if (nextRoot) {
    const switched = resetForWorkspaceSwitch(nextRoot, { invalidateHost: false });
    state.workspaceRoot = nextRoot;
    if (!switched) {
      // Same-root host input: invalidate only older manual scans without clearing pack/rollback busy state
      state.scanSeq++;
      state.scanBusy = false;
      syncBusy();
    }
  } else {
    // Waiting for default root (omitted/blank): clear prior workspace selections, history, and in-flight requests
    resetForWorkspaceSwitch('', { invalidateHost: false, force: true });
    state.workspaceRoot = '';
  }

  const hostHistorySeq = ++state.historySeq;
  state.query = nextQuery;
  state.pendingHostInput = {
    workspaceGen: state.workspaceGen,
    scanSeq: state.scanSeq,
    historySeq: hostHistorySeq,
    workspaceKey: nextRootKey,
    query: nextQuery,
  };
  state.statusText = 'Loading workspace...';
  render();
};

app.ontoolresult = (result) => {
  hydrateFromResult(getStructured(result));
};

app.onhostcontextchanged = (ctx) => {
  if (ctx?.theme) applyDocumentTheme(ctx.theme);
  if (ctx?.styles?.variables) applyHostStyleVariables(ctx.styles.variables);
};

async function boot() {
  render();
  await app.connect();
  state.capabilities = app.getHostCapabilities() || {};
  const ctx = app.getHostContext();
  if (ctx?.theme) applyDocumentTheme(ctx.theme);
  if (ctx?.styles?.variables) applyHostStyleVariables(ctx.styles.variables);
  render();
}

boot().catch((err) => {
  state.statusText = `Init error: ${err?.message || err}`;
  render();
});
