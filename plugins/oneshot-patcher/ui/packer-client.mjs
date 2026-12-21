import {
  App,
  applyDocumentTheme,
  applyHostStyleVariables,
} from '@modelcontextprotocol/ext-apps';

const app = new App({ name: 'OneShot Packer', version: '1.0.0' }, {});

const state = {
  tab: 'packer',
  workspaceRoot: '',
  query: '',
  includeGlob: '',
  autoDeps: true,
  format: 'auto',
  tokenBudget: 35000,
  softWarn: 50000,
  hardCap: 85000,
  candidates: [],
  tier1: new Set(),
  tier2: new Set(),
  lastBundle: null,
  recentBundles: [],
  recentBatches: [],
  statusText: 'Ready',
  busy: false,
  taskPrompt: '',
  capabilities: {},
};

const els = {
  root: document.getElementById('app'),
};

function esc(str) {
  return String(str ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;');
}

function estimateSelectedTokens() {
  let t1 = 0;
  let t2 = 0;
  for (const c of state.candidates) {
    if (state.tier1.has(c.path)) t1 += c.est_tokens || 0;
    else if (state.tier2.has(c.path)) t2 += Math.ceil((c.est_tokens || 0) * 0.35);
  }
  return { t1, t2, total: t1 + t2 + 1200 };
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

async function scanWorkspace() {
  state.busy = true;
  state.statusText = 'Scanning workspace...';
  render();
  try {
    const include = state.includeGlob
      .split(',')
      .map((s) => s.trim())
      .filter(Boolean);
    const res = await app.callServerTool({
      name: 'app_scan_workspace',
      arguments: {
        workspace_root: state.workspaceRoot || undefined,
        query: state.query || undefined,
        include: include.length ? include : undefined,
        max_discover: 200,
      },
    });
    const data = getStructured(res);
    if (data) {
      state.workspaceRoot = data.workspace_root || state.workspaceRoot;
      state.candidates = data.candidates || [];
      state.statusText = `Found ${state.candidates.length} files via ${data.search_engine || 'scanner'}`;
    }
  } catch (err) {
    state.statusText = `Scan error: ${err?.message || err}`;
  } finally {
    state.busy = false;
    render();
  }
}

async function buildBundle() {
  if (state.tier1.size === 0) {
    state.statusText = 'Select at least one Tier 1 editable target file first.';
    render();
    return;
  }
  state.busy = true;
  state.statusText = 'Packing tiered XML bundle (0 tokens)...';
  render();
  try {
    const res = await app.callServerTool({
      name: 'app_build_bundle',
      arguments: {
        workspace_root: state.workspaceRoot || undefined,
        targets: [...state.tier1],
        skeletons: [...state.tier2],
        auto_deps: state.autoDeps,
        token_budget: state.tokenBudget,
        format: state.format,
      },
    });
    const data = getStructured(res);
    if (data) {
      state.lastBundle = data;
      state.statusText = `Packed ${data.bundle_id} (~${data.token_count} tok, ${data.edit_format})`;
      await refreshHistory();
    }
  } catch (err) {
    state.statusText = `Pack error: ${err?.message || err}`;
  } finally {
    state.busy = false;
    render();
  }
}

async function refreshHistory() {
  try {
    const res = await app.callServerTool({ name: 'app_list_history', arguments: {} });
    const data = getStructured(res);
    if (data) {
      state.recentBundles = data.recent_bundles || [];
      state.recentBatches = data.recent_batches || [];
    }
  } catch {}
}

async function rollbackBatch(batchId) {
  state.busy = true;
  state.statusText = `Rolling back ${batchId}...`;
  render();
  try {
    const res = await app.callServerTool({
      name: 'app_rollback_batch',
      arguments: { batch_id: batchId },
    });
    const data = getStructured(res);
    state.statusText = data
      ? `Restored ${(data.restored_files || []).length} file(s) from ${batchId}`
      : `Rollback finished for ${batchId}`;
    await refreshHistory();
  } catch (err) {
    state.statusText = `Rollback error: ${err?.message || err}`;
  } finally {
    state.busy = false;
    render();
  }
}

async function attachPointerContext(bundle) {
  if (!bundle) return;
  const manifest = JSON.stringify({
    bundle_id: bundle.bundle_id,
    bundle_path: bundle.bundle_path,
    edit_format: bundle.edit_format,
    token_count: bundle.token_count,
    target_files: bundle.target_files,
    skeleton_files: bundle.skeleton_files,
  });
  try {
    await app.updateModelContext({
      content: [
        {
          type: 'text',
          text: `Pre-packed OneShot Bundle Pointer:\n${manifest}`,
          _meta: {
            'com.google.antigravity/ui': {
              label: `OneShot ${bundle.bundle_id} (${bundle.token_count} tok)`,
            },
          },
        },
      ],
    });
    state.statusText = `Attached ${bundle.bundle_id} pointer to next chat message.`;
  } catch (err) {
    state.statusText = `Attach failed: ${err?.message || err}`;
  }
  render();
}

async function sendOneShotPrompt(bundle) {
  if (!bundle) return;
  const goal = state.taskPrompt.trim() || 'Implement the requested changes cleanly using the pre-packed bundle.';
  const text =
    `/oneshot-patch ${goal}\n\n` +
    `Use pre-packed bundle_id="${bundle.bundle_id}" at "${bundle.bundle_path}" ` +
    `(edit_format="${bundle.edit_format}", ~${bundle.token_count} tokens). Skip Stage 1 discovery and read bundle_path in ONE read_file call.`;
  try {
    await app.sendMessage({
      role: 'user',
      content: [{ type: 'text', text }],
    });
    state.statusText = `Sent /oneshot-patch task with ${bundle.bundle_id}.`;
  } catch (err) {
    state.statusText = `Send failed: ${err?.message || err}`;
  }
  render();
}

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

function render() {
  const est = estimateSelectedTokens();
  const pct = Math.min(100, Math.round((est.total / state.softWarn) * 100));
  const meterClass = est.total > state.softWarn ? 'danger' : est.total > state.tokenBudget ? 'warn' : 'ok';
  const canMsg = Boolean(state.capabilities?.message);
  const canCtx = Boolean(state.capabilities?.updateModelContext);

  els.root.innerHTML = `
    <div class="shell">
      <header class="topbar">
        <div class="brand">
          <span class="dot"></span>
          <strong>OneShot Packer</strong>
          <span class="pill">0-Token Engine</span>
        </div>
        <div class="tabs">
          <button class="tab ${state.tab === 'packer' ? 'active' : ''}" data-tab="packer">Packer (${state.tier1.size}/${state.tier2.size})</button>
          <button class="tab ${state.tab === 'history' ? 'active' : ''}" data-tab="history">Bundles & Snapshots</button>
        </div>
      </header>

      ${state.tab === 'packer' ? `
      <section class="controls">
        <div class="row">
          <input id="inp-root" type="text" placeholder="Workspace root path..." value="${esc(state.workspaceRoot)}" />
          <button id="btn-scan" class="btn secondary" ${state.busy ? 'disabled' : ''}>Scan</button>
        </div>
        <div class="row">
          <input id="inp-query" type="text" placeholder="Ripgrep keyword / symbol..." value="${esc(state.query)}" />
          <input id="inp-glob" type="text" placeholder="Glob filter (e.g. **/*.kt,src/**)" value="${esc(state.includeGlob)}" />
        </div>
        <div class="row compact">
          <label class="chk"><input id="chk-autodeps" type="checkbox" ${state.autoDeps ? 'checked' : ''} /> Auto-Deps (Tier 2)</label>
          <select id="sel-format">
            <option value="auto" ${state.format === 'auto' ? 'selected' : ''}>Format: Auto</option>
            <option value="selective_hashline" ${state.format === 'selective_hashline' ? 'selected' : ''}>Selective Hashline</option>
            <option value="search_replace" ${state.format === 'search_replace' ? 'selected' : ''}>SEARCH/REPLACE</option>
          </select>
          <input id="inp-budget" type="number" min="5000" max="100000" step="5000" value="${state.tokenBudget}" title="Token budget" style="width:92px" />
          <button id="btn-clear" class="btn ghost">Clear</button>
        </div>
        <div class="meter-wrap">
          <div class="meter-head">
            <span>Est. Bundle: <strong>~${est.total.toLocaleString()}</strong> tok (T1: ${est.t1.toLocaleString()}, T2: ${est.t2.toLocaleString()})</span>
            <span>Budget ${state.tokenBudget.toLocaleString()} / Soft ${state.softWarn.toLocaleString()}</span>
          </div>
          <div class="meter"><div class="meter-bar ${meterClass}" style="width:${pct}%"></div></div>
        </div>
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
              <span>~${(state.lastBundle.token_count || 0).toLocaleString()} tok · ${esc(state.lastBundle.edit_format)} · T1:${(state.lastBundle.target_files || []).length} / T2:${(state.lastBundle.skeleton_files || []).length}</span>
            </div>
            <div class="bundle-actions">
              ${canCtx ? `<button id="btn-attach" class="btn secondary">Attach Pill</button>` : ''}
              ${canMsg ? `<button id="btn-launch" class="btn primary">Run /oneshot-patch</button>` : ''}
            </div>
          </div>
          ${canMsg ? `<input id="inp-task" type="text" placeholder="Task goal for single-turn flagship patch..." value="${esc(state.taskPrompt)}" />` : ''}
        ` : ''}
        <div class="footer-bar">
          <span class="status">${esc(state.statusText)}</span>
          <button id="btn-pack" class="btn primary" ${state.busy || state.tier1.size === 0 ? 'disabled' : ''}>Build Bundle (0 Token)</button>
        </div>
      </footer>
      ` : `
      <section class="history-list">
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
              <strong>${esc(s.batch_id)}</strong> ${s.rolled_back ? '<span class="pill">Restored</span>' : ''}
              <div class="file-sub">${(s.files || []).length} file(s) · ${esc((s.created_at || '').slice(0, 19).replace('T', ' '))}</div>
            </div>
            <button class="btn danger-outline btn-rollback" data-batch="${esc(s.batch_id)}" ${state.busy ? 'disabled' : ''}>Rollback</button>
          </div>
        `).join('')}
      </section>
      <footer class="footer"><div class="footer-bar"><span class="status">${esc(state.statusText)}</span></div></footer>
      `}
    </div>
  `;

  // Wire handlers
  els.root.querySelectorAll('[data-tab]').forEach((btn) => {
    btn.onclick = async () => {
      state.tab = btn.dataset.tab;
      if (state.tab === 'history') await refreshHistory();
      render();
    };
  });

  const inpRoot = document.getElementById('inp-root');
  if (inpRoot) inpRoot.onchange = () => { state.workspaceRoot = inpRoot.value.trim(); };
  const inpQuery = document.getElementById('inp-query');
  if (inpQuery) {
    inpQuery.oninput = () => { state.query = inpQuery.value; };
    inpQuery.onkeydown = (e) => { if (e.key === 'Enter') scanWorkspace(); };
  }
  const inpGlob = document.getElementById('inp-glob');
  if (inpGlob) inpGlob.oninput = () => { state.includeGlob = inpGlob.value; };
  const chkAuto = document.getElementById('chk-autodeps');
  if (chkAuto) chkAuto.onchange = () => { state.autoDeps = chkAuto.checked; };
  const selFmt = document.getElementById('sel-format');
  if (selFmt) selFmt.onchange = () => { state.format = selFmt.value; };
  const inpBudget = document.getElementById('inp-budget');
  if (inpBudget) inpBudget.onchange = () => { state.tokenBudget = Number(inpBudget.value) || 35000; render(); };
  const inpTask = document.getElementById('inp-task');
  if (inpTask) inpTask.oninput = () => { state.taskPrompt = inpTask.value; };

  const btnScan = document.getElementById('btn-scan');
  if (btnScan) btnScan.onclick = scanWorkspace;
  const btnPack = document.getElementById('btn-pack');
  if (btnPack) btnPack.onclick = buildBundle;
  const btnClear = document.getElementById('btn-clear');
  if (btnClear) btnClear.onclick = () => { state.tier1.clear(); state.tier2.clear(); render(); };
  const btnAttach = document.getElementById('btn-attach');
  if (btnAttach) btnAttach.onclick = () => attachPointerContext(state.lastBundle);
  const btnLaunch = document.getElementById('btn-launch');
  if (btnLaunch) btnLaunch.onclick = () => sendOneShotPrompt(state.lastBundle);

  els.root.querySelectorAll('.tbtn').forEach((btn) => {
    btn.onclick = () => toggleTier(btn.dataset.path, Number(btn.dataset.tier));
  });
  els.root.querySelectorAll('.btn-reattach').forEach((btn) => {
    btn.onclick = () => {
      const b = state.recentBundles.find((x) => x.bundle_id === btn.dataset.bid);
      if (b) attachPointerContext(b);
    };
  });
  els.root.querySelectorAll('.btn-rollback').forEach((btn) => {
    btn.onclick = () => rollbackBatch(btn.dataset.batch);
  });
}

function hydrateFromResult(data) {
  if (!data) return;
  if (data.workspace_root) state.workspaceRoot = data.workspace_root;
  if (data.default_token_budget) state.tokenBudget = data.default_token_budget;
  if (data.soft_warn_tokens) state.softWarn = data.soft_warn_tokens;
  if (data.hard_cap_tokens) state.hardCap = data.hard_cap_tokens;
  if (Array.isArray(data.candidates)) state.candidates = data.candidates;
  if (Array.isArray(data.recent_bundles)) state.recentBundles = data.recent_bundles;
  if (Array.isArray(data.recent_batches)) state.recentBatches = data.recent_batches;
  state.statusText = `Loaded ${state.candidates.length} candidate files`;
  render();
}

// Register all handlers BEFORE calling app.connect() per MCP App spec
app.ontoolinput = ({ arguments: args }) => {
  if (args?.workspace_root) state.workspaceRoot = args.workspace_root;
  if (args?.query) state.query = args.query;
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
