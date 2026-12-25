#!/usr/bin/env node
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import * as esbuild from 'esbuild';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const entryPath = path.join(__dirname, 'packer-client.mjs');
const outDir = path.join(__dirname, 'dist');
const outHtmlPath = path.join(outDir, 'packer.html');

const buildRes = await esbuild.build({
  entryPoints: [entryPath],
  bundle: true,
  minify: true,
  format: 'iife',
  target: ['es2022'],
  write: false,
  platform: 'browser',
});

const jsCode = buildRes.outputFiles[0].text.replace(/<\/script>/gi, '<\\/script>');

const html = `<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width, initial-scale=1" />
<title>OneShot Packer</title>
<style>
  *, *::before, *::after { box-sizing: border-box; }
  html, body {
    margin: 0; padding: 0; height: 100%;
    background: var(--color-background-primary, #0f1117);
    color: var(--color-text-primary, #e6edf3);
    font-family: var(--font-sans, system-ui, -apple-system, Segoe UI, sans-serif);
    font-size: 13px;
  }
  .shell { display: flex; flex-direction: column; height: 100vh; overflow: hidden; }
  .topbar {
    display: flex; align-items: center; justify-content: space-between;
    padding: 10px 12px; gap: 8px;
    background: var(--color-background-secondary, #161b22);
    border-bottom: 1px solid var(--color-border-primary, #30363d);
  }
  .brand { display: flex; align-items: center; gap: 8px; }
  .dot { width: 9px; height: 9px; border-radius: 50%; background: var(--color-text-success, #3fb950); }
  .pill {
    font-size: 11px; padding: 2px 7px; border-radius: 999px;
    background: var(--color-background-tertiary, #21262d);
    color: var(--color-text-secondary, #8b949e);
    border: 1px solid var(--color-border-secondary, #30363d);
  }
  .tabs { display: flex; gap: 4px; }
  .tab {
    background: transparent; border: 1px solid transparent; color: var(--color-text-secondary, #8b949e);
    padding: 4px 10px; border-radius: 6px; cursor: pointer; font-size: 12px;
  }
  .tab.active {
    color: var(--color-text-primary, #e6edf3);
    background: var(--color-background-tertiary, #21262d);
    border-color: var(--color-border-primary, #30363d);
  }
  .controls {
    padding: 10px 12px; display: flex; flex-direction: column; gap: 8px;
    border-bottom: 1px solid var(--color-border-primary, #30363d);
    background: var(--color-background-primary, #0f1117);
  }
  .row { display: flex; gap: 6px; align-items: center; }
  .row.compact { flex-wrap: wrap; }
  input[type="text"], input[type="number"], select {
    flex: 1; min-width: 0; padding: 6px 8px; border-radius: 6px;
    border: 1px solid var(--color-border-primary, #30363d);
    background: var(--color-background-secondary, #161b22);
    color: var(--color-text-primary, #e6edf3); font-size: 12px;
  }
  .chk { display: flex; align-items: center; gap: 4px; font-size: 12px; color: var(--color-text-secondary, #8b949e); white-space: nowrap; }
  .btn {
    padding: 6px 11px; border-radius: 6px; border: 1px solid var(--color-border-primary, #30363d);
    cursor: pointer; font-size: 12px; font-weight: 500; white-space: nowrap;
  }
  .btn:disabled { opacity: 0.45; cursor: not-allowed; }
  .btn.primary { background: var(--color-background-info, #1f6feb); color: #fff; border-color: transparent; }
  .btn.secondary { background: var(--color-background-tertiary, #21262d); color: var(--color-text-primary, #e6edf3); }
  .btn.ghost { background: transparent; color: var(--color-text-secondary, #8b949e); }
  .btn.danger-outline { background: transparent; color: var(--color-text-danger, #f85149); border-color: var(--color-border-danger, #f85149); }
  .meter-wrap { display: flex; flex-direction: column; gap: 4px; }
  .meter-head { display: flex; justify-content: space-between; font-size: 11px; color: var(--color-text-secondary, #8b949e); }
  .meter { height: 6px; border-radius: 999px; background: var(--color-background-tertiary, #21262d); overflow: hidden; }
  .meter-bar { height: 100%; transition: width 150ms ease; }
  .meter-bar.ok { background: var(--color-text-success, #3fb950); }
  .meter-bar.warn { background: var(--color-text-warning, #d29922); }
  .meter-bar.danger { background: var(--color-text-danger, #f85149); }
  .selected-bar {
    display: flex; flex-wrap: wrap; gap: 4px; max-height: 58px; overflow-y: auto;
  }
  .sel-chip {
    display: inline-flex; align-items: center; gap: 4px; padding: 2px 6px; border-radius: 999px;
    font-size: 11px; font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  }
  .sel-chip.c-t1 { background: rgba(31, 111, 235, 0.22); border: 1px solid var(--color-border-info, #388bfd); }
  .sel-chip.c-t2 { background: rgba(35, 134, 54, 0.22); border: 1px solid var(--color-border-success, #3fb950); }
  .chip-x {
    background: none; border: none; color: inherit; cursor: pointer; padding: 0 2px; font-size: 13px; line-height: 1;
  }
  .warnings-box {
    padding: 6px 9px; border-radius: 6px; font-size: 11px; line-height: 1.4;
    background: rgba(210, 153, 34, 0.14);
    border: 1px solid var(--color-text-warning, #d29922);
    color: var(--color-text-primary, #e6edf3);
  }
  .file-list, .history-list { flex: 1; overflow-y: auto; padding: 8px 12px; display: flex; flex-direction: column; gap: 6px; }
  .history-list h4 { margin: 8px 0 4px; font-size: 12px; color: var(--color-text-secondary, #8b949e); }
  .file-row, .hist-row {
    display: flex; align-items: center; justify-content: space-between; gap: 8px;
    padding: 7px 9px; border-radius: 7px;
    border: 1px solid var(--color-border-secondary, #262c36);
    background: var(--color-background-secondary, #161b22);
  }
  .file-row.t1 { border-color: var(--color-border-info, #388bfd); }
  .file-row.t2 { border-color: var(--color-border-success, #3fb950); }
  .file-meta { min-width: 0; flex: 1; }
  .file-path { font-family: ui-monospace, SFMono-Regular, Consolas, monospace; font-size: 12px; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
  .file-sub { font-size: 11px; color: var(--color-text-secondary, #8b949e); margin-top: 2px; }
  .tier-btns { display: flex; gap: 4px; }
  .tbtn {
    padding: 3px 8px; border-radius: 5px; font-size: 11px; cursor: pointer;
    border: 1px solid var(--color-border-primary, #30363d);
    background: var(--color-background-primary, #0f1117);
    color: var(--color-text-secondary, #8b949e);
  }
  .tbtn.on-t1 { background: var(--color-background-info, #1f6feb); color: #fff; border-color: transparent; }
  .tbtn.on-t2 { background: var(--color-background-success, #238636); color: #fff; border-color: transparent; }
  .empty { text-align: center; padding: 28px 12px; color: var(--color-text-secondary, #8b949e); }
  .footer {
    padding: 10px 12px; display: flex; flex-direction: column; gap: 8px;
    border-top: 1px solid var(--color-border-primary, #30363d);
    background: var(--color-background-secondary, #161b22);
  }
  .bundle-card {
    display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap;
    padding: 7px 9px; border-radius: 6px;
    background: var(--color-background-tertiary, #21262d);
  }
  .bundle-info { display: flex; flex-direction: column; gap: 2px; font-size: 11px; overflow-wrap: anywhere; }
  .bundle-info details { max-height: 120px; overflow-y: auto; }
  .bundle-actions { display: flex; gap: 6px; }
  .footer-bar { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
  .status { font-size: 11px; color: var(--color-text-secondary, #8b949e); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
</style>
</head>
<body>
<div id="app"></div>
<script>${jsCode}</script>
</body>
</html>`;

if (process.argv.includes('--check')) {
  if (!fs.existsSync(outHtmlPath) || fs.readFileSync(outHtmlPath,'utf8').replaceAll('\r\n','\n') !== html) {
    throw new Error('Stale or missing Packer UI. Run npm run build:ui and include the generated HTML.');
  }
  console.log('Packer UI matches sources.');
} else {
  fs.mkdirSync(outDir, { recursive: true });
  fs.writeFileSync(outHtmlPath, html, 'utf8');
  console.log(`Built self-contained MCP App HTML: ${outHtmlPath} (${(Buffer.byteLength(html) / 1024).toFixed(1)} KB)`);
}
