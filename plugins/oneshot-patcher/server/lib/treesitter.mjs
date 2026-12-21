import fs from 'node:fs';
import path from 'node:path';
import { createRequire } from 'node:module';
import Parser from 'web-tree-sitter';
import { estimateTokens, normalizeToLf } from './paths.mjs';

const require = createRequire(import.meta.url);

const EXT_TO_LANG = {
  '.ts': 'typescript',
  '.mts': 'typescript',
  '.cts': 'typescript',
  '.tsx': 'tsx',
  '.js': 'javascript',
  '.mjs': 'javascript',
  '.cjs': 'javascript',
  '.jsx': 'javascript',
  '.py': 'python',
  '.kt': 'kotlin',
  '.kts': 'kotlin',
  '.java': 'java',
  '.c': 'c',
  '.h': 'c',
  '.cc': 'cpp',
  '.cpp': 'cpp',
  '.cxx': 'cpp',
  '.hpp': 'cpp',
  '.hh': 'cpp',
  '.cs': 'c_sharp',
  '.go': 'go',
  '.rs': 'rust',
  '.rb': 'ruby',
  '.php': 'php',
  '.swift': 'swift',
  '.scala': 'scala',
  '.lua': 'lua',
  '.sh': 'bash',
  '.bash': 'bash',
  '.json': 'json',
  '.toml': 'toml',
  '.css': 'css',
  '.html': 'html',
  '.htm': 'html',
  '.vue': 'vue',
  '.zig': 'zig',
  '.sol': 'solidity',
  '.ex': 'elixir',
  '.exs': 'elixir',
};

const FUNCTION_OWNER_TYPES = new Set([
  'function_declaration',
  'function_definition',
  'function_expression',
  'method_declaration',
  'method_definition',
  'constructor_declaration',
  'secondary_constructor',
  'anonymous_initializer',
  'getter',
  'setter',
  'arrow_function',
  'function_item',
  'func_literal',
  'method_elem',
  'init_declaration',
  'deinit_declaration',
  'function_signature',
]);

const BODY_NODE_TYPES = new Set([
  'statement_block',
  'function_body',
  'block',
  'compound_statement',
  'constructor_body',
  'expression_body',
]);

const DECLARATION_SYMBOL_TYPES = new Set([
  'class_declaration',
  'class_definition',
  'interface_declaration',
  'object_declaration',
  'struct_item',
  'struct_specifier',
  'struct_declaration',
  'trait_item',
  'enum_declaration',
  'enum_item',
  'type_alias_declaration',
  'type_alias',
  'function_declaration',
  'function_definition',
  'function_item',
  'method_declaration',
  'method_definition',
]);

let initPromise = null;
const languageCache = new Map();
let wasmsOutDir = null;

function resolveWasmsDir() {
  if (wasmsOutDir !== null) return wasmsOutDir;
  try {
    const pkgPath = require.resolve('tree-sitter-wasms/package.json');
    wasmsOutDir = path.join(path.dirname(pkgPath), 'out');
  } catch {
    wasmsOutDir = '';
  }
  return wasmsOutDir;
}

export function detectLanguage(filePath) {
  const ext = path.extname(String(filePath || '')).toLowerCase();
  return EXT_TO_LANG[ext] || null;
}

async function ensureParserInit() {
  if (!initPromise) {
    initPromise = Parser.init();
  }
  await initPromise;
}

export async function loadLanguage(langName) {
  if (!langName) return null;
  if (languageCache.has(langName)) return languageCache.get(langName);

  const dir = resolveWasmsDir();
  if (!dir) {
    languageCache.set(langName, null);
    return null;
  }
  const wasmPath = path.join(dir, `tree-sitter-${langName}.wasm`);
  if (!fs.existsSync(wasmPath)) {
    languageCache.set(langName, null);
    return null;
  }
  try {
    await ensureParserInit();
    const lang = await Parser.Language.load(wasmPath);
    languageCache.set(langName, lang);
    return lang;
  } catch {
    languageCache.set(langName, null);
    return null;
  }
}

export async function parseSource(source, filePath) {
  const langName = detectLanguage(filePath);
  if (!langName) return null;
  const lang = await loadLanguage(langName);
  if (!lang) return null;
  const parser = new Parser();
  try {
    parser.setLanguage(lang);
    const tree = parser.parse(source);
    return { tree, langName, parser };
  } catch {
    languageCache.set(langName, null);
    try { parser.delete(); } catch {}
    return null;
  }
}

function findDirectBodyChild(node) {
  for (let i = 0; i < node.namedChildCount; i++) {
    const child = node.namedChild(i);
    if (!child) continue;
    if (BODY_NODE_TYPES.has(child.type)) return child;
    // Kotlin function_body wraps a block or expression
    if (child.type === 'function_body') return child;
  }
  const byField = node.childForFieldName?.('body');
  if (byField) return byField;
  return null;
}

function getIndentAt(source, index) {
  const lineStart = source.lastIndexOf('\n', Math.max(0, index - 1)) + 1;
  const slice = source.slice(lineStart, index);
  const m = slice.match(/^([ \t]*)/);
  return m ? m[1] : '';
}

/**
 * Tier 2 Skeleton Mode:
 * Preserves imports, exports, classes, interfaces, types, annotations, and function signatures,
 * folding multi-line function/method bodies into compact placeholders.
 */
export async function foldToSkeleton(source, filePath, { minBodyLines = 3 } = {}) {
  const lf = normalizeToLf(source);
  const parsed = await parseSource(lf, filePath);
  if (!parsed) {
    return { text: lf, foldedCount: 0, language: null };
  }

  const { tree, langName, parser } = parsed;
  try {
    const replacements = [];

    function visit(node, insideFunctionBody = false) {
      if (FUNCTION_OWNER_TYPES.has(node.type) && !insideFunctionBody) {
        const body = findDirectBodyChild(node);
        if (body) {
          const lineSpan = body.endPosition.row - body.startPosition.row + 1;
          if (lineSpan >= minBodyLines) {
            if (langName === 'python') {
              // Keep leading docstring if present
              const firstStmt = body.namedChild(0);
              const isDocstring =
                firstStmt &&
                firstStmt.type === 'expression_statement' &&
                firstStmt.namedChild(0)?.type === 'string';
              const indent = getIndentAt(lf, body.startIndex) || '    ';
              if (isDocstring && body.namedChildCount > 1) {
                const startIdx = firstStmt.endIndex;
                const foldedLines = body.endPosition.row - firstStmt.endPosition.row;
                if (foldedLines >= 2) {
                  replacements.push({
                    start: startIdx,
                    end: body.endIndex,
                    text: `\n${indent}# ... [folded ${foldedLines} lines]`,
                  });
                }
              } else {
                replacements.push({
                  start: body.startIndex,
                  end: body.endIndex,
                  text: `# ... [folded ${lineSpan} lines]`,
                });
              }
            } else {
              const rawBody = lf.slice(body.startIndex, body.endIndex);
              if (rawBody.startsWith('{') && rawBody.endsWith('}')) {
                replacements.push({
                  start: body.startIndex,
                  end: body.endIndex,
                  text: `{ /* ... [folded ${lineSpan} lines] ... */ }`,
                });
              } else if (rawBody.startsWith('=')) {
                replacements.push({
                  start: body.startIndex,
                  end: body.endIndex,
                  text: `= /* ... [folded ${lineSpan} lines] ... */`,
                });
              }
            }
            return; // Do not descend into already folded body
          }
        }
      }

      for (let i = 0; i < node.namedChildCount; i++) {
        const child = node.namedChild(i);
        if (child) visit(child, insideFunctionBody);
      }
    }

    visit(tree.rootNode, false);

    if (replacements.length === 0) {
      return { text: lf, foldedCount: 0, language: langName };
    }

    // Deduplicate overlapping replacements (outermost wins)
    replacements.sort((a, b) => a.start - b.start || b.end - a.end);
    const nonOverlapping = [];
    let lastEnd = -1;
    for (const r of replacements) {
      if (r.start >= lastEnd) {
        nonOverlapping.push(r);
        lastEnd = r.end;
      }
    }

    // Apply from end to start
    let out = lf;
    for (let i = nonOverlapping.length - 1; i >= 0; i--) {
      const r = nonOverlapping[i];
      out = out.slice(0, r.start) + r.text + out.slice(r.end);
    }

    return { text: out, foldedCount: nonOverlapping.length, language: langName };
  } finally {
    tree.delete();
    parser.delete();
  }
}

function extractNodeName(node) {
  const nameField = node.childForFieldName?.('name');
  if (nameField) return nameField.text;
  for (let i = 0; i < node.namedChildCount; i++) {
    const c = node.namedChild(i);
    if (!c) continue;
    if (
      c.type === 'identifier' ||
      c.type === 'type_identifier' ||
      c.type === 'simple_identifier' ||
      c.type === 'property_identifier'
    ) {
      return c.text;
    }
  }
  return '';
}

function extractImportsByRegex(source, langName) {
  const imports = new Set();
  const lf = normalizeToLf(source);

  if (langName === 'typescript' || langName === 'tsx' || langName === 'javascript' || langName === 'vue') {
    for (const m of lf.matchAll(/(?:import|export)\s+(?:[\s\S]*?\s+from\s+)?['"]([^'"]+)['"]/g)) {
      imports.add(m[1]);
    }
    for (const m of lf.matchAll(/\brequire\s*\(\s*['"]([^'"]+)['"]\s*\)/g)) {
      imports.add(m[1]);
    }
  } else if (langName === 'kotlin' || langName === 'java') {
    for (const m of lf.matchAll(/^\s*import\s+(?:static\s+)?([A-Za-z0-9_.*]+)/gm)) {
      imports.add(m[1]);
    }
  } else if (langName === 'python') {
    for (const m of lf.matchAll(/^\s*from\s+([.A-Za-z0-9_]+)\s+import\b/gm)) {
      imports.add(m[1]);
    }
    for (const m of lf.matchAll(/^\s*import\s+([A-Za-z0-9_.,\s]+)/gm)) {
      for (const part of m[1].split(',')) {
        const clean = part.trim().split(/\s+as\s+/)[0].trim();
        if (clean) imports.add(clean);
      }
    }
  } else if (langName === 'c' || langName === 'cpp') {
    for (const m of lf.matchAll(/^\s*#include\s+["<]([^">]+)[">]/gm)) {
      imports.add(m[1]);
    }
  } else if (langName === 'c_sharp') {
    for (const m of lf.matchAll(/^\s*using\s+(?:static\s+)?([A-Za-z0-9_.]+)\s*;/gm)) {
      imports.add(m[1]);
    }
  } else if (langName === 'go') {
    for (const m of lf.matchAll(/^\s*(?:import\s+)?(?:[A-Za-z0-9_.]+\s+)?"([^"]+)"/gm)) {
      imports.add(m[1]);
    }
  } else if (langName === 'rust') {
    for (const m of lf.matchAll(/^\s*(?:use|mod)\s+([A-Za-z0-9_:]+)/gm)) {
      imports.add(m[1]);
    }
  }
  return [...imports];
}

function extractPackageName(source, langName) {
  if (langName === 'kotlin' || langName === 'java') {
    const m = source.match(/^\s*package\s+([A-Za-z0-9_.]+)/m);
    return m ? m[1] : '';
  }
  if (langName === 'c_sharp') {
    const m = source.match(/^\s*namespace\s+([A-Za-z0-9_.]+)/m);
    return m ? m[1] : '';
  }
  return '';
}

export async function analyzeFileAst(source, filePath) {
  const lf = normalizeToLf(source);
  const langName = detectLanguage(filePath);
  const imports = extractImportsByRegex(lf, langName);
  const packageName = extractPackageName(lf, langName);
  const symbols = [];

  const parsed = await parseSource(lf, filePath);
  if (parsed) {
    const { tree, parser } = parsed;
    try {
      function walk(node, depth = 0) {
        if (depth > 4) return;
        if (DECLARATION_SYMBOL_TYPES.has(node.type)) {
          const name = extractNodeName(node);
          if (name && name.length <= 80) {
            symbols.push({
              name,
              kind: node.type.replace(/_(declaration|definition|item|specifier)$/, ''),
              startLine: node.startPosition.row + 1,
              endLine: node.endPosition.row + 1,
            });
          }
        }
        for (let i = 0; i < node.namedChildCount; i++) {
          const c = node.namedChild(i);
          if (c) walk(c, depth + 1);
        }
      }
      walk(tree.rootNode, 0);
    } finally {
      tree.delete();
      parser.delete();
    }
  }

  return { filePath, language: langName, packageName, imports, symbols };
}

/**
 * Builds a local file dependency graph and runs PageRank to score architectural centrality.
 */
export async function buildDependencyGraphAndRepoMap(
  workspaceRoot,
  relFiles,
  { maxAnalyzeFiles = 350, seedFiles = [] } = {},
) {
  const fileSet = new Set(relFiles);
  const analyses = new Map();
  const byStem = new Map();
  const byPackageSymbol = new Map();
  const byPackageDir = new Map();

  // Pre-index stems across ALL workspace code files so seed imports resolve even in 1000+ file repos
  const allCodeFiles = relFiles.filter((f) => detectLanguage(f) !== null);
  for (const rel of allCodeFiles) {
    const stem = path.posix.basename(rel, path.posix.extname(rel));
    if (!byStem.has(stem)) byStem.set(stem, []);
    byStem.get(stem).push(rel);
  }

  async function analyzeAndIndex(rel) {
    if (analyses.has(rel)) return analyses.get(rel);
    const abs = path.join(workspaceRoot, rel);
    let content;
    try {
      const st = fs.statSync(abs);
      if (st.size > 512 * 1024) return null;
      content = fs.readFileSync(abs, 'utf8');
    } catch {
      return null;
    }
    const info = await analyzeFileAst(content, rel);
    analyses.set(rel, info);

    if (info.packageName) {
      if (!byPackageDir.has(info.packageName)) byPackageDir.set(info.packageName, []);
      byPackageDir.get(info.packageName).push(rel);
      for (const sym of info.symbols) {
        const fq = `${info.packageName}.${sym.name}`;
        if (!byPackageSymbol.has(fq)) byPackageSymbol.set(fq, rel);
      }
      byPackageSymbol.set(`${info.packageName}.${path.posix.basename(rel, path.posix.extname(rel))}`, rel);
    }
    return info;
  }

  // 1. Always analyze seed files first and resolve their imported target paths across the whole repo
  const priorityQueue = new Set();
  for (const s of seedFiles || []) {
    if (fileSet.has(s)) {
      priorityQueue.add(s);
      const info = await analyzeAndIndex(s);
      if (info) {
        // Also prioritize same-directory / same-package files & stem matches for seed imports
        const seedDir = path.posix.dirname(s);
        for (const rel of allCodeFiles) {
          if (path.posix.dirname(rel) === seedDir) priorityQueue.add(rel);
        }
        for (const imp of info.imports) {
          const lastSeg = imp.replace(/\.\*$/, '').split(/[./:\\]/).pop();
          if (lastSeg && byStem.has(lastSeg)) {
            for (const c of byStem.get(lastSeg).slice(0, 6)) priorityQueue.add(c);
          }
        }
      }
    }
  }

  const orderedToAnalyze = [
    ...priorityQueue,
    ...allCodeFiles.filter((f) => !priorityQueue.has(f)),
  ].slice(0, maxAnalyzeFiles);

  for (const rel of orderedToAnalyze) {
    await analyzeAndIndex(rel);
  }

  const adjOut = new Map();
  const adjIn = new Map();
  for (const rel of analyses.keys()) {
    adjOut.set(rel, new Set());
    adjIn.set(rel, new Set());
  }

  function addEdge(from, to) {
    if (!to || from === to || !analyses.has(to)) return;
    adjOut.get(from).add(to);
    adjIn.get(to).add(from);
  }

  const resolveRelativeImport = (fromRel, spec) => {
    const baseDir = path.posix.dirname(fromRel);
    const joined = path.posix.normalize(path.posix.join(baseDir, spec));
    const candidates = [
      joined,
      `${joined}.ts`, `${joined}.tsx`, `${joined}.mts`,
      `${joined}.js`, `${joined}.mjs`, `${joined}.cjs`, `${joined}.jsx`,
      `${joined}.py`, `${joined}.kt`, `${joined}.java`,
      `${joined}/index.ts`, `${joined}/index.tsx`, `${joined}/index.js`, `${joined}/index.mjs`,
      `${joined}/__init__.py`,
    ];
    for (const c of candidates) {
      if (fileSet.has(c)) return c;
    }
    return null;
  };

  for (const [rel, info] of analyses.entries()) {
    for (const imp of info.imports) {
      if (imp.startsWith('.')) {
        const resolved = resolveRelativeImport(rel, imp);
        if (resolved) addEdge(rel, resolved);
        continue;
      }
      if (byPackageSymbol.has(imp)) {
        addEdge(rel, byPackageSymbol.get(imp));
        continue;
      }
      if (imp.endsWith('.*')) {
        const pkg = imp.slice(0, -2);
        for (const target of (byPackageDir.get(pkg) || []).slice(0, 8)) {
          addEdge(rel, target);
        }
        continue;
      }
      // Header or path-like import (e.g. C++ #include "foo/bar.h" or Python pkg.mod)
      const normalizedPath = imp.replace(/\./g, '/');
      const lastSeg = normalizedPath.split('/').pop();
      if (byStem.has(lastSeg)) {
        const cands = byStem.get(lastSeg);
        if (cands.length === 1) {
          addEdge(rel, cands[0]);
        } else {
          const suffixMatch = cands.find((c) => c.endsWith(`${normalizedPath}${path.posix.extname(c)}`));
          if (suffixMatch) addEdge(rel, suffixMatch);
        }
      }
    }
  }

  // PageRank (d = 0.85, 15 iterations)
  const nodes = [...analyses.keys()];
  const n = nodes.length;
  const ranks = new Map();
  if (n > 0) {
    for (const u of nodes) ranks.set(u, 1 / n);
    const d = 0.85;
    for (let iter = 0; iter < 15; iter++) {
      const next = new Map();
      let sinkMass = 0;
      for (const u of nodes) {
        if (adjOut.get(u).size === 0) sinkMass += ranks.get(u);
      }
      for (const u of nodes) {
        let sum = sinkMass / n;
        for (const v of adjIn.get(u)) {
          const outDeg = adjOut.get(v).size || 1;
          sum += ranks.get(v) / outDeg;
        }
        next.set(u, (1 - d) / n + d * sum);
      }
      for (const [k, v] of next.entries()) ranks.set(k, v);
    }
  }

  function getNeighbors(seedFiles, maxCount = 12) {
    const seedSet = new Set(seedFiles);
    const score = new Map();
    for (const seed of seedFiles) {
      for (const out of adjOut.get(seed) || []) {
        if (!seedSet.has(out)) score.set(out, (score.get(out) || 0) + 2 + (ranks.get(out) || 0));
      }
      for (const inc of adjIn.get(seed) || []) {
        if (!seedSet.has(inc)) score.set(inc, (score.get(inc) || 0) + 1.5 + (ranks.get(inc) || 0));
      }
    }
    return [...score.entries()]
      .sort((a, b) => b[1] - a[1])
      .slice(0, maxCount)
      .map(([f]) => f);
  }

  function formatRepoMap({ maxTokens = 1500, priorityFiles = [] } = {}) {
    const prio = new Set(priorityFiles);
    const ordered = [...nodes].sort((a, b) => {
      const pa = prio.has(a) ? 1 : 0;
      const pb = prio.has(b) ? 1 : 0;
      if (pa !== pb) return pb - pa;
      return (ranks.get(b) || 0) - (ranks.get(a) || 0);
    });

    const lines = [];
    let usedTokens = 0;
    for (const rel of ordered) {
      const info = analyses.get(rel);
      const syms = (info?.symbols || [])
        .slice(0, 6)
        .map((s) => `${s.name}:${s.startLine}`)
        .join(', ');
      const line = syms ? `${rel} [${syms}]` : rel;
      const t = estimateTokens(line + '\n');
      if (usedTokens + t > maxTokens) break;
      lines.push(line);
      usedTokens += t;
    }
    return { text: lines.join('\n'), tokenCount: usedTokens, totalIndexedFiles: n };
  }

  return { analyses, adjOut, adjIn, ranks, getNeighbors, formatRepoMap };
}

function collectSyntaxErrors(rootNode, source) {
  const errors = [];
  const lines = normalizeToLf(source).split('\n');
  let totalErrorNodes = 0;
  let topErrorSpanLines = 0;

  function visit(node, insideError) {
    if (!node.hasError && !node.isMissing && node.type !== 'ERROR') return;
    const isErr = node.type === 'ERROR' || node.isMissing;
    if (isErr) {
      totalErrorNodes++;
      const span = node.endPosition.row - node.startPosition.row + 1;
      if (!insideError) {
        topErrorSpanLines += span;
        if (errors.length < 25) {
          const line = node.startPosition.row + 1;
          const column = node.startPosition.column + 1;
          errors.push({
            type: node.isMissing ? 'MISSING' : 'ERROR',
            nodeType: node.type,
            line,
            column,
            spanLines: span,
            snippet: (lines[line - 1] || '').trim().slice(0, 120),
          });
        }
      }
    }
    for (let i = 0; i < node.childCount; i++) {
      const child = node.child(i);
      if (child) visit(child, insideError || isErr);
    }
  }

  visit(rootNode, false);
  return { errors, totalErrorNodes, topErrorSpanLines };
}

/**
 * In-memory Tree-sitter syntax pre-check before touching disk.
 * Compares new source against original source so pre-existing syntax quirks don't falsely block,
 * while ANY net increase in ERROR/MISSING nodes or major AST error-span collapse fails the check.
 */
export async function checkSyntaxDiff(originalSource, newSource, filePath) {
  const langName = detectLanguage(filePath);
  if (!langName) {
    return { checked: false, language: null, ok: true, introducedErrors: [] };
  }
  const lang = await loadLanguage(langName);
  if (!lang) {
    return { checked: false, language: langName, ok: true, introducedErrors: [] };
  }

  const parser = new Parser();
  let oldTree = null;
  let newTree = null;
  try {
    parser.setLanguage(lang);
    oldTree = parser.parse(normalizeToLf(originalSource));
    newTree = parser.parse(normalizeToLf(newSource));

    const oldStats = collectSyntaxErrors(oldTree.rootNode, originalSource);
    const newStats = collectSyntaxErrors(newTree.rootNode, newSource);

    const oldSigs = new Map();
    for (const e of oldStats.errors) {
      const sig = `${e.type}:${e.snippet}`;
      oldSigs.set(sig, (oldSigs.get(sig) || 0) + 1);
    }

    const unmatchedNew = [];
    for (const e of newStats.errors) {
      const sig = `${e.type}:${e.snippet}`;
      const remaining = oldSigs.get(sig) || 0;
      if (remaining > 0) {
        oldSigs.set(sig, remaining - 1);
      } else {
        unmatchedNew.push(e);
      }
    }

    // Incremental count + span-collapse gating:
    // - Allows clean edits on files with pre-existing Tree-sitter grammar quirks (e.g. Kotlin/Compose)
    // - Blocks any net increase in total ERROR/MISSING nodes OR major error-span collapse (e.g. unclosed brace swallowing a class)
    const netIncrease = newStats.totalErrorNodes > oldStats.totalErrorNodes;
    const majorSpanCollapse = newStats.totalErrorNodes > 0 && newStats.topErrorSpanLines > oldStats.topErrorSpanLines + 2;
    const failed = netIncrease || majorSpanCollapse;
    return {
      checked: true,
      language: langName,
      ok: !failed,
      originalErrorCount: oldStats.totalErrorNodes,
      newErrorCount: newStats.totalErrorNodes,
      introducedErrors: failed ? (unmatchedNew.length > 0 ? unmatchedNew : newStats.errors) : [],
    };
  } catch {
    languageCache.set(langName, null);
    return { checked: false, language: langName, ok: true, introducedErrors: [] };
  } finally {
    try { oldTree?.delete(); } catch {}
    try { newTree?.delete(); } catch {}
    try { parser.delete(); } catch {}
  }
}

export async function findSymbolLineRange(source, filePath, symbolName) {
  const info = await analyzeFileAst(source, filePath);
  const match = info.symbols.find((s) => s.name === symbolName);
  if (match) {
    return [Math.max(1, match.startLine - 2), match.endLine + 2];
  }
  // Fallback line search
  const lines = normalizeToLf(source).split('\n');
  const idx = lines.findIndex((l) => l.includes(symbolName));
  if (idx >= 0) {
    return [Math.max(1, idx - 5), Math.min(lines.length, idx + 45)];
  }
  return null;
}
