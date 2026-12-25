import fs from 'node:fs';
import path from 'node:path';
import { createRequire } from 'node:module';
import Parser from 'web-tree-sitter';
import {graphCache} from './graph-cache.mjs';
import {readFile} from './bound-file.mjs';
import { assertNotSymlinkTarget, resolveInsideWorkspace, estimateTokens, isLikelyBinaryBuffer, normalizeToLf, sha256Text } from './paths.mjs';
import { redactSecrets, scrubKnownSecrets } from './secrets.mjs';
import { searchFilesMatchingAny } from './ripgrep.mjs';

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
  'local_function_statement',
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

const GENERIC_STEMS = new Set([
  'index', 'main', 'app', 'mod', 'lib', 'init', '__init__', 'utils', 'util',
  'types', 'constants', 'config', 'helpers', 'common', 'test', 'spec',
]);

const MAX_OUTWARD_SYNTAX_ERRORS = 25;

let initPromise = null;
const languageCache = new Map();
const parserPool = new Map();
const astFileCache = new Map(); // absPath -> { hash, info }
const MAX_AST_CACHE_SIZE = 2500;
let wasmsOutDir = null;

export function clearAstCache() {
  astFileCache.clear();
}

function resolveWasmsDir() {
  if (wasmsOutDir !== null) return wasmsOutDir;
  try {
    const pkgPath = require.resolve('tree-sitter-wasms/package.json');
    wasmsOutDir = path.join(path.dirname(pkgPath), 'out');
  } catch {
    return '';
  }
  return wasmsOutDir;
}

const CPP_STD_HEADERS = new Set(`
  algorithm any array atomic barrier bit bitset charconv chrono codecvt compare complex concepts
  condition_variable coroutine deque exception execution expected filesystem flat_map flat_set
  format forward_list fstream functional future generator initializer_list iomanip ios iosfwd
  iostream istream iterator latch limits list locale map mdspan memory memory_resource mutex new
  numbers numeric optional ostream print queue random ranges ratio regex scoped_allocator semaphore
  set shared_mutex source_location span spanstream sstream stack stacktrace stdexcept stdfloat stop_token
  streambuf string string_view strstream syncstream system_error thread tuple type_traits typeindex
  typeinfo unordered_map unordered_set utility valarray variant vector version
  cassert ccomplex cctype cerrno cfenv cfloat cinttypes ciso646 climits clocale cmath csetjmp csignal
  cstdalign cstdarg cstdbool cstddef cstdint cstdio cstdlib cstring ctgmath ctime cuchar cwchar cwctype
`.trim().split(/\s+/));

function hasCppFunction(decl, record) {
  // Exclude C function-pointer fields and parenthesized names such as "const int (n)".
  const fn = /^(?:([A-Za-z_][\w\s*<>,]*[\s*>]))?(~?[A-Za-z_]\w*)\s*\((?!\s*\*)/.exec(decl);
  if (!fn) return false;
  const [, type, name] = fn;
  if (record?.[1] && (name === record[1] || name === `~${record[1]}`)) return true;
  if (!type || /^(?:char|short|int|long|float|double|signed|unsigned|_Bool|_Atomic|typeof|__typeof__)$/.test(name)) return false;

  // Only the outer parameter list can signal a default or reference here, not C array bounds.
  let depth = 1;
  for (let i = fn[0].length; i < decl.length; i++) {
    const ch = decl[i];
    if (depth === 1 && (ch === '&' || ch === '=')) return true;
    if (ch === '(' || ch === '[') {
      if (depth === 1 && ch === '(' && /^\(\s*&&?\s*(?:\w+\s*)?\)\s*[(\[]/.test(decl.slice(i))) return true;
      depth++;
    } else if ((ch === ')' || ch === ']') && --depth === 0) {
      return !!record && /^(?:$|[&=]|->|(?:const|volatile|noexcept|override|final)\b)/.test(decl.slice(i + 1).trim());
    }
  }
  return false;
}

function looksLikeCppHeader(text) {
  // Splice continued lines first. Consume 1'000 and 0xF'FFF before matching quoted characters.
  const code = String(text ?? '').replace(/\\\r?\n/g, '').replace(
    /\/\/[^\r\n]*|\/\*[\s\S]*?(?:\*\/|$)|"(?:\\.|[^"\\\r\n])*"|\b\d[\w.']*|'(?:\\.|[^'\\\r\n])*'/g,
    token => token === '"C"' || token === '"C++"' ? token : token.startsWith('/') ? ' ' : '0');
  for (const [, header] of code.matchAll(/^[ \t]*#[ \t]*include[ \t]*<(\w+)>/gm)) {
    if (CPP_STD_HEADERS.has(header)) return true;
  }

  const declarations = code.replace(/^[ \t]*#.*$/gm, '')
    .replace(/\[\[[^\]]*\]\]/g, ' ')
    .replace(/\b(?:__attribute__|__declspec|alignas|_Alignas)\s*\((?:[^()]|\((?:[^()]|\([^()]*\))*\))*\)/g, ' ');
  if (/\b(?:namespace\b\s*(?:\w+|\{)|class\s+\w+|template\s*<|extern\s*"C(?:\+\+)?")|\w\s*::\s*[~*\w]/.test(declarations)) return true;
  if (/\b(?:using\s+(?:enum\b|\w+\s*=(?!=))|(?:constexpr|consteval|constinit)\s+\w+|explicit\s+\w+\s*\()|\)\s*noexcept\b/.test(declarations)) return true;
  if (/(?:[=,(?:!]|\breturn\b)\s*nullptr\b|\b(?:static|dynamic|reinterpret|const)_cast\s*</.test(declarations)) return true;
  if (/\bstruct\s+\w+\s*(?:final\s*\{|:\s*\w)|\bauto\s+\w+\s*=\s*\[|\bdecltype\s*\([^)]*\)\s+\w/.test(declarations)) return true;

  // C accepts some C++ members as ordinary fields. Don't scan statements in C function bodies.
  const scopes = [];
  for (const [, part, end] of declarations.matchAll(/([^;{}]*)([;{}]|$)/g)) {
    const record = scopes.at(-1);
    if (!scopes.length || record) {
      const decl = part.trim();
      if (/^[A-Za-z_][\w\s*<>,]*(?:\(\s*)?&/.test(decl) || hasCppFunction(decl, record)) return true;
      if (record) {
        if (/^(?:public|private|protected)\s*:|\boperator\s*(?:\[\s*\]|\(\s*\)|[^\w\s(]+|\w+)\s*\(/.test(decl)) return true;
        if (/^\w[\w\s*]*\(\s*\*\s*\w+\s*\([^()]*\)\s*\)\s*\(/.test(decl)) return true; // (*factory())(int)
        if (/^(?:static|mutable|friend|virtual)\s+\w|^[A-Za-z_][\w\s*<>,]*=(?!=)/.test(decl)) return true;
        if (end === '{' && /^[A-Za-z_][\w\s*<>,]*$/.test(decl) && !/\b(?:struct|union|enum)\b/.test(decl)) return true;
      }
    }
    if (end === '{') scopes.push(/\b(?:struct|union)(?:\s+([A-Za-z_]\w*))?\s*$/.exec(part));
    if (end === '}') scopes.pop();
  }
  return false;
}

export function detectLanguage(filePath, source) {
  const ext = path.extname(String(filePath || '')).toLowerCase();
  if (ext === '.h' && looksLikeCppHeader(source)) return 'cpp';
  return EXT_TO_LANG[ext] || null;
}

async function ensureParserInit() {
  if (!initPromise) {
    initPromise = Parser.init().catch(err => {
      initPromise = null;
      throw err;
    });
  }
  await initPromise;
}

export async function loadLanguage(langName) {
  if (!langName) return null;
  if (languageCache.has(langName)) return languageCache.get(langName);

  const dir = resolveWasmsDir();
  if (!dir) return null;
  const wasmPath = path.join(dir, `tree-sitter-${langName}.wasm`);
  if (!fs.existsSync(wasmPath)) return null;
  const loading = ensureParserInit().then(() => Parser.Language.load(wasmPath)).catch(() => {
    languageCache.delete(langName);
    return null;
  });
  languageCache.set(langName, loading);
  return loading;
}

function discardParser(langName, parser) {
  if (parserPool.get(langName) === parser) parserPool.delete(langName);
  try { parser?.delete(); } catch {}
}

// Acquire synchronously after loading: a concurrent parse failure can discard the pool entry.
function getPooledParser(langName, lang) {
  if (!lang) return null;
  if (parserPool.has(langName)) return parserPool.get(langName);
  let parser;
  try {
    parser = new Parser();
    parser.setLanguage(lang);
    parserPool.set(langName, parser);
    return parser;
  } catch {
    discardParser(langName, parser);
    return null;
  }
}

const NOOP_PARSER_HANDLE = { delete() {} };

function deleteTrees(trees) {
  for (const tree of trees) {
    try { tree.delete(); } catch {}
  }
}

async function parseInLanguage(langName, sources) {
  const parser = getPooledParser(langName, await loadLanguage(langName));
  if (!parser) return null;
  const trees = [];
  try {
    for (const source of sources) trees.push(parser.parse(source));
    return { langName, trees };
  } catch (err) {
    deleteTrees(trees);
    discardParser(langName, parser);
    throw err;
  }
}

// A clean C++ parse alone is not evidence: C headers often contain unexpanded macros.
function confirmsCpp(root) {
  if (root.hasError) return false;
  if (root.descendantsOfType([
    'template_argument_list', 'qualified_identifier', 'trailing_return_type', 'reference_declarator',
    'abstract_reference_declarator', 'optional_parameter_declaration', 'placeholder_type_specifier',
    'lambda_expression', 'for_range_loop', 'new_expression', 'delete_expression', 'throw_statement',
    'try_statement', 'structured_binding_declarator', 'decltype', 'noexcept', '<=>',
  ]).length) return true;
  return root.descendantsOfType(['field_declaration', 'init_declarator']).some(node =>
    node.childForFieldName('default_value') ||
    (node.type === 'init_declarator' && !node.children.some(child => child.type === '=')));
}

async function parseVersions(filePath, langName, ...sources) {
  const first = await parseInLanguage(langName, sources);
  if (!first || langName !== 'c' || !/\.h$/i.test(filePath)) return first;

  // A diff must use one grammar. Only switch on a clean, recognizably C++ parse.
  let cpp;
  try {
    if (!first.trees.some(tree => tree.rootNode.hasError)) return first;
    cpp = await parseInLanguage('cpp', sources);
    if (!cpp) return first;
    if (cpp.trees.some((tree, i) => first.trees[i].rootNode.hasError && confirmsCpp(tree.rootNode))) {
      deleteTrees(first.trees);
      return cpp;
    }
  } catch { /* Keep the C diagnostics if the optional grammar fails. */ }
  if (cpp) deleteTrees(cpp.trees);
  return first;
}

export async function parseSource(source, filePath) {
  const langName = detectLanguage(filePath, source);
  if (!langName) return null;
  const parsed = await parseVersions(filePath, langName, source).catch(() => null);
  return parsed && { tree: parsed.trees[0], langName: parsed.langName, parser: NOOP_PARSER_HANDLE };
}

const NAV_NAMES = new Set(['identifier', 'simple_identifier', 'type_identifier', 'property_identifier',
  'private_property_identifier', 'field_identifier']);
const NAV_BRANCHES = new Map([['when_expression','when'], ['if_expression','if'], ['if_statement','if'],
  ['switch_statement','switch'], ['try_expression','try'], ['try_statement','try']]);
const NAV_OPAQUE = new Set(['formal_parameters','function_value_parameters','computed_property_name',
  'decorator','template_string','string_literal','annotation']);

function navName(node) {
  if (!node || !NAV_NAMES.has(node.type) || node.hasError || node.endIndex - node.startIndex > 80) return '';
  const name = node.text;
  return /^#?[$_\p{ID_Start}][$\p{ID_Continue}]*$/u.test(name) && !/^#?REDACTED(?:_|$)/i.test(name) ? name : '';
}

function navType(node, depth = 0) {
  if (!node || node.hasError || depth > 7 || node.endIndex - node.startIndex > 80) return '';
  const type = node.type;
  if (type === 'predefined_type') return /^[a-z]+$/.test(node.text) ? node.text : '';
  if (type === 'literal_type') return node.firstNamedChild?.type === 'null' ? 'null' : '';
  if (type === 'type_identifier' || type === 'identifier') return navName(node);
  const one = node.namedChildCount === 1;
  const child = i => navType(node.namedChild(i),depth + 1);
  if (type === 'type_annotation' || type === 'type_projection') return one ? child(0) : '';
  if (type === 'nullable_type' || type === 'array_type') {
    const inner = one && child(0);
    return inner && !inner.includes('|') ? inner + (type === 'nullable_type' ? '?' : '[]') : '';
  }
  if (type === 'union_type' && node.namedChildCount === 2) {
    const a = child(0), b = child(1);
    return a && (b === 'null' || b === 'undefined') ? `${a} | ${b}` : '';
  }
  if (!['generic_type','user_type','simple_user_type'].includes(type)) return '';
  if (one) return child(0);
  const args = node.lastNamedChild;
  if (node.namedChildCount !== 2 || args.type !== 'type_arguments' ||
      args.namedChildCount < 1 || args.namedChildCount > 2) return '';
  const base = navName(node.firstNamedChild);
  const parts = args.namedChildren.map(n => navType(n,depth + 1));
  return base && parts.every(s => s && !s.includes('<')) ? `${base}<${parts.join(', ')}>` : '';
}

function navParamId(p) {
  if (p.type === 'parameter' || p.type === 'variable_declaration') {
    return findDirectChildByTypes(p,['simple_identifier','identifier']);
  }
  if (p.type === 'required_parameter' || p.type === 'optional_parameter') p = p.childForFieldName('pattern');
  if (p?.type === 'assignment_pattern') p = p.childForFieldName('left');
  return p?.type === 'rest_pattern' ? p.firstNamedChild : p;
}

// Only skip trivia and type annotations. Never search through a default
// expression or descend into annotation arguments looking for a type.
function navKotlinTypeAfter(node) {
  let next = node?.nextNamedSibling;
  for (let i = 0; i < 16 && ['line_comment','multiline_comment','type_modifiers'].includes(next?.type); i++) {
    next = next.nextNamedSibling;
  }
  return next;
}

// In a value argument an annotation is a prefix, not the trailing-lambda
// grammar. Only unwrap transparent syntax, never search inside an expression.
function navKotlinCallback(arg) {
  if (arg.type !== 'value_argument' && arg.type !== 'annotated_lambda') return null;
  let n = arg.lastNamedChild;
  for (let i = 0; n && i < 8; i++) {
    if (n.type === 'annotated_lambda' ||
        (n.type === 'prefix_expression' && ['annotation','label'].includes(n.firstChild?.type))) {
      n = n.lastNamedChild;
    } else if (n.type === 'parenthesized_expression' && n.namedChildCount === 1 && !n.lastChild?.isMissing) {
      n = n.firstNamedChild;
    } else break;
  }
  return n?.type === 'lambda_literal' ? n : null;
}

function navSignature(fn, kotlin) {
  const params = kotlin ? findDirectChildByTypes(fn, ['function_value_parameters']) : fn.childForFieldName('parameters');
  const single = fn.childForFieldName('parameter');
  if (!params && !single) return '';
  if (params?.hasError || params?.namedChildCount > 64) return '(...)';
  const parts = [];
  for (const p of single ? [single] : params.namedChildren) {
    if ((kotlin && p.type !== 'parameter') || p.type === 'comment') continue;
    if (parts.length >= 10) { parts.push('...'); break; }
    const id = navParamId(p);
    const type = kotlin ? navKotlinTypeAfter(id) : p.childForFieldName('type');
    const name = navName(id), hint = navType(type);
    parts.push(name ? name + (p.type === 'optional_parameter' ? '?' : '') + (hint ? ': ' + hint : '') : '...');
  }
  const result = navType(kotlin ? navKotlinTypeAfter(params) : fn.childForFieldName('return_type'));
  const args = parts.join(', ');
  return `(${args.length > 124 ? '...' : args})${result ? ': ' + result : ''}`;
}

function navDeclaration(n, kotlin) {
  let id, fn, kind, mods = '';
  if (kotlin && n.type === 'property_declaration') {
    const next = n.nextNamedSibling;
    if (next?.type === 'ERROR' && (next.startPosition.row === n.endPosition.row || next.firstChild?.type === '=')) return null;
    id = findDirectChildByTypes(n, ['variable_declaration'])?.firstNamedChild;
    kind = findDirectChildByTypes(n, ['binding_pattern_kind'])?.text === 'var' ? 'var' : 'val';
  } else if (n.type === 'variable_declarator') {
    if (n.parent?.hasError) return null;
    id = n.childForFieldName('name');
    const value = n.childForFieldName('value');
    if (['arrow_function','function_expression','generator_function'].includes(value?.type)) fn = value;
    kind = fn ? 'function' : value?.type === 'object' ? 'object' :
      n.parent?.firstChild?.type === 'const' ? 'const' : 'variable';
  } else if (DECLARATION_SYMBOL_TYPES.has(n.type) ||
      ['generator_function_declaration','abstract_class_declaration','companion_object'].includes(n.type)) {
    id = n.childForFieldName('name') ?? findDirectChildByTypes(n, ['simple_identifier','type_identifier','identifier']);
    kind = n.type.replace(/_(declaration|definition|item|specifier)$/, '');
    if (FUNCTION_OWNER_TYPES.has(n.type) || n.type === 'generator_function_declaration') fn = n;
    if (kotlin && fn) {
      kind = 'fun';
      const mod = findDirectChildByTypes(n,['modifiers']);
      if (mod && !mod.hasError && mod.namedChildCount <= 32 &&
          mod.namedChildren.some(c => c.type === 'function_modifier' && c.text === 'suspend')) mods = 'suspend ';
    } else if (kotlin && kind === 'class' && n.childCount < 64 && n.children.some(c => c.type === 'interface')) {
      kind = 'interface';
    }
  } else return null;
  if (!kotlin && fn && fn.childCount < 64 && fn.children.some(c => c.type === 'async')) mods = 'async ';
  const name = !id && kind === 'companion_object' ? 'Companion' : navName(id);
  if (!name) return null;
  if (n.hasError) {
    const body = (fn || n).childForFieldName('body') ?? findDirectChildByTypes(n, ['function_body','class_body']);
    if (!body || body.isMissing || body.lastChild?.isMissing || n.namedChildCount > 128 ||
        n.namedChildren.some(c => c.startIndex < body.startIndex && c.hasError)) return null;
  }
  return {name, kind, fn, mods, line: (id || n).startPosition.row + 1};
}

// Observe a merged union of ranges, never the editor's individual segments.
export async function sliceNavigation(source, filePath, ranges, symbols) {
  // Match the packer's input cap before sorting. Its own calls are already merged.
  if (!Array.isArray(ranges) || !ranges.length || ranges.length > 128) return [];
  for (const r of ranges) {
    if (!Array.isArray(r) || r.length !== 2 || !Number.isSafeInteger(r[0]) ||
        !Number.isSafeInteger(r[1]) || r[0] < 1 || r[0] > r[1]) return [];
  }
  if (ranges.some(([lo],i) => i && lo <= ranges[i-1][1] + 1)) {
    const union = [];
    for (const [lo,hi] of [...ranges].sort((a,b) => a[0] - b[0])) {
      const tail = union.at(-1);
      if (tail && lo <= tail[1] + 1) tail[1] = Math.max(tail[1], hi);
      else union.push([lo,hi]);
    }
    ranges = union;
  }
  const parsed = await parseSource(normalizeToLf(source.replace(/^\uFEFF/,'')), filePath);
  if (!parsed) return [];
  const {tree, langName} = parsed;
  try {
    const kotlin = langName === 'kotlin';
    const script = ['javascript','typescript','tsx'].includes(langName);
    const root = tree.rootNode;
    const calls = new Map(), bindings = new Map(), focus = new Map();
    const owners = [], lanes = new Map(), shadows = [];
    let visited = 0, uncertain = root.hasError;
    const visible = line => ranges.some(([lo,hi]) => lo <= line && line <= hi);
    function overlaps(n) {
      const start = n.startPosition.row + 1, end = n.endPosition.row + Number(n.endPosition.column > 0);
      return ranges.some(([lo,hi]) => lo <= end && hi >= start);
    }
    function position(start, end) {
      let distance = Infinity, side;
      for (const [i, [lo, hi]] of ranges.entries()) {
        const d = Math.max(lo - end, start - hi, 0);
        if (d < distance) {
          distance = d;
          side = `${i}:${!d ? 'inside' : end < lo ? 'before' : 'after'}`;
          if (!d) break;
        }
      }
      return {distance, side};
    }

    function bind(name) {
      if (!name) return;
      if (!bindings.has(name) && bindings.size >= 4096) { uncertain = true; return; }
      bindings.set(name, (bindings.get(name) || 0) + 1);
    }
    function scriptPattern(p, names, depth = 0) {
      if (!p) return;
      if (++visited > 100000 || depth > 32 || p.namedChildCount > 4096) { uncertain = true; return; }
      if (p.type === 'identifier' || p.type === 'shorthand_property_identifier_pattern') {
        if (p.endIndex - p.startIndex <= 80) names.add(p.text);
      } else if (p.type === 'pair_pattern') scriptPattern(p.childForFieldName('value'),names,depth+1);
      else if (p.type === 'assignment_pattern' || p.type === 'object_assignment_pattern') {
        scriptPattern(p.childForFieldName('left'),names,depth+1);
      } else if (['object_pattern','array_pattern','rest_pattern'].includes(p.type)) {
        for (const part of p.namedChildren) scriptPattern(part,names,depth+1);
      }
    }
    // Like simple var declarations, these can shadow calls before the
    // declaration and after a loop. Keep same-name counts conservative.
    function bindVarPattern(pattern) {
      const names = new Set();
      scriptPattern(pattern,names);
      for (const name of names) bind(name);
    }
    function countCall(n) {
      if (n.hasError || !(script || kotlin)) return;
      const callee = kotlin ? n.firstNamedChild : n.childForFieldName('function');
      if (!['simple_identifier','identifier'].includes(callee?.type)) return;
      const name = navName(callee);
      if (!name) return;
      if (kotlin) {
        const suffix = n.lastNamedChild;
        if (suffix?.type !== 'call_suffix' || !findDirectChildByTypes(suffix, ['value_arguments','annotated_lambda'])) return;
      } else if (n.childForFieldName('arguments')?.type !== 'arguments') return;
      const line = callee.startPosition.row + 1;
      if (visible(line)) return;
      if (!calls.has(name)) {
        if (calls.size >= 4096) { uncertain = true; return; }
        calls.set(name, {count:0, lines:[]});
      }
      const hit = calls.get(name);
      if (shadows.some(names => names.has(name))) hit.shadowed = true;
      hit.count++;
      if (hit.lines.length < 4 && hit.lines.at(-1) !== line) hit.lines.push(line);
    }

    // Keep the nearest few of each kind on each side. A long prefix of local
    // declarations cannot fill a global buffer and hide the enclosing function.
    const near = (a,b) => (a.distance ?? 0) - (b.distance ?? 0) ||
      (a.span ?? 0) - (b.span ?? 0) || a.start - b.start;
    // Rank before eviction: a late hidden header may explain several slices.
    const ownerOrder = (a,b) => b.headGaps - a.headGaps ||
      (a.headGaps && Number(b.signed) - Number(a.signed)) || near(a,b);
    function offer(row, kind) {
      if (!row.category) {
        if (owners.some(r => r.text === row.text)) return;
        if (owners.length === 24) {
          if (ownerOrder(row, owners.at(-1)) >= 0) return;
          owners.pop();
        }
        owners.push(row);
        owners.sort(ownerOrder);
        return;
      }
      const key = `${row.side}:${row.category}:${kind}`;
      if (!lanes.has(key)) {
        if (lanes.size >= 1024) return;
        lanes.set(key, []);
      }
      const lane = lanes.get(key);
      if (lane.length >= 8 && near(row,lane.at(-1)) >= 0) return;
      lane.push(row);
      lane.sort(near);
      if (lane.length > 8) lane.pop();
    }

    function closedBlock(n) {
      return n?.firstChild?.type === '{' && n.lastChild?.type === '}' && !n.lastChild.isMissing;
    }

    function describe(n, decl, scope, branch, callbackCall) {
      const start = n.startPosition.row + 1, end = n.endPosition.row + Number(n.endPosition.column > 0);
      const loc = position(start,end);
      const inside = loc.distance === 0;
      const at = start === end ? `L${start}` : `L${start}-${end}`;
      if (!decl) {
        if (visible(start)) return;
        let lane = callbackCall ? 'callback' : '';
        if (branch === 'block') {
          if (start === end) return;
          const call = callbackCall || n;
          if (!callbackCall) {
            const suffix = n.lastNamedChild;
            if (suffix?.type !== 'call_suffix') return;
            const lambda = findDirectChildByTypes(suffix,['annotated_lambda'])?.lastNamedChild;
            if (lambda?.type !== 'lambda_literal' || (n.hasError && !closedBlock(lambda))) return;
          }
          // Row(args) { ... } is an outer lambda call on an inner Row(args).
          let callee = call.childForFieldName('function') || call.firstNamedChild;
          if (callee?.type === 'call_expression') callee = callee.firstNamedChild;
          if (callee?.type === 'member_expression') callee = callee.childForFieldName('property');
          if (kotlin && callee?.type === 'navigation_expression') {
            // A later handler in a chain is not a frame around the receiver.
            if (!callbackCall && inside && overlaps(callee) && !overlaps(n.lastNamedChild)) return;
            if (!callbackCall) lane = 'receiver';
            const suffix = callee.lastNamedChild;
            callee = suffix?.type === 'navigation_suffix' && ['.','?.'].includes(suffix.firstChild?.type)
              ? suffix.lastNamedChild : null;
          }
          const name = navName(callee);
          branch = name ? `block ${name}` : 'lambda';
        } else if (n.hasError) {
          const body = branch === 'when' ? n : findDirectChildByTypes(n,['control_structure_body','statement_block']);
          if (!inside || !body || body.lastChild?.type !== '}' || body.lastChild.isMissing ||
              n.namedChildCount > 128 || n.namedChildren.some(c => c.startIndex < body.startIndex && c.hasError)) return;
        }
        offer({...loc, category:2, start, span:end-start, callback:inside && !!lane, text:`landmark ${at} ${branch}`},
          lane || branch.split(' ')[0]);
        return;
      }
      const {name,fn,line,mods} = decl;
      if (fn && (kotlin || script) && n.type !== 'method_definition' && visible(line) &&
          (!symbols || symbols.has(name)) && focus.size < 12 && !focus.has(name)) focus.set(name,line);
      const binding = ['val','var','const','variable'].includes(decl.kind);
      const covered = inside && ranges.some(([a,b]) => a <= start && end <= b &&
        (symbols || a < start || end < b));
      const owner = inside && (!binding || !visible(line)) && (!covered || symbols?.has(name));
      if (owner || !inside) {
        const role = owner ? 'owner' : scope ? 'landmark' : 'outside';
        const kind = scope && fn && !owner ? (kotlin ? 'local_fun' : 'local_fn') : decl.kind;
        const signature = fn && (script || kotlin) ? navSignature(fn,kotlin) : '';
        const short = `${role} ${at} ${mods}${kind} ${name}`;
        const mod = kotlin && fn && findDirectChildByTypes(n,['modifiers']);
        const exported = kotlin ? n.parent?.type === 'source_file' && fn &&
          (!mod || (mod.namedChildCount < 32 && !mod.namedChildren.some(c =>
            c.type === 'visibility_modifier' && ['private','protected'].includes(c.text)))) :
          n.parent?.type === 'export_statement' || n.parent?.parent?.type === 'export_statement';
        const headGaps = owner && !visible(line)
          ? ranges.reduce((sum,[lo,hi]) => sum + Number(lo <= end && hi >= start), 0) : 0;
        offer({...loc, category:owner ? 0 : scope ? 2 : 3, start, short, text:short + signature,
          headGaps, signed:!!signature, span:headGaps ? end - start : 0},
          exported ? `export ${kind}` : kind);
      }
      return inside;
    }

    // null: module/class; true: enclosing function; false: calls only. Inside
    // nested argument expressions, look for selected callbacks without
    // projecting the intervening expressions, names or sibling arguments.
    const searchCallbacks = Symbol('callbacks');
    function visit(n, depth, scope, locals) {
      if (++visited > 100000 || depth > 128 || n.namedChildCount > 16384) { uncertain = true; return; }
      const type = n.type;
      if (n.isMissing || type === 'ERROR') return;
      if (type === 'call_expression') countCall(n);
      if (NAV_OPAQUE.has(type)) scope = false;
      const decl = navDeclaration(n,kotlin);
      const localProperty = locals && type === 'property_declaration' && decl;
      const localScript = script && locals && type === 'variable_declarator';
      if (decl && !localProperty && (!localScript || (decl.fn && visible(decl.line)))) bind(decl.name);
      if (script && !decl && type === 'variable_declarator' && n.parent?.type === 'variable_declaration') {
        bindVarPattern(n.childForFieldName('name'));
      }
      // Parameters shadow calls in their own subtree, not unrelated functions.
      const shadowDepth = shadows.length;
      const children = n.namedChildren;
      let block = kotlin && type === 'statements' ? new Set() : null;
      if (script && ['statement_block','for_statement','for_in_statement','catch_clause'].includes(type)) {
        // JS let/const bind throughout the block, including before the declaration
        // and in closures. Do not give function-scoped var block semantics.
        block = new Set();
        if (type === 'catch_clause') scriptPattern(n.childForFieldName('parameter'),block);
        if (type === 'for_in_statement') {
          const kind = n.childForFieldName('kind')?.type, left = n.childForFieldName('left');
          if (kind === 'var') bindVarPattern(left);
          else if (kind === 'let' || kind === 'const') scriptPattern(left,block);
        }
        for (const stmt of children) {
          if (stmt.type !== 'lexical_declaration') continue;
          if (stmt.namedChildCount > 4096 || visited >= 100000) { uncertain = true; break; }
          for (const d of stmt.namedChildren) scriptPattern(d.childForFieldName('name'),block);
        }
      }
      if (block) shadows.push(block);
      if (FUNCTION_OWNER_TYPES.has(type) || type === 'lambda_literal' ||
          type === 'generator_function_declaration' || type === 'generator_function') {
        const single = script && n.childForFieldName('parameter');
        const list = kotlin ? findDirectChildByTypes(n,['function_value_parameters','lambda_parameters']) :
          script && n.childForFieldName('parameters');
        if (list?.namedChildCount > 256) uncertain = true;
        else if (single || list) {
          const args = single ? [single] : list.namedChildren;
          const names = new Set();
          for (const p of args) {
            if (kotlin && p.type !== 'parameter' && p.type !== 'variable_declaration') continue;
            const id = navParamId(p);
            if (script) { scriptPattern(id,names); continue; }
            const name = navName(id);
            if (name) names.add(name);
          }
          if (names.size) shadows.push(names);
        }
      }
      if (scope !== false && scope !== searchCallbacks) {
        const branch = scope && (NAV_BRANCHES.get(type) || (kotlin && type === 'call_expression' && 'block'));
        if (decl || branch) {
          const inside = describe(n,decl,scope,branch);
          if (decl?.fn) scope = inside;
          else if (!inside && (type === 'property_declaration' || type === 'variable_declarator')) scope = false;
        } else if (type === 'method_definition' || type === 'function_declaration') scope = false;
      }
      const args = type === 'value_arguments' || type === 'arguments';
      const trailing = kotlin && type === 'call_expression' && n.firstNamedChild?.type === 'call_expression' &&
        overlaps(n.firstNamedChild) && !overlaps(n.lastNamedChild);
      for (const child of children) {
        if (visited >= 100000) { uncertain = true; break; }
        let next = scope;
        const nestedTrailing = kotlin && scope === searchCallbacks && type === 'call_suffix' && child.type === 'annotated_lambda';
        if ((args && scope !== false) || nestedTrailing) {
          // Only project a callback whose body intersects the selected lines.
          // Sibling arguments, defaults and arbitrary expressions stay opaque.
          next = overlaps(child) ? searchCallbacks : false;
          const body = kotlin ? navKotlinCallback(child) :
            script && ['arrow_function','function_expression'].includes(child.type) && child.childForFieldName('body');
          if (body && closedBlock(body) && overlaps(body)) {
            next = true;
            const call = kotlin && args ? n.parent?.parent : n.parent;
            if (call?.type === 'call_expression') describe(body,null,true,'block',call);
          }
        } else if (trailing && child.type === 'call_suffix') next = false;
        visit(child, depth + 1, next, script && type === 'lexical_declaration' ? locals : block);
      }
      shadows.length = shadowDepth;
      // In a Kotlin statement block `val f = f()` still calls the outer f.
      if (localProperty) locals.add(decl.name);
    }
    if (kotlin && root.type === 'ERROR' && root.childCount <= 8192) {
      // A broken tail can wrap the file in ERROR. Trust complete siblings only.
      const preamble = new Set(['file_annotation','package_header','import_list','line_comment','multiline_comment']);
      for (const child of root.children) {
        if (child.hasError || child.isMissing) break;
        if (preamble.has(child.type)) continue;
        if (!DECLARATION_SYMBOL_TYPES.has(child.type) && child.type !== 'property_declaration') break;
        visit(child, 1, null);
      }
    } else visit(root, 0, null);
    // The packer merges files by priority. Give each file a first turn for
    // missing context, then for proven calls, before the remaining evidence.
    const ranked = owners.map((r,i) => ({...r, priority:!r.headGaps ? 0 : i === 0 ? -4 : -2}));
    let bestCall;
    for (const [name,start] of focus) {
      const hit = calls.get(name);
      const unknown = uncertain || hit?.shadowed || bindings.get(name) !== 1;
      const count = unknown ? 'unknown' : hit?.count ?? 0;
      const lines = !unknown && hit ? ' lines=' + hit.lines.map(i => `L${i}`).join(',') : '';
      const hits = unknown ? 0 : count;
      const row = {category:1, start, hits, priority:hits ? -1 : 0,
        text:`calls_outside L${start} ${name} count=${count}${lines} (same_file_static_direct_only)`};
      if (hits > (bestCall?.hits ?? 0)) bestCall = row;
      ranked.push(row);
    }
    if (bestCall) bestCall.priority = -3;
    const seen = new Set(), result = [];
    // Nested callback frames describe the selected code, not distant siblings.
    for (const lane of lanes.values()) {
      lane.forEach((r,i) => ranked.push({...r,priority:r.callback && i < 4 ? 1 : i+1}));
    }
    const used = [0,0,0,0], cap = [12,8,12,16];
    for (const row of ranked.sort((a,b) => a.priority - b.priority || (b.hits ?? 0) - (a.hits ?? 0) ||
        (a.category === 0 && b.category === 0 ? ownerOrder(a,b) : near(a,b)))) {
      if (seen.has(row.text) || used[row.category] >= cap[row.category]) continue;
      seen.add(row.text);
      used[row.category]++;
      result.push(row);
      if (result.length === 32) break;
    }
    return result;
  } finally {
    tree.delete();
  }
}

// Bound a JUnit witness to an assertion argument or an exception body. All
// node references (including helper bindings) die with the caller's tree.
function kotlinTestCases(root, mod, api) {
  const {child, span, modifier, hidden, qualified, pkg, imports, stars, renamed, conflicts, pathParts, ungroup, damaged} = api;
  const cases = [];
  const code = n => n?.namedChildren.filter(c => !c.type.endsWith('_comment')) || [];
  const simple = n => {
    const name = child(n,'simple_identifier','type_identifier');
    if (!name || name.isMissing || name.endIndex-name.startIndex > 512) return '';
    return name.text.replace(/^`(.*)`$/,'$1');
  };
  const bare = n => n?.type === 'simple_identifier' ? n.text.replace(/^`(.*)`$/,'$1') : '';
  const qualify = (base,name) => base ? `${base}.${name}` : name;
  const testNames = new Set(['org.junit.Test','org.junit.jupiter.api.Test','kotlin.test.Test',
    'org.junit.jupiter.params.ParameterizedTest']);
  const disabled = new Set(['org.junit.Ignore','kotlin.test.Ignore','org.junit.jupiter.api.Disabled','org.junit.jupiter.api.TestFactory']);
  const assertions = new Set(['assertEquals','assertTrue','assertFalse','assertNotNull','assertThrows']);
  const wrappers = new Set(['kotlinx.coroutines.runBlocking','kotlinx.coroutines.test.runTest']);
  const runnable = 'org.junit.function.ThrowingRunnable';
  const none = 'org.junit.Test.None';
  const standard = new Set([...testNames,...disabled,...wrappers,'org.junit.Assert','org.junit.jupiter.api.DisplayName',
    'org.junit.jupiter.api.Nested','org.junit.jupiter.api.Assertions',runnable,none]);
  for (const a of assertions) for (const owner of ['org.junit.Assert','kotlin.test','org.junit.jupiter.api.Assertions']) {
    standard.add(`${owner}.${a}`);
  }
  // An expression's receiver can be a value. An annotation head can only be a type or package.
  function resolve(parts, typeOnly = false) {
    const known = full => standard.has(full) || (mod.slots.has(full) &&
      (!typeOnly || mod.slots.get(full) === null || mod.slots.get(full).type));
    if (!parts.length) return;
    const [head,...tail] = parts;
    if (imports.has(head)) {
      const explicit = imports.get(head);
      return explicit ? [explicit,...tail].join('.') : undefined;
    }
    let base;
    const here = qualify(pkg,head);
    // Aliases restrict the winning provider, never remove a competing declaration.
    if (known(here)) base = here;
    else for (const star of stars) {
      const full = qualify(star,head);
      if (!known(full)) continue;
      if (base) return;
      base = full;
    }
    if (base) {
      if (renamed.has(base)) return;
      const full = [base,...tail].join('.');
      return renamed.has(full) ? undefined : full;
    }
    // Owner.member in the default package has no package prefix to prove it.
    const raw = parts.join('.');
    if (tail.length && (standard.has(raw) || mod.slots.get(raw)?.packaged)) return raw;
  }
  function dotted(n) {
    const parts = pathParts(n);
    if (!parts.length) return parts;
    for (let p=n; p?.type === 'navigation_expression'; p=p.firstNamedChild) {
      if (p.lastNamedChild?.firstChild?.type !== '.') return [];
    }
    return parts;
  }
  let work = 0;
  function budget(depth) {
    if (++work > 60000 || depth > 96) throw new Error('Kotlin test fact limit');
  }
  // Recover only when errors are inside a separately delimited member.
  function intact(n,depth = 0) {
    budget(depth);
    if (n.isMissing || n.type === 'ERROR') return false;
    if (!n.hasError) return true;
    if (n.type === 'function_declaration' && n.parent?.type === 'class_body') {
      const body = child(n,'function_body');
      if (body?.firstChild?.type === '=') return !!span(n,n.endPosition,1) || !damaged(n);
      return body?.firstChild?.type === '{' && !body.firstChild.isMissing &&
        body.lastChild?.type === '}' && !body.lastChild.isMissing;
    }
    if (!['source_file','class_declaration','class_body','companion_object'].includes(n.type)) return false;
    const bad = n.children.filter(c=>c.hasError || c.isMissing);
    return bad.length ? bad.every(c=>intact(c,depth+1)) : n.type === 'class_body' && n.lastChild?.type === '}';
  }
  if (!intact(root)) return [];
  const scope = parent => ({parent,names:new Map(),level:parent?.level ?? 0});
  function lookup(env,name) {
    for (;env;env=env.parent) if (env.names.has(name)) return env.names.get(name);
  }
  function bind(env,n,value=null) {
    if (!n) return;
    if (n.type === 'multi_variable_declaration') {
      for (const v of code(n)) bind(env,v,simple(v) === '_' ? null : value);
    } else {
      const name = simple(n);
      if (name) {
        env.names.set(name,value);
        if (['class_declaration','object_declaration','type_alias','type_parameter'].includes(n.type)) {
          env.names.set(':'+name,null);
        }
      }
    }
  }
  function parameters(env,n) {
    for (const param of code(child(n,'function_value_parameters','lambda_parameters','primary_constructor'))) {
      if (['parameter','variable_declaration','class_parameter','multi_variable_declaration'].includes(param.type)) bind(env,param);
    }
    for (const param of code(child(n,'type_parameters'))) bind(env,param);
  }
  const file = scope(null);
  // The bundled grammar emits the receiver separator as a direct anonymous dot.
  const extension = n => (n.type === 'function_declaration' || n.type === 'property_declaration') &&
    n.children.some(c=>c.type === 'receiver_type' || c.type === '.' || c.type === '?.');
  function reserve(env,n) {
    if (extension(n)) return;
    if (n.type === 'property_declaration') bind(env,child(n,'variable_declaration','multi_variable_declaration'));
    else if (['function_declaration','class_declaration','object_declaration','type_alias'].includes(n.type)) bind(env,n);
  }
  for (const n of code(root)) reserve(file,n);
  function annotations(n,env) {
    const params = child(n,'type_parameters');
    if (params) {
      env = scope(env);
      for (const param of code(params)) bind(env,param);
    }
    let test = false, expected = false, skip = false, nested = false, fixture = false, display = '';
    for (const a of code(child(n,'modifiers'))) {
      if (a.type !== 'annotation') continue;
      const targeted = child(a,'use_site_target');
      // Bracket groups mix plain types and invocations, each with its own arguments.
      for (const part of code(a)) {
        budget(0);
        const inv = part.type === 'constructor_invocation' ? part : null;
        const type = inv ? child(inv,'user_type') : part;
        if (type?.type !== 'user_type') continue;
        const raw = qualified(type);
        if (!raw) continue;
        const parts = raw.split('.');
        const external = lookup(env,':'+parts[0]) === undefined;
        const full = external && resolve(parts,true);
        const uncertain = external && !full && parts.length === 1 && (
          [...stars].some(p=>disabled.has(qualify(p,raw))) ||
          [...(conflicts.get(raw) || [])].some(candidate=>disabled.has(candidate))
        );
        if (disabled.has(full) || uncertain) skip = true;
        if (full === 'org.junit.jupiter.api.Nested') nested = true;
        if (/(?:^|\.)(?:Before|After|Rule|BeforeEach|AfterEach|BeforeTest|AfterTest|Test)$/.test(full || raw)) fixture = true;
        if (!full || targeted) continue;
        const args = inv ? code(child(inv,'value_arguments')).filter(c=>c.type==='value_argument') : [];
        if (testNames.has(full)) {
          if (test) skip = true;
          test = true;
          expected = full === 'org.junit.Test' && args.some(arg => {
            const v = code(arg), value = v.at(-1);
            if (bare(v[0]) !== 'expected' || !arg.children.some(c=>c.type==='=')) return false;
            if (value?.type === 'callable_reference') {
              const name = simple(value);
              return !!name && value.lastChild?.type === 'class' && name !== 'None' &&
                imports.get(name) !== null && resolve([name],true) !== none;
            }
            if (value?.type !== 'navigation_expression') return false;
            const [base,suffix] = code(value);
            const path = dotted(base);
            return path.length > 0 && path.at(-1) !== 'None' && suffix?.type === 'navigation_suffix' &&
              suffix.firstChild?.type === '::' && suffix.lastChild?.type === 'class';
          });
        }
        if (full === 'org.junit.jupiter.api.DisplayName') {
          const value = args.length === 1 && code(args[0]).at(-1);
          if (value?.type === 'string_literal' && value.endIndex-value.startIndex <= 512 &&
              /^"[^"\\$]*"$/.test(value.text)) display = value.text.slice(1,-1);
        }
      }
    }
    return {test,expected,skip,nested,fixture,display};
  }
  function thisMember(callee) {
    if (callee?.type !== 'navigation_expression') return;
    const [recv,suffix] = code(callee);
    if (recv?.type === 'this_expression' && recv.text === 'this' && suffix?.firstChild?.type === '.') return simple(suffix);
  }
  function callInfo(n,env,owner) {
    const outer = child(n,'call_suffix');
    const trailing = child(child(outer,'annotated_lambda'),'lambda_literal');
    const base = trailing && n.firstNamedChild?.type === 'call_expression' ? n.firstNamedChild : n;
    const callee = base.firstNamedChild;
    const parts = dotted(callee);
    const args = code(child(child(base,'call_suffix'),'value_arguments')).filter(x=>x.type==='value_argument');
    const binding = parts.length ? lookup(env,parts[0]) : null;
    const full = binding === undefined ? resolve(parts) : undefined;
    const helper = parts.length === 1 ? binding?.helper :
      owner && !env.level && owner.names.get(thisMember(callee))?.helper;
    const proof = mod.focus.has(full) ? true : helper;
    return {callee,args,trailing,full,proof};
  }
  function forwarding(n,env) {
    const body = child(n,'function_body');
    const local = scope(env);
    parameters(local,n);
    let expr;
    if (body?.firstChild?.type === '=') expr = code(body).at(-1);
    else {
      const stmts = code(child(body,'statements'));
      if (stmts.length !== 1 || stmts[0].firstChild?.type !== 'return') return;
      expr = code(stmts[0]).at(-1);
    }
    expr = ungroup(expr);
    if (expr?.type !== 'call_expression' || callInfo(expr,local).proof !== true) return;
    const stack = [expr], self = simple(n);
    while (stack.length) {
      budget(0);
      const nested = stack.pop();
      if (nested !== expr && nested.type === 'call_expression' &&
          (pathParts(nested.firstNamedChild).at(-1) === self || thisMember(nested.firstNamedChild) === self)) return;
      stack.push(...code(nested));
    }
    const range = span(n,n.endPosition,40);
    if (!range) return;
    for (let i=range[0]; i<=range[1]; i++) if (mod.redacted.has(i)) return {range,dirty:true};
    return {range,dirty:false};
  }
  // Keep a rejected chain for skipped_redacted only until a usable proof appears.
  function better(a,b) {
    if (a === true || b === true) return true;
    if (!a || !b) return a || b;
    if (a.dirty !== b.dirty) return a.dirty ? b : a;
    return a.range[0] <= b.range[0] ? a : b;
  }
  function witness(fn,outer,expected) {
    const local = scope(outer);
    parameters(local,fn);
    let evidence;
    // Each assertion can read one val. A val initializer cannot follow another
    // val, except a local result created inside its own coroutine block.
    function initialize(n,env,depth,throws) {
      const v = child(n,'variable_declaration','multi_variable_declaration');
      const expr = v && n.children.some(c=>c.type==='=') && navKotlinTypeAfter(v);
      const value = visit(expr,env,depth+1,throws,Infinity);
      const immutable = n.type === 'when_subject' || child(n,'binding_pattern_kind')?.text === 'val';
      bind(env,v,immutable && value ? {value,level:env.level} : null);
    }
    function visit(n,env,depth,throws=false,floor=0) {
      if (!n) return;
      budget(depth);
      const t = n.type;
      if (['function_declaration','class_declaration','object_declaration','object_literal','anonymous_function',
           'lambda_literal','annotation','modifiers','string_literal','callable_reference','navigation_suffix',
           'user_type','type_arguments','variable_declaration','multi_variable_declaration'].includes(t)) return;
      if (t === 'simple_identifier') {
        const slot = lookup(env,bare(n));
        return slot?.level >= floor ? slot.value : undefined;
      }
      if (t === 'infix_expression') {
        const terms = code(n);
        return better(visit(terms[0],env,depth+1,throws,floor),visit(terms.at(-1),env,depth+1,throws,floor));
      }
      if (t === 'statements') {
        const block = scope(env);
        let last;
        for (const stmt of code(n)) {
          if (stmt.type === 'property_declaration') {
            initialize(stmt,block,depth,throws);
            last = undefined;
          } else {
            reserve(block,stmt);
            last = visit(stmt,block,depth+1,throws,floor);
          }
        }
        return last;
      }
      if (t === 'call_expression') {
        const {callee,args,trailing,full,proof} = callInfo(n,env,outer);
        if (throws && proof) evidence = better(evidence,proof);
        const name = full?.split('.').at(-1);
        const asserted = standard.has(full) && assertions.has(name);
        const wrap = wrappers.has(full);
        const trap = asserted && name === 'assertThrows';
        let value = proof;
        if (callee?.type === 'navigation_expression') {
          value = better(value,visit(callee.firstNamedChild,env,depth+1,throws,floor));
        } else if (callee && !proof) {
          // A function value may itself be the result of a focused call or one local val.
          value = better(value,visit(callee,env,depth+1,throws,floor));
        }
        const argValues = args.map(arg => code(arg).at(-1));
        let lambda = trailing || ungroup(argValues.at(-1));
        if (full === 'org.junit.jupiter.api.Assertions.assertThrows') {
          // Jupiter's optional trailing message supplier is not the executable.
          lambda = args.length === 1 ? trailing : ungroup(argValues[1]);
        }
        if (full === 'org.junit.Assert.assertThrows') {
          if (args.length < (trailing ? 1 : 2)) return;
          if (lambda?.type === 'call_expression') {
            const sam = callInfo(lambda,env);
            if (sam.full !== runnable || sam.args.length !== (sam.trailing ? 0 : 1)) return;
            lambda = sam.trailing || ungroup(code(sam.args[0]).at(-1));
          }
        }
        if ((trap || wrap) && lambda?.type === 'lambda_literal') {
          const body = scope(env);
          // Scope receivers and zero-argument exception callbacks do not bind it.
          if (wrap) body.level++;
          parameters(body,lambda);
          const result = visit(child(lambda,'statements'),body,depth+1,trap || throws,Math.min(floor,body.level));
          if (wrap) value = better(value,result);
        }
        if (!trap) {
          let argsProof;
          for (const arg of argValues) {
            argsProof = better(argsProof,visit(arg,env,depth+1,throws,asserted ? 0 : floor));
          }
          if (asserted) evidence = better(evidence,argsProof);
          else value = better(value,argsProof);
        }
        return value;
      }
      if (t === 'for_statement' || t === 'catch_block' || t === 'when_expression') {
        env = scope(env);
        if (t === 'catch_block') bind(env,n);
      }
      let value;
      for (const c of code(n)) {
        if (t === 'for_statement' && c.type === 'control_structure_body') bind(env,child(n,'variable_declaration','multi_variable_declaration'));
        if (c.type === 'when_subject' && child(c,'variable_declaration')) {
          initialize(c,env,depth,throws);
          continue;
        }
        value = better(value,visit(c,env,depth+1,throws,floor));
      }
      return value;
    }
    visit(child(fn,'function_body'),local,0,expected);
    return evidence;
  }
  function suite(cls,parent,depth) {
    if (depth > 6 || cls.type !== 'class_declaration' || !simple(cls) || !cls.children.some(c=>c.type==='class')) return;
    const flags = annotations(cls,parent);
    if (flags.skip || (depth && !flags.nested)) return;
    const body = child(cls,'class_body');
    const members = code(body);
    const env = scope(parent);
    parameters(env,cls);
    const methods = [];
    for (const m of members) {
      budget(depth);
      if (m.type === 'companion_object') {
        const name = simple(m) || 'Companion';
        env.names.set(name,null);
        env.names.set(':'+name,null);
        for (const member of code(child(m,'class_body'))) {
          budget(depth);
          reserve(env,member);
        }
        continue;
      }
      if (extension(m)) continue;
      const name = simple(m);
      const unique = !env.names.has(name);
      reserve(env,m);
      if (!name || m.type !== 'function_declaration' || damaged(m) || !child(m,'function_body')) continue;
      if (unique) env.names.set(name,{fn:m});
      methods.push({m,name});
    }
    for (const item of methods) {
      const {m,name} = item;
      item.flags = annotations(m,env);
      const slot = env.names.get(name);
      if (slot?.fn === m && modifier(m,'private') && !item.flags.test && !item.flags.skip && !item.flags.fixture) {
        slot.helper = forwarding(m,env);
      }
    }
    for (const {m,name,flags} of methods) {
      if (!flags.test || flags.skip || hidden(m)) continue;
      const range = span(m,m.endPosition,120);
      if (!range) continue;
      const proof = witness(m,env,flags.expected);
      if (proof) cases.push({range,titles:[name,flags.display],helper:proof === true ? null : proof.range});
      if (cases.length > 1024) throw new Error('Kotlin case limit');
    }
    // A nested test cannot borrow a helper from an enclosing instance.
    for (const name of env.names.keys()) env.names.set(name,null);
    for (const m of members) if (m.type === 'class_declaration') suite(m,env,depth+1);
  }
  for (const n of code(root)) suite(n,file,0);
  return cases;
}

// Kotlin declarations are package members, not file exports. Keep only plain
// facts: both lookup directions must see the same bounded set of declarations.
export async function kotlinContractIndex(lines, rel, target = false, tests = null) {
  if (lines.length > 65536) return null;
  // This grammar predates fun interfaces and can lose an entire class to
  // a missing virtual semicolon after an inline object. Keep offsets
  // identical; evidence always comes from the unmodified snapshot.
  const parseLines = tests ? lines : lines.map(line => {
    const s = line.replace(/\bfun(?=[ \t]+interface\b)/g,'   ');
    return /\bobject\b/.test(s) ? s.replace(/}[ \t](?=[ \t]*}[ \t]*$)/,'};') : s;
  });
  const text = parseLines.join('\n');
  if (text.length > 1024*1024) return null;
  const parsed = await parseSource(text, rel);
  if (!parsed) return null;
  try {
    const root = parsed.tree.rootNode;
    if (root.type !== 'source_file') return null;
    const child = (n,...types) => n && findDirectChildByTypes(n,types);
    const first = n => n.startPosition.row + 1;
    const last = n => n.endPosition.row + Number(n.endPosition.column > 0);
    const id = n => n && !n.hasError && n.endIndex-n.startIndex <= 128 &&
      ['simple_identifier','type_identifier'].includes(n.type) && /^[_\p{ID_Start}][_\p{ID_Continue}]*$/u.test(n.text) ? n.text : '';
    const nameOf = n => id(child(n,'simple_identifier','type_identifier'));
    const qualified = n => {
      if (!n || n.hasError || n.endIndex-n.startIndex > 512) return '';
      const parts = n.namedChildren.filter(c => c.type !== 'type_arguments').map(id);
      return parts.every(Boolean) ? parts.join('.') : '';
    };
    const userType = n => n?.type === 'user_type' ? qualified(n) :
      n?.type === 'nullable_type' ? qualified(child(n,'user_type')) : '';
    // Keep simple invariant arguments for extension checks only. An empty
    // argument is unprovable (star, variance, nested generic), not a wildcard.
    function typeArgs(n) {
      const args = child(n?.type==='nullable_type' ? child(n,'user_type') : n,'type_arguments');
      if (!args) return;
      if (args.namedChildCount>8 || args.endIndex-args.startIndex>512) return [''];
      return args.namedChildren.map(p=>{
        const type = p.firstNamedChild;
        return type?.type==='user_type' && !child(type,'type_arguments') ? qualified(type) : '';
      });
    }
    const modifier = (n,word) => child(n,'modifiers')?.namedChildren.some(c =>
      c.type.endsWith('_modifier') && c.endIndex-c.startIndex < 16 && c.text === word);
    const hidden = n => modifier(n,'private') || modifier(n,'protected');
    const typeDecl = n => n.type === 'class_declaration' || n.type === 'object_declaration';
    const fn = n => n.type === 'function_declaration';
    const pkg = qualified(child(child(root,'package_header'),'identifier'));
    const imports = new Map(), stars = new Set(), renamed = new Set(), conflicts = new Map();
    const declarations = [], calls = [], uses = [], scopesByName = [];
    if (!pkg && child(root,'package_header')) return null;
    // Kotlin permits blank lines between imports; WASM can emit distinct lists.
    const lists = tests ? root.namedChildren.filter(n=>n.type==='import_list') : [child(root,'import_list')];
    for (const list of lists) for (const h of list?.namedChildren ?? []) {
      if (h.type !== 'import_header') continue;
      const full = qualified(child(h,'identifier')), alias = child(h,'import_alias');
      const local = alias ? nameOf(alias) : full.split('.').at(-1);
      if (!full || !local) return null;
      if (child(h,'wildcard_import')) {
        if (stars.add(full).size > 32) return null;
      } else if (imports.has(local) && imports.get(local) !== full) {
        if (!conflicts.has(local)) conflicts.set(local,new Set([imports.get(local)]));
        conflicts.get(local).add(full);
        if (conflicts.get(local).size > 32) return null;
        imports.set(local,null);
      } else if (imports.set(local,full).size > 512) return null;
      if (alias) renamed.add(full);
    }
    if (tests) return kotlinTestCases(root,tests,{
      child,span,modifier,hidden,qualified,pkg,imports,stars,renamed,conflicts,pathParts,ungroup,damaged:damagedKotlin,
    });

    // Source excerpts must be independent physical lines, even for a one-line AST.
    function span(n, end = n.endPosition, max = 12) {
      const a = n.startPosition, b = end.row - Number(!end.column);
      if (b < a.row || b-a.row >= max || parseLines[a.row].slice(0,a.column).trim()) return null;
      // Let the parser delimit nested block comments. A semicolon is not
      // permission to include another statement on the same line.
      const line = lines[b];
      let semicolon = false, comments = 0;
      for (let i=end.column || line.length;i<line.length;) {
        if (/\s/.test(line[i])) { i++; continue; }
        if (line[i]===';' && !semicolon) { semicolon = true; i++; continue; }
        if (line.startsWith('//',i)) break;
        if (!line.startsWith('/*',i) || ++comments>8) return null;
        const c = root.descendantForPosition({row:b,column:i});
        if (c?.type!=='multiline_comment' || c.startPosition.column!==i || c.endPosition.row!==b || c.endPosition.column<=i) return null;
        i = c.endPosition.column;
      }
      return [a.row+1,b+1];
    }
    function literalProperty(n) {
      if (n.type !== 'property_declaration' || !nameOf(child(n,'variable_declaration'))) return false;
      const value = n.lastChild;
      if (value?.previousSibling?.type !== '=') return false;
      if (value.type === 'string_literal') return !value.namedChildren.some(c=>c.type.startsWith('interpolated_'));
      return ['integer_literal','long_literal','real_literal','hex_literal','bin_literal',
        'boolean_literal','character_literal','null'].includes(value.type);
    }
    function header(n, sealed) {
      const body = child(n,'function_body','class_body','enum_class_body');
      if (n.type === 'enum_entry' && !body && n.nextSibling?.type === ',' && first(n.nextSibling)===last(n)) {
        return span(n,n.nextSibling.endPosition);
      }
      if (!body) return span(n);
      if ((sealed || body.type === 'enum_class_body') && body.namedChildren.every(c =>
          c.type.endsWith('_comment') || !child(c,'class_body') &&
          (c.type === 'enum_entry' || typeDecl(c) && !hidden(c) && bases(c).includes(nameOf(n))))) {
        const all = span(n);
        if (all) return all;
      }
      // An annotation can occupy its own line. The entire function from
      // the fun keyword (not merely its body) must still fit on one line.
      const start = fn(n) ? n.children.find(c=>c.type==='fun') ?? n : n;
      if (first(start) === last(n)) {
        if (lines[last(n)-1].length > 240) return null;
        if (fn(n)) return child(body,'statements')?.namedChildCount > 1 ? null : span(n);
        const member = body.firstNamedChild;
        if (!member) return span(n);
        if (body.namedChildCount !== 1 || hidden(member)) return null;
        return fn(member) || literalProperty(member) ? span(n) : null;
      }
      if (body.firstChild?.type === '{') {
        const head = span(n,body.firstChild.endPosition);
        if (head) return head;
      }
      if (body.previousSibling && first(body) > last(body.previousSibling)) return span(n,body.previousSibling.endPosition);
      if (body.firstChild?.type === '=' && body.firstNamedChild && first(body.firstNamedChild)>first(body)) {
        return span(n,body.firstChild.endPosition);
      }
      return null;
    }
    function site(n,end) {
      let p = n.parent;
      if (['property_declaration','assignment','jump_expression'].includes(p?.type)) {
        n = p; p = n.parent;
      }
      if (p?.type === 'function_body' && p.firstChild?.type === '=' && fn(p.parent)) return span(p.parent,end);
      if (p?.type === 'statements' && p.namedChildCount === 1 && p.parent?.type === 'secondary_constructor' &&
          first(p.parent) === last(p.parent) && lines[first(n)-1].length <= 240) return span(p.parent,end);
      if (p?.type === 'statements' && p.namedChildCount === 1 && p.parent?.type === 'function_body' &&
          first(p.parent) === last(p.parent) && fn(p.parent.parent)) return span(p.parent.parent,end);
      if (['statements','source_file','class_body','control_structure_body'].includes(p?.type)) return span(n,end);
      return null;
    }
    const bases = n => n.namedChildren.filter(c=>c.type==='delegation_specifier')
      .map(c=>userType(child(child(c,'constructor_invocation') || c,'user_type'))).filter(Boolean);
    const concrete = n => n.type==='class_declaration' && !n.children.some(c=>c.type==='interface') &&
      !hidden(child(n,'primary_constructor')) && !modifier(n,'abstract') && !modifier(n,'sealed') &&
      !modifier(n,'inner') && !child(n,'enum_class_body');
    function declare(n, owner = null, companion = '') {
      const entry = n.type === 'enum_entry', isType = typeDecl(n) || entry, isFun = fn(n);
      const ident = child(n.type === 'property_declaration' ? child(n,'variable_declaration') : n,
        'simple_identifier','type_identifier');
      const name = id(ident);
      if (!name) return;
      const sealed = isType && modifier(n,'sealed');
      const base = isFun && ident.previousSibling?.type === '.' && ident.previousSibling.previousNamedSibling;
      const receiver = base ? userType(base) || '?' : '';
      const d = {name, owner, companion, receiver, isType, isFun, sealed, entry, line:first(ident), at:ident.startIndex,
        private:!!(owner?.private || hidden(n)), range:isFun || isType ? header(n,sealed) : null};
      if (base) {
        d.args = typeArgs(base);
        if (d.args && child(n,'type_parameters')) {
          const params = new Set(child(n,'type_parameters').namedChildren.map(nameOf));
          d.args = d.args.map(arg=>params.has(arg.split('.')[0]) ? '' : arg);
        }
      }
      if (n.type === 'property_declaration') d.property = true;
      declarations.push(d);
      if (!isType) return;
      const body = child(n,'class_body','enum_class_body');
      d.enumeration = body?.type === 'enum_class_body';
      if ((sealed || d.enumeration) && body) d.head = span(n,body.firstChild.endPosition);
      d.data = n.type === 'class_declaration' && modifier(n,'data');
      d.construct = concrete(n);
      // B2 checks callable constructors; C2's independent shape fact remains unchanged.
      if (target && n.type === 'class_declaration' && body?.type !== 'enum_class_body' &&
          !n.children.some(c=>c.type==='interface' || c.type==='enum') &&
          !['enum','annotation','inner','abstract','sealed'].some(word=>modifier(n,word))) {
        const primary = child(n,'primary_constructor');
        const secondary = body?.namedChildren.filter(c=>c.type==='secondary_constructor') ?? [];
        d.testConstructor = (primary ? !hidden(primary) : !secondary.length) || secondary.some(c=>!hidden(c));
      }
      const params = child(n,'type_parameters')?.namedChildren;
      if (params?.every(p=>p.type==='type_parameter' && !child(p,'type_parameter_modifiers'))) d.invariant = params.length;
      d.bases = bases(n);
      d.nested = new Set();
      d.members = new Set();
      for (const c of body?.namedChildren ?? []) {
        if (typeDecl(c)) d.nested.add(nameOf(c));
        // One nested type plus its object/companion methods, not a type graph.
        if (!owner && (typeDecl(c) || c.type === 'enum_entry') && !hidden(c)) declare(c,d);
        if (fn(c)) {
          d.members.add(nameOf(c));
          if (n.type === 'object_declaration') declare(c,d);
        }
        if (c.type === 'companion_object' && !hidden(c)) {
          for (const m of child(c,'class_body')?.namedChildren ?? []) {
            if (fn(m)) declare(m,d,nameOf(c) || 'Companion');
          }
        }
      }
    }
    if (damagedKotlin(root)) return null;
    for (const n of root.namedChildren) {
      if (fn(n) || typeDecl(n) || ['property_declaration','type_alias'].includes(n.type)) declare(n);
    }
    if (declarations.length > 1024) return null;
    const scopes = [];
    function lookup(name) {
      for (let i=scopes.length-1;i>=0;i--) if (scopes[i].has(name)) return scopes[i].get(name);
    }
    // A type parameter or a nested class hides the package type. A local
    // value alone hides a constructor call, not a type annotation.
    const typeVisible = name => name && lookup(':'+name.split('.')[0]) === undefined;
    function bindType(scope,name) {
      scope.set(':'+name,null);
      scope.set(name,null);
    }
    function ungroup(expr) {
      while (expr?.type === 'parenthesized_expression') {
        expr = expr.namedChildren.find(c=>!c.type.endsWith('_comment'));
      }
      return expr;
    }
    function receiverArgs(n) {
      return typeArgs(n)?.map(arg=>typeVisible(arg) ? arg : '');
    }
    function inferredValue(expr) {
      expr = ungroup(expr);
      // A property read needs a separate type-test witness, never a guessed constructor.
      if (expr?.type === 'navigation_expression' && pathParts(expr).length) return {ctor:''};
      if (expr?.type !== 'call_expression') return null;
      const parts = pathParts(expr.firstNamedChild);
      // A scoped call can still yield a when subject, but cannot prove a constructor.
      return {ctor:parts.length && lookup(parts[0]) === undefined ? parts.join('.') : '',
        args:receiverArgs(child(expr,'call_suffix'))};
    }
    function bind(scope,n) {
      if (!n) return;
      if (n.type === 'multi_variable_declaration') {
        for (const c of n.namedChildren) bind(scope,c);
        return;
      }
      const name = nameOf(n);
      const annotation = navKotlinTypeAfter(child(n,'simple_identifier')), type = userType(annotation);
      if (!name) return;
      let binding = typeVisible(type) ? {type,args:receiverArgs(annotation)} : null;
      // Keep inference separate from annotations until the package index can
      // prove that a direct initializer names a unique concrete constructor.
      if (!type && n.type === 'variable_declaration' && n.parent?.type === 'property_declaration' &&
          !n.children.some(c=>c.type===':') && child(n.parent,'binding_pattern_kind')?.text === 'val' &&
          n.nextSibling?.type === '=') {
        binding = inferredValue(navKotlinTypeAfter(n));
      }
      scope.set(name,binding);
    }
    // Prebind siblings for forward references. Only a unique property may
    // step aside, and only while resolving its own initializer (not accessors).
    function bindProperties(scope,body) {
      const properties = body.namedChildren.filter(c=>c.type==='property_declaration')
        .map(c=>child(c,'variable_declaration','multi_variable_declaration'));
      const blocked = new Set(), inputs = new Map();
      for (const p of properties) {
        const name = nameOf(p);
        if (!name) continue;
        if (scope.has(name)) blocked.add(name);
        scope.set(name,null);
      }
      for (const p of properties) {
        const name = nameOf(p);
        if (name && !blocked.has(name) && p.nextSibling?.type==='=') {
          const expr = navKotlinTypeAfter(p);
          if (expr) {
            inputs.set(p.parent.startIndex,{name,id:expr.id});
            scope.delete(name);
          }
        }
        bind(scope,p);
      }
      return inputs;
    }
    function pathParts(n) {
      const parts = [];
      while (n?.type === 'navigation_expression' && parts.length < 8) {
        const suffix = n.lastNamedChild;
        if (suffix?.type !== 'navigation_suffix') return [];
        parts.unshift(nameOf(suffix));
        n = n.firstNamedChild;
      }
      parts.unshift(id(n));
      return parts.every(Boolean) ? parts : [];
    }
    function whenSite(n) {
      const subject = child(n,'when_subject');
      const variable = child(subject,'variable_declaration');
      const annotation = userType(child(variable,'user_type','nullable_type'));
      const expr = ungroup(subject?.namedChildren.find(c=>!c.type.endsWith('_comment'))), name = id(expr);
      const bound = variable ? annotation || inferredValue(navKotlinTypeAfter(variable)) :
        name ? lookup(name) : inferredValue(expr);
      if (variable) {
        bind(scopes.at(-1),variable);
        if (!annotation && variable.children.some(c=>c.type===':')) return;
      }
      let receiver = variable ? annotation : bound?.type ?? '';
      if (name && bound===null) return;
      const branches = [], checked = [];
      for (const entry of n.namedChildren) {
        if (entry.type !== 'when_entry' || entry.firstChild?.type === 'else') continue;
        const conditions = entry.namedChildren.filter(c=>c.type==='when_condition').map(c=>{
          const expr = c.firstNamedChild;
          if (!subject) {
            if (expr?.type!=='check_expression' || expr.child(1)?.type!=='is') return '';
            const lhs = lookup(id(expr.firstNamedChild))?.type;
            if (!lhs || (receiver && receiver!==lhs)) return '';
            receiver = lhs;
          } else if (expr?.type !== 'type_test') {
            const parts = pathParts(expr);
            if (!parts.length || lookup(parts[0])!==undefined) return '';
            const name = parts.join('.');
            if (target) uses.push({name,line:last(expr),at:expr.startIndex,variant:true});
            return name;
          }
          const type = userType(child(expr,'user_type'));
          if (!typeVisible(type) || expr.firstChild?.type==='!is') return '';
          checked.push(type);
          return type;
        });
        branches.push({conditions,range:span(entry)});
      }
      if (branches.length && (receiver ? typeVisible(receiver) : checked.length)) {
        const brace = n.children.find(c=>c.type==='{');
        calls.push({at:n.startIndex,receiver,initializer:bound?.ctor,checked,branches,range:site(n),
          head:brace && site(n,brace.endPosition)});
      }
    }
    let nodes = 0;
    function walk(n,depth,memberPath=true,input) {
      if (++nodes > 60000 || depth > 96 || calls.length > 2048 || uses.length > 2048) throw new Error('Kotlin fact limit');
      const t = n.type;
      if (['annotation','string_literal','import_list','package_header','modifiers','line_comment','multiline_comment'].includes(t)) return;
      if (target && (fn(n) || typeDecl(n) || t === 'property_declaration')) {
        const ident = child(t === 'property_declaration' ? child(n,'variable_declaration') : n,
          'simple_identifier','type_identifier');
        if (id(ident)) scopesByName.push({name:id(ident),line:first(ident),start:n.startIndex,end:n.endIndex,
          kind:t.replace(/_declaration$/,''),startLine:first(n),endLine:n.endPosition.row+1,depth,memberPath});
      }
      if (target && t === 'user_type') {
        const type = userType(n);
        if (typeVisible(type)) uses.push({name:type,line:first(n),at:n.startIndex});
      }
      if (t === 'call_expression') {
        const parts = pathParts(n.firstNamedChild);
        if (parts.length) {
          const binding = lookup(parts[0]);
          const receiver = binding?.ctor ?? binding?.type ?? binding;
          const full = n.parent?.type === 'call_expression' && n.parent.firstNamedChild?.id === n.id ? n.parent : n;
          calls.push({at:n.startIndex, parts, receiver, args:binding?.args, inferred:!!binding?.ctor, range:site(full)});
          if (target && receiver === undefined) {
            const callee = n.firstNamedChild;
            uses.push({name:parts.join('.'),line:last(callee),at:callee.startIndex,construct:true});
          }
        }
      }
      let inputs;
      const push = fn(n) || typeDecl(n) || ['statements','lambda_literal','class_body','for_statement','secondary_constructor',
        'catch_block','when_expression','source_file','anonymous_function'].includes(t);
      if (push) {
        const scope = new Map();
        scopes.push(scope);
        for (const p of child(n,'type_parameters')?.namedChildren ?? []) {
          if (p.type === 'type_parameter') bindType(scope,nameOf(p));
        }
        if (t === 'class_body') for (const c of n.namedChildren) {
          if (typeDecl(c)) bindType(scope,nameOf(c));
          if (fn(c)) scope.set(nameOf(c),null);
        }
        const params = child(n,'function_value_parameters','lambda_parameters','primary_constructor');
        if (t==='lambda_literal' && !params && !n.children.some(c=>c.type==='->')) scope.set('it',null);
        for (const p of params?.namedChildren ?? []) {
          if (['parameter','class_parameter','variable_declaration','multi_variable_declaration'].includes(p.type)) bind(scope,p);
        }
        if (t === 'catch_block') scope.set(nameOf(n),null);
        if (t === 'when_expression' && !child(n,'when_subject')) whenSite(n);
        if (t === 'class_body' || t === 'source_file') inputs = bindProperties(scope,n);
      }
      const members = memberPath && (typeDecl(n) ||
        ['source_file','class_body','enum_class_body','companion_object'].includes(t));
      for (const c of n.namedChildren) {
        if (t === 'statements' && typeDecl(c)) bindType(scopes.at(-1),nameOf(c));
        if (t === 'statements' && fn(c)) scopes.at(-1).set(nameOf(c),null);
        // The iterable and when subject are evaluated outside the new binding.
        if (t === 'for_statement' && c.type === 'control_structure_body') {
          bind(scopes.at(-1),child(n,'variable_declaration','multi_variable_declaration'));
        }
        if (input && c.id===input.id) {
          const scope = scopes.at(-1), saved = scope.get(input.name);
          scope.delete(input.name);
          walk(c,depth+1,members);
          scope.set(input.name,saved);
        } else walk(c,depth+1,members,inputs?.get(c.startIndex));
        if (t === 'when_expression' && c.type === 'when_subject') whenSite(n);
        // A local val is not in scope in its own initializer.
        if (t === 'statements' && c.type === 'property_declaration') {
          bind(scopes.at(-1),child(c,'variable_declaration','multi_variable_declaration'));
        }
      }
      if (push) scopes.pop();
    }
    walk(root,0);
    return {pkg,imports,stars,renamed,conflicts,declarations,uses,calls,scopesByName};
  } finally {
    parsed.tree.delete();
  }
}

// Keep a small set of source facts, never SyntaxNodes or executable module values.
// A null binding blocks lookup through a shadowed name, even if it cannot be traced.
export async function sourceContractIndex(lines, rel, redacted = new Set()) {
  const parsed = await parseSource(lines.join('\n'), rel);
  if (!parsed) return null;
  try {
    const root = parsed.tree.rootNode;
    // A masked fixture may invalidate a separate top-level statement. Do not
    // recover through the damaged declaration to manufacture a binding.
    if (root.hasError && (!redacted.size || root.namedChildren.some(n => n.hasError &&
        !lines.slice(n.startPosition.row,n.endPosition.row+1).some((_,i) => redacted.has(n.startPosition.row+i+1))))) return null;
    const scope = (parent, owner = parent?.owner) => ({ parent, owner, names: new Map() });
    const top = scope(null), exports = new Map(), calls = [], writes = [], invalid = [];
    const cjs = new Map();
    const field = (node, name) => node?.childForFieldName(name);
    const children = node => node?.namedChildren.filter(c => c.type !== 'comment') || [];
    const fnTypes = new Set(['function_declaration','function_expression','arrow_function','method_definition']);
    const ident = node => node?.type === 'identifier' ? node.text : null;
    const property = n => n?.type === 'property_identifier' ? n.text : null;
    const literal = n => n?.type === 'string' && !n.text.includes('\\') ? n.text.slice(1,-1) : null;
    const memberName = n => property(field(n, 'property')) || literal(field(n, 'index'));
    function span(n, limit = 12, body = null) {
      if (!n) return null;
      const a = n.startPosition, b = n.endPosition;
      if (lines[a.row].slice(0, a.column).trim()) return null;
      if (body && a.row !== b.row) {
        const { row, column } = body.startPosition;
        if (body.type === 'statement_block' && !lines[row].slice(column + 1).trim()) {
          return row - a.row < limit ? [a.row + 1, row + 1] : null;
        }
        if (row > a.row && row - a.row <= limit && !lines[row].slice(0, column).trim() &&
            /(?:=>|\))\s*$/.test(lines[row - 1])) return [a.row + 1, row];
        return null;
      }
      if (body && (lines[a.row].length > 220 ||
          body.type === 'statement_block' && children(body).length > 1)) return null;
      const tail = lines[b.row].slice(b.column).trimStart();
      if (b.row - a.row >= limit || (tail && !tail.startsWith('//'))) return null;
      return [a.row + 1, b.row + 1];
    }
    function statement(n) {
      for (let i=0; n && i<16; i++, n=n.parent) {
        if (n.type === 'statement_block' || n.type === 'sequence_expression') return null;
        if (fnTypes.has(n.type) && !(n.type === 'arrow_function' && n.parent?.type === 'variable_declarator' &&
            field(n,'body')?.type !== 'statement_block')) return null;
        if (['return_statement','expression_statement','lexical_declaration','variable_declaration'].includes(n.type)) {
          if (['lexical_declaration','variable_declaration'].includes(n.type) &&
              children(n).filter(c => c.type === 'variable_declarator').length !== 1) return null;
          const fn = n.parent?.parent;
          if (n.parent?.type === 'statement_block' && n.parent.namedChildCount === 1 &&
              fnTypes.has(fn?.type) && fn.startPosition.row === fn.endPosition.row) {
            if (fn.type === 'function_declaration') n = fn;
            else if (fn.parent?.type === 'variable_declarator') n = fn.parent.parent;
          }
          if (n.parent?.type === 'export_statement') n = n.parent;
          return span(n);
        }
      }
      return null;
    }
    function unwrap(n) {
      while (n && ['await_expression','parenthesized_expression','as_expression','non_null_expression','satisfies_expression'].includes(n.type)) {
        n = n.firstNamedChild;
      }
      return n;
    }
    function ref(node) {
      const n = unwrap(node);
      if (ident(n)) return { local: n.text };
      const base = ident(field(n, 'object')), member = memberName(n);
      return base && member ? { local: base, member } : null;
    }
    function value(node, env, range, depth = 0) {
      const n = unwrap(node);
      if (!n || depth > 10) return null;
      const site = { env, range, at: n.startIndex };
      const next = child => value(child, env, range, depth + 1);
      if (ident(n) || n.type === 'shorthand_property_identifier') return { ...site, kind:'id', name:n.text };
      if (n.type === 'member_expression' || n.type === 'subscript_expression') {
        const key = memberName(n);
        return key ? { ...site, kind:'get', key, base:next(field(n,'object')) } : null;
      }
      if (n.type === 'call_expression') return { ...site, kind:'call', callee:ref(field(n,'function')) };
      if (n.type === 'new_expression' && ident(field(n,'constructor')) === 'Map' &&
          !children(field(n,'arguments')).length) return { ...site, kind:'map', sets:[] };
      if (n.type !== 'object') return null;
      const fields = new Map();
      for (const item of children(n)) {
        const shorthand = item.type === 'shorthand_property_identifier';
        const key = field(item,'key');
        const name = shorthand ? item.text : property(key) || literal(key);
        if (!name || fields.has(name) || (!shorthand && item.type !== 'pair')) return null;
        fields.set(name, next(shorthand ? item : field(item,'value')));
      }
      return { ...site, kind:'object', fields };
    }
    function declare(env, name, binding) {
      if (name) env.names.set(name, env.names.has(name) ? null : binding);
    }
    function expose(name, local, range, from = null) {
      if (name && local) exports.set(name, exports.has(name) ? null : { local, range, from });
    }
    function imports(n, env) {
      const from = literal(field(n,'source'));
      if (!from || n.children.some(c=>c.type==='type')) return;
      const clause = children(n).find(c=>c.type==='import_clause');
      for (const part of children(clause)) {
        if (ident(part)) declare(env,part.text,{ from, name:'default' });
        if (part.type === 'namespace_import') declare(env,part.lastNamedChild.text,{ from, name:'*' });
        if (part.type === 'named_imports') for (const item of children(part)) {
          if (item.firstChild?.type === 'type') continue;
          const name = ident(field(item,'name'));
          declare(env,ident(field(item,'alias')) || name,{ from, name });
        }
      }
    }
    function pattern(n, env, binding = null) {
      if (!n) return;
      if (ident(n) || n.type === 'shorthand_property_identifier_pattern') return declare(env,n.text,binding);
      if (n.type === 'pair_pattern') {
        const key = field(n,'key'), dest = field(n,'value');
        return pattern(dest, env, binding && ident(dest) ? { ...binding, name:property(key) || literal(key) } : null);
      }
      if (n.type === 'assignment_pattern') return pattern(field(n,'left'),env);
      for (const part of children(n)) {
        const direct = n.type === 'object_pattern' && binding;
        pattern(part, env, direct && part.type === 'shorthand_property_identifier_pattern'
          ? { ...binding, name:part.text } : direct && part.type === 'pair_pattern' ? binding : null);
      }
    }
    function procedure(n, env, depth) {
      const returns = [], inner = scope(env,returns), body = field(n,'body');
      if (n.type==='function_expression') declare(inner,ident(field(n,'name')),null);
      for (const p of children(field(n,'parameters'))) pattern(field(p,'pattern') || p,inner);
      pattern(field(n,'parameter'),inner);
      if (body?.type !== 'statement_block') returns.push(value(body,inner,statement(n.parent)));
      visit(body,inner,returns,depth+1);
      const outer = n.parent?.type === 'export_statement' ? n.parent : n;
      return { returns, range:n.type === 'function_declaration' ? span(outer,10,body) : null };
    }
    function commonJS(n, left, right, depth) {
      const key = /^(?:module\.)?exports\.([A-Za-z_$][\w$]*)$/.exec(left)?.[1];
      if (!key && left !== 'module.exports') return false;
      const register = (name, local, range) => {
        if (!name || !local) return;
        cjs.set(name, left.startsWith('module.') ? 'module' : 'exports');
        expose(name,local,range);
      };
      if (!key && right.type === 'object') {
        const props = children(right);
        for (const item of props) {
          const single = props.length === 1 ? span(n.parent,10) : null;
          if (item.type === 'shorthand_property_identifier') register(item.text, item.text, single);
          if (item.type === 'pair') register(property(field(item,'key')), ident(field(item,'value')), single);
        }
        return false;
      }
      const name = key || 'default', fn = fnTypes.has(right.type);
      const range = span(n.parent, 10, fn ? field(right,'body') : null);
      if (ident(right)) {
        register(name, right.text, range);
        return false;
      }
      const local = Symbol(name);
      const binding = fn ? procedure(right,top,depth) : { expr:value(right,top,range) };
      declare(top,local,{ ...binding, range });
      register(name,local,range);
      return fn;
    }
    function visit(n, env, returns, depth) {
      if (!n || n.hasError && n.type !== 'program') return;
      if (depth > 80) throw new Error('Contract nesting limit');
      const type = n.type;
      if (type === 'import_statement') return imports(n,env);
      if (type === 'export_statement') {
        if (n.children.some(c => c.type === 'type')) return;
        const decl = field(n,'declaration');
        const local = ident(field(decl,'name')) || ident(field(n,'value'));
        if (local) expose(n.children.some(c=>c.type==='default') ? 'default' : local,local,span(n,10,field(decl,'body')));
        const source = field(n,'source'), from = literal(source);
        if (source && !from) return;
        const clause = children(children(n).find(c=>c.type==='export_clause'));
        for (const sp of clause) {
          if (sp.firstChild?.type === 'type') continue;
          const id = ident(field(sp,'name'));
          expose(ident(field(sp,'alias')) || id,id,clause.length === 1 ? span(n,10) : null,from);
        }
      }
      if (fnTypes.has(type)) {
        const fn = procedure(n,env,depth);
        if (type==='function_declaration') declare(env,ident(field(n,'name')),fn);
        return;
      }
      if (type === 'statement_block' || type === 'catch_clause' || type === 'for_statement') {
        env=scope(env);
        pattern(field(n,'parameter'),env);
      }
      if (type === 'for_in_statement') {
        env=scope(env);
        pattern(field(n,'left'),env);
      }
      if (type === 'class_declaration') declare(env,field(n,'name')?.text,null);
      if (type === 'variable_declarator') {
        const id=field(n,'name'), init=unwrap(field(n,'value'));
        const constant=n.parent.firstChild?.type==='const';
        const isFn = fnTypes.has(init?.type);
        const req = memberName(init) ? field(init,'object') : init;
        const args = req?.type === 'call_expression' && ident(field(req,'function')) === 'require'
          ? children(field(req,'arguments')) : [];
        const from = args.length === 1 && literal(args[0]);
        const exp = n.parent.parent, exported = exp.type === 'export_statement';
        if (!constant) {
          let owner = env;
          if (n.parent.type === 'variable_declaration') {
            while (owner.parent && owner.parent.owner === env.owner) owner = owner.parent;
          }
          pattern(id, owner);
        } else if (from) {
          pattern(id,env,{ from, name:memberName(init) || '*', requireScope:env, end:n.endIndex });
        } else if (ident(id)) {
          const range = children(n.parent).length === 1
            ? span(exported ? exp : n.parent, 10, isFn && field(init,'body')) : null;
          const binding = isFn ? procedure(init,env,depth) : { expr:value(init,env,statement(n)) };
          declare(env,id.text,{ ...binding, range, end:n.endIndex });
          if (exported) expose(id.text,id.text,range);
          if (isFn) return;
        } else {
          pattern(id,env);
        }
      }
      if (type === 'return_statement' && returns) {
        const direct = n.parent.type === 'statement_block' && fnTypes.has(n.parent.parent?.type);
        returns.push(direct ? value(children(n)[0],env,statement(n)) : null);
      }
      if (type === 'assignment_expression' || type === 'augmented_assignment_expression' || type === 'update_expression' ||
          (type === 'unary_expression' && n.firstChild?.type === 'delete')) {
        const modified=field(n,'left') || field(n,'argument');
        let base = modified;
        while (field(base,'object')) base = field(base,'object');
        if (ident(base)) invalid.push([env,base.text]);
        else if (base?.type === 'object_pattern' || base?.type === 'array_pattern') {
          const assigned = scope(null);
          pattern(base,assigned);
          for (const name of assigned.names.keys()) invalid.push([env,name]);
        }
        if (env === top && type === 'assignment_expression' && n.parent?.parent?.type === 'program' &&
            commonJS(n,modified.text,field(n,'right'),depth)) return;
      }
      if (type === 'call_expression') {
        const callee=ref(field(n,'function')), range=statement(n);
        if (callee) {
          const args=children(field(n,'arguments'));
          if (callee.local === 'Object' && ['assign','defineProperty','defineProperties'].includes(callee.member)) {
            const target = ident(args[0]);
            if (target) invalid.push([env,target]);
          }
          if (['set','delete','clear'].includes(callee.member)) {
            const write = callee.member === 'set' && args.length === 2 && range ? value(args[1],env,range) : null;
            writes.push([env,callee.local,write]);
          }
          // Retain the call even when its line cannot be shared. It must not
          // re-enter the bundle as a full automatic dependency.
          calls.push({ env, callee, range, at:n.startIndex,
            args:range ? args.slice(0,16).map(a=>value(a,env,range)) : [] });
        }
      }
      for (const child of children(n)) visit(child,env,returns,depth+1);
    }
    visit(root,top,null,0);
    for (const [name, local] of cjs) {
      if (top.names.has(local)) exports.delete(name);
    }
    // Resolve writes after all declarations are known, including lexical
    // shadows. A mutation through `const b = a` invalidates a as well.
    function origin(env, name) {
      for (let i = 0; i < 32; i++) {
        const owner = contractScope(env,name);
        if (!owner) return null;
        const expr = owner.names.get(name)?.expr;
        if (expr?.kind !== 'id') return { owner, name, expr };
        env = expr.env;
        name = expr.name;
      }
      return null;
    }
    for (const [env, name] of invalid) {
      const root = origin(env,name);
      if (root) root.owner.names.set(root.name,null);
    }
    for (const [env,name,write] of writes) {
      const map = origin(env,name)?.expr;
      if (map?.kind === 'map' && !contractScope(map.env,'Map')) {
        map.sets.push(map.env.owner === env.owner && write?.at > map.at ? write : null);
      }
    }
    return { top, exports, calls };
  } finally {
    parsed.tree.delete();
  }
}

export function contractScope(env, name) {
  for (let s=env; s; s=s.parent) if (s.names.has(name)) return s;
  return null;
}

// Resolve each use in its lexical scope. A local declaration blocks the outer
// binding even when its initializer is not an import we understand.
function testScopes(root) {
  const scopes = new Map();
  const blocks = new Set(['statement_block', 'for_statement', 'for_in_statement', 'catch_clause', 'switch_body']);
  const field = (n, key) => n?.childForFieldName(key);
  function owner(n, hoist = false) {
    while (n.id !== root.id && !FUNCTION_OWNER_TYPES.has(n.type) && (hoist || !blocks.has(n.type))) n = n.parent;
    return n;
  }
  function bind(scope, pat, decl, key = null) {
    if (!pat) return;
    if (['identifier','shorthand_property_identifier_pattern','type_identifier'].includes(pat.type)) {
      if (!scopes.has(scope.id)) scopes.set(scope.id, new Map());
      const names = scopes.get(scope.id);
      names.set(pat.text, names.has(pat.text) || !decl ? null : { decl, key });
    } else if (pat.type === 'pair_pattern') {
      const prop = field(pat, 'key');
      bind(scope, field(pat, 'value'), prop.type === 'property_identifier' ? decl : null, prop.text);
    } else if (pat.type === 'assignment_pattern' || pat.type === 'object_assignment_pattern') {
      bind(scope, field(pat, 'left'), decl, key);
    } else if (['object_pattern','array_pattern','rest_pattern'].includes(pat.type)) {
      for (const part of pat.namedChildren) {
        const direct = pat.type === 'object_pattern' && !key && decl;
        const short = part.type === 'shorthand_property_identifier_pattern' ? part : field(part, 'left');
        bind(scope, part, direct || null, short?.text);
      }
    }
  }
  const types = ['variable_declarator','class_declaration','catch_clause','for_in_statement',
    'function_declaration','arrow_function','function_expression','method_definition'];
  for (const n of root.descendantsOfType(types)) {
    const name = field(n,'name');
    if (n.type === 'variable_declarator') {
      bind(owner(n.parent, n.parent.type === 'variable_declaration'), name, n);
    } else if (n.type === 'for_in_statement') {
      bind(n, field(n, 'left'));
    } else {
      if (n.type === 'function_declaration' || n.type === 'class_declaration') bind(owner(n.parent), name, n);
      if (n.type === 'function_expression') bind(n, name);
      bind(n, field(n, 'parameter'));
      for (const p of field(n, 'parameters')?.namedChildren || []) bind(n, field(p, 'pattern') || p);
    }
  }
  function lookup(n, name) {
    for (; n; n = n.parent) {
      const names = scopes.get(n.id);
      if (names?.has(name)) return names.get(name);
    }
  }
  return { lookup, owner, top: scopes.get(root.id) || new Map() };
}

// Resolve the exported names that intersect a manual slice. An explicit symbol is
// stricter than its padded display range; an internal slice may have no public name.
export async function contractExports(source, filePath, ranges, symbols, wrappers = null) {
  const names = new Set(symbols);
  const parsed = await parseSource(normalizeToLf(source), filePath);
  if (!parsed) return names;
  try {
    const declarations = new Map();
    const visible = node => {
      const start = node.startPosition.row + 1, end = node.endPosition.row + 1;
      return ranges.some(([a, b]) => start <= b && end >= a);
    };
    const statements = parsed.tree.rootNode.namedChildren;
    for (const stmt of statements) {
      const decl = stmt.childForFieldName('declaration') || stmt;
      const name = decl.childForFieldName('name');
      if (name) declarations.set(name.text, stmt);
      for (const part of decl.namedChildren) {
        if (part.type === 'variable_declarator') declarations.set(part.childForFieldName('name').text, part);
      }
    }
    const candidates = [];
    function add(local, exported, node) {
      const matches = symbols ? symbols.has(local) || symbols.has(exported)
        : visible(node) || (declarations.has(local) && visible(declarations.get(local)));
      if (matches) names.add(exported);
      else if (wrappers && !symbols) candidates.push([local, exported, node]);
    }
    for (const stmt of statements) {
      if (stmt.type === 'export_statement') {
        const decl = stmt.childForFieldName('declaration');
        const name = decl?.childForFieldName('name')?.text || stmt.childForFieldName('value')?.text;
        if (stmt.children.some(c => c.type === 'default')) add(name, 'default', stmt);
        else if (name) add(name, name, stmt);
        for (const part of decl?.namedChildren || []) {
          if (part.type !== 'variable_declarator') continue;
          const local = part.childForFieldName('name').text;
          add(local, local, part);
        }
        const clause = stmt.namedChildren.find(c => c.type === 'export_clause');
        for (const item of clause?.namedChildren || []) {
          const local = item.childForFieldName('name')?.text;
          if (local) add(local, item.childForFieldName('alias')?.text || local, item);
        }
      } else if (stmt.firstNamedChild?.type === 'assignment_expression') {
        const expr = stmt.firstNamedChild, right = expr.childForFieldName('right');
        const out = /^(?:module\.exports|exports)(?:\.([\w$]+))?$/.exec(expr.childForFieldName('left').text);
        if (!out) continue;
        if (right.type === 'object' && !out[1]) {
          for (const item of right.namedChildren) {
            if (item.type === 'shorthand_property_identifier') add(item.text, item.text, item);
            if (item.type === 'pair') add(item.childForFieldName('value').text, item.childForFieldName('key').text, item);
          }
        } else add(right.childForFieldName('name')?.text || right.text, out[1] || 'default', stmt);
      }
    }
    if (!names.size && candidates.length && !parsed.tree.rootNode.hasError) {
      const { lookup, owner, top } = testScopes(parsed.tree.rootNode);
      const callable = n => n?.type === 'variable_declarator' ? n.childForFieldName('value') : n;
      const internal = new Set();
      for (const [name, binding] of top) {
        const fn = callable(binding?.decl);
        if (fn && FUNCTION_OWNER_TYPES.has(fn.type) && visible(binding.decl)) internal.add(name);
      }
      // A wrapper is weaker evidence than a selected export. Follow one
      // direct call only, never a nested callback or a shadowed identifier.
      const hits = new Map();
      for (const [local, exported, node] of candidates) {
        if (!internal.size) break;
        if (node.type === 'export_specifier' && node.parent.parent.childForFieldName('source')) continue;
        const value = node.firstNamedChild?.childForFieldName('right') || node.childForFieldName('value');
        const fn = value && value.type !== 'identifier' ? value : callable(top.get(local)?.decl);
        if (!fn || !FUNCTION_OWNER_TYPES.has(fn.type)) continue;
        if (!hits.has(fn.id)) hits.set(fn.id, fn.descendantsOfType('call_expression').some(call => {
          const callee = call.childForFieldName('function');
          return callee?.type === 'identifier' && internal.has(callee.text) &&
            lookup(call, callee.text) === top.get(callee.text) && owner(call, true).id === fn.id;
        }));
        if (hits.get(fn.id)) wrappers.add(exported);
      }
    }
    return names;
  } finally {
    parsed.tree.delete();
  }
}

// Redaction can remove the quotes and commas between PEM array elements.
// Rejoin only known masked rows for parsing. The emitted lines never change.
function maskedTestSource(text, masked) {
  const rows = text.split('\n');
  for (let i = 0; i < rows.length; i++) {
    if (!masked.has(i + 1)) continue;
    const open = /(['"])\[REDACTED_PRIVATE_KEY\]$/.exec(rows[i]);
    if (!open) continue;
    let j = i + 1;
    while (masked.has(j + 1) && /^\[REDACTED_PRIVATE_KEY_LINE\]$/.test(rows[j])) j++;
    if (!masked.has(j + 1)) continue;
    const close = /^\[REDACTED_PRIVATE_KEY_LINE\](?:\\[rn])*(["'`])/.exec(rows[j]);
    const continued = /^\[REDACTED_PRIVATE_KEY_LINE\](?:\\[rn])*\\$/.test(rows[j]);
    if (!close && !continued) continue;
    rows[i] += open[1] + ' +';
    rows.fill('', i + 1, j);
    rows[j] = (close?.[1] || open[1]) + rows[j];
    i = j;
  }
  return rows.join('\n');
}

// Collect data, not live tree nodes. Only descend into suites, never into fixture strings
// or arbitrary callbacks that happen to contain a test-shaped call.
export async function extractTestContracts(source, filePath, redactedLines) {
  const text = normalizeToLf(source);
  const masked = new Set(redactedLines);
  let parsed = await parseSource(text, filePath);
  if (masked.size && parsed?.tree.rootNode.hasError) {
    const repaired = maskedTestSource(text, masked);
    if (repaired !== text) {
      parsed.tree.delete();
      parsed = await parseSource(repaired, filePath);
    }
  }
  if (!parsed) return null;
  try {
    const root = parsed.tree.rootNode;
    // A masked multiline fixture can break another test's syntax. Accept only
    // errors confined to masked rows, never the damaged test or helper itself.
    if (root.hasError) {
      const pending = [root];
      if (!masked.size) return null;
      while (pending.length) {
        const node = pending.pop();
        if (node.isMissing || node.type === 'ERROR') {
          for (let i = node.startPosition.row; i <= node.endPosition.row; i++) if (!masked.has(i + 1)) return null;
        } else {
          for (const child of node.children) if (child.hasError || child.isMissing) pending.push(child);
        }
      }
    }
    const lines = text.split('\n');
    const imports = [], cases = [];
    const field = (n, name) => n?.childForFieldName(name);
    const callback = n => n?.type === 'arrow_function' || n?.type === 'function_expression';
    const literal = n => n?.type === 'string' ||
      (n?.type === 'template_string' && !n.namedChildren.some(c => c.type === 'template_substitution'));
    function unwrap(n) {
      while (n && ['await_expression', 'as_expression', 'non_null_expression', 'parenthesized_expression'].includes(n.type)) {
        n = n.firstNamedChild;
      }
      return n;
    }
    function span(n, limit) {
      const a = n.startPosition, b = n.endPosition;
      if (b.row - a.row >= limit || lines[a.row].slice(0, a.column).trim()) return null;
      const tail = lines[b.row].slice(b.column).trimStart();
      if (tail && !tail.startsWith('//')) return null;
      return [a.row + 1, b.row + 1];
    }
    const { lookup, top } = testScopes(root);
    const esm = new Map(), resolved = new Map();
    function required(binding, follow = true) {
      const { decl, key } = binding || {};
      if (decl?.type !== 'variable_declarator' || decl.hasError) return;
      let value = unwrap(field(decl, 'value')), property;
      if (follow && key && value?.type === 'identifier') {
        const base = lookup(decl, value.text);
        if (base?.decl.parent.firstChild?.type !== 'const' || base.decl.endIndex > decl.startIndex) return;
        const ns = required(base, false);
        if (ns?.name === '*') return { from: ns.from, name: key };
        return;
      }
      if (value?.type === 'member_expression') {
        if (key) return;
        property = field(value, 'property').text;
        value = unwrap(field(value, 'object'));
      }
      if (value?.type !== 'call_expression' || !['require','import'].includes(field(value, 'function')?.text)) return;
      if (field(value, 'function').text === 'require' && (lookup(value, 'require') !== undefined || esm.has('require'))) return;
      const src = field(value, 'arguments')?.firstNamedChild;
      if (!literal(src)) return;
      return { from: stripOuterQuotes(src.text), name: key || property || '*' };
    }
    function resolve(binding) {
      if (!resolved.has(binding)) resolved.set(binding, required(binding));
      return resolved.get(binding);
    }
    function facts(body) {
      const calls = new Set(), evidence = new Set(), uses = [];
      function record(site, name, passed) {
        const [base, member] = name.split('.');
        const binding = lookup(site, base);
        const ref = binding === undefined ? esm.get(base) : resolve(binding);
        if (ref) uses.push({ ...ref, member, passed });
        else if (binding && !member) calls.add(binding.decl.id);
      }
      let assertions = 0, mocks = 0;
      for (const call of body.descendantsOfType(['call_expression', 'new_expression'])) {
        const fn = unwrap(field(call, 'function') || field(call, 'constructor'));
        if (!fn || fn.endIndex - fn.startIndex > 256) continue;
        const name = fn.text.replace(/\?\./g, '.').replace(/\s/g, '');
        record(call, name, false);
        if (/(?:^|\.)(?:mock|spyOn|stub|mockImplementation)(?:\.|$)/.test(name)) mocks++;
        if (!/^(?:assert|expect)(?:\.|\(|$)/.test(name)) continue;
        assertions++;
        for (const arg of field(call, 'arguments')?.namedChildren || []) {
          if (arg.type === 'identifier') record(arg, arg.text, true);
          if (arg.type !== 'regex' && arg.type !== 'string') continue;
          for (const word of arg.text.match(/[a-zA-Z_$][\w$]{4,}/g) || []) evidence.add(word);
        }
      }
      return { calls, uses, evidence, assertions, mocks };
    }
    function bind(src, local, name) {
      if (src?.type === 'string' && local) imports.push({ from: stripOuterQuotes(src.text), local, name });
    }
    for (const stmt of root.namedChildren) {
      if (stmt.hasError) continue;
      if (stmt.type === 'import_statement') {
        if (stmt.children.some(c => c.type === 'type')) continue;
        const src = field(stmt, 'source');
        const clause = stmt.namedChildren.find(c => c.type === 'import_clause');
        for (const part of clause?.namedChildren || []) {
          if (part.type === 'identifier') bind(src, part.text, 'default');
          if (part.type === 'namespace_import') bind(src, part.lastNamedChild.text, '*');
          if (part.type === 'named_imports') {
            for (const item of part.namedChildren) {
              if (item.firstChild?.type === 'type') continue;
              const name = field(item, 'name')?.text;
              if (name) bind(src, field(item, 'alias')?.text || name, name);
            }
          }
        }
      }
    }
    for (const item of imports) esm.set(item.local, item);
    for (const [local, binding] of top) {
      const ref = resolve(binding);
      if (ref) imports.push({ ...ref, local });
    }
    function visit(block, depth, inherited, prefix) {
      if (depth > 12 || !block) return;
      const helpers = new Map(inherited), stmts = block.namedChildren;
      for (const stmt of stmts) {
        if (stmt.hasError) continue;
        const decl = stmt.type === 'function_declaration' ? stmt :
          stmt.namedChildCount === 1 && stmt.firstNamedChild?.type === 'variable_declarator' ? stmt.firstNamedChild : null;
        const name = field(decl, 'name');
        if (name?.type !== 'identifier') continue;
        const fn = decl === stmt ? stmt : unwrap(field(decl, 'value'));
        if (decl === stmt || callback(fn)) {
          const range = span(stmt, Infinity);
          helpers.set(decl.id, { range, ...facts(fn) });
        }
      }
      for (const stmt of stmts) {
        if (stmt.type !== 'expression_statement') continue;
        const call = unwrap(stmt.firstNamedChild);
        if (call?.type !== 'call_expression') continue;
        const name = field(call, 'function')?.text;
        if (!/^(?:describe|test\.describe|suite|it|test)(?:\.only)?$/.test(name)) continue;
        const args = field(call, 'arguments').namedChildren.filter(n => n.type !== 'comment');
        const fn = args.find(callback);
        if (!literal(args[0]) || !fn || args.length > 3) continue;
        if (args[1]?.type === 'object' && args[1].namedChildren.some(option =>
          /^(skip|todo)$/.test(stripOuterQuotes((field(option, 'key') || option).text)) &&
          field(option, 'value')?.type !== 'false')) continue;
        const title = prefix + stripOuterQuotes(args[0].text);
        if (/^(?:describe|test\.describe|suite)/.test(name)) {
          const body = field(fn, 'body');
          if (body?.type === 'statement_block' && !body.lastChild?.isMissing) {
            visit(body, depth + 1, helpers, title + ' ');
          }
        } else if (!stmt.hasError) {
          const range = span(stmt, 120);
          if (range) cases.push({ title, range, helpers, ...facts(fn) });
        }
      }
    }
    visit(root, 0, null, '');
    return { imports, cases };
  } finally {
    parsed.tree.delete();
  }
}

function findDirectBodyChild(node) {
  for (let i = 0; i < node.namedChildCount; i++) {
    const child = node.namedChild(i);
    if (!child) continue;
    if (BODY_NODE_TYPES.has(child.type)) return child;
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

  const { tree, langName } = parsed;
  try {
    const replacements = [];

    function visit(node) {
      if (FUNCTION_OWNER_TYPES.has(node.type)) {
        const body = findDirectBodyChild(node);
        if (body) {
          const lineSpan = body.endPosition.row - body.startPosition.row + 1;
          if (lineSpan >= minBodyLines) {
            if (langName === 'python') {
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
            return;
          }
        }
      }

      for (let i = 0; i < node.namedChildCount; i++) {
        const child = node.namedChild(i);
        if (child) visit(child);
      }
    }

    visit(tree.rootNode);

    if (replacements.length === 0) {
      return { text: lf, foldedCount: 0, language: langName };
    }

    replacements.sort((a, b) => a.start - b.start || b.end - a.end);
    const nonOverlapping = [];
    let lastEnd = -1;
    for (const r of replacements) {
      if (r.start >= lastEnd) {
        nonOverlapping.push(r);
        lastEnd = r.end;
      }
    }

    let out = lf;
    for (let i = nonOverlapping.length - 1; i >= 0; i--) {
      const r = nonOverlapping[i];
      out = out.slice(0, r.start) + r.text + out.slice(r.end);
    }

    return { text: out, foldedCount: nonOverlapping.length, language: langName };
  } finally {
    tree.delete();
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

function stripOuterQuotes(str) {
  const s = String(str || '').trim();
  if (
    (s.startsWith('"') && s.endsWith('"')) ||
    (s.startsWith("'") && s.endsWith("'")) ||
    (s.startsWith('`') && s.endsWith('`')) ||
    (s.startsWith('<') && s.endsWith('>'))
  ) {
    return s.slice(1, -1).trim();
  }
  return s;
}

function findDirectChildByTypes(node, types) {
  for (let i = 0; i < node.namedChildCount; i++) {
    const c = node.namedChild(i);
    if (c && types.includes(c.type)) return c;
  }
  return null;
}

function extractRustUsePaths(nodeText) {
  const stripped = String(nodeText || '')
    .replace(/^\s*(?:pub(?:\([^)]*\))?\s+)?use\s+/, '')
    .replace(/;\s*$/, '')
    .trim();
  if (!stripped) return [];
  const braceStart = stripped.indexOf('{');
  const braceEnd = stripped.lastIndexOf('}');
  if (braceStart > 0 && braceEnd > braceStart) {
    const prefix = stripped.slice(0, braceStart).replace(/::\s*$/, '');
    const inner = stripped.slice(braceStart + 1, braceEnd);
    const out = [];
    for (const rawPart of inner.split(',')) {
      const part = rawPart.trim().split(/\s+as\s+/)[0].trim();
      if (!part || part === 'self' || part === '*') {
        if (prefix) out.push(prefix);
      } else if (/^[A-Za-z0-9_:]+$/.test(part)) {
        out.push(prefix ? `${prefix}::${part}` : part);
      }
    }
    return out.length > 0 ? out : (prefix ? [prefix] : []);
  }
  const single = stripped.split(/\s+as\s+/)[0].replace(/::\*$/, '').trim();
  return single ? [single] : [];
}

/**
 * AST-first import extraction (fixes R22, R23, and F05):
 * - Separates `import_statement` from `export_statement` so `export default './literal'` is never
 *   mistaken for a module import, while exported declarations/expressions are traversed to catch
 *   nested `require()` and dynamic `import()` calls.
 */
const CSHARP_USING = /^[ \t]*(?:global\s+)?using\s+(?:static\s+|\w+\s*=\s*)?(?:global::)?([\w.]+)\s*;/m;

function extractImportsFromAst(rootNode, langName) {
  const imports = new Set();

  function walk(node, depth = 0) {
    if (!node || depth > 32) return;
    const t = node.type;

    if (langName === 'typescript' || langName === 'tsx' || langName === 'javascript') {
      if (t === 'import_statement') {
        const src = node.childForFieldName?.('source') || findDirectChildByTypes(node, ['string']);
        if (src) {
          const val = stripOuterQuotes(src.text);
          if (val) imports.add(val);
        }
        return;
      }
      if (t === 'export_statement') {
        // Only treat a genuine `source` field (`export ... from '...'`) as a re-export module;
        // do NOT fall back to arbitrary string literals and DO descend into child declarations (F05).
        const src = node.childForFieldName?.('source');
        if (src && src.type === 'string') {
          const val = stripOuterQuotes(src.text);
          if (val) imports.add(val);
          return;
        }
      }
      if (t === 'call_expression') {
        const fn = node.childForFieldName?.('function') || node.namedChild(0);
        if (fn && (fn.text === 'require' || fn.type === 'import' || fn.text === 'import')) {
          const args = node.childForFieldName?.('arguments') || findDirectChildByTypes(node, ['arguments']);
          const arg0 = args?.namedChild(0);
          if (arg0 && (arg0.type === 'string' || arg0.type === 'template_string')) {
            const val = stripOuterQuotes(arg0.text);
            if (val && !val.includes('${')) imports.add(val);
          }
        }
      }
    } else if (langName === 'python') {
      if (t === 'import_statement') {
        for (let i = 0; i < node.namedChildCount; i++) {
          const c = node.namedChild(i);
          if (!c) continue;
          if (c.type === 'dotted_name') {
            const mod = c.text.trim();
            if (mod) imports.add(mod);
          } else if (c.type === 'aliased_import') {
            const nameNode = c.childForFieldName?.('name') || c.namedChild(0);
            const mod = nameNode?.text?.trim();
            if (mod) imports.add(mod);
          }
        }
        return;
      }
      if (t === 'import_from_statement') {
        const modNode =
          node.childForFieldName?.('module_name') ||
          findDirectChildByTypes(node, ['relative_import', 'dotted_name']);
        if (modNode) {
          const mod = modNode.text.trim();
          if (mod && !/^\.+$/.test(mod)) {
            imports.add(mod);
          } else if (mod && /^\.+$/.test(mod)) {
            for (let i = 0; i < node.namedChildCount; i++) {
              const c = node.namedChild(i);
              if (!c || c === modNode) continue;
              if (c.type === 'dotted_name') {
                imports.add(`${mod}${c.text.trim()}`);
              } else if (c.type === 'aliased_import') {
                const nameNode = c.childForFieldName?.('name') || c.namedChild(0);
                if (nameNode?.text) imports.add(`${mod}${nameNode.text.trim()}`);
              }
            }
          }
        }
        return;
      }
    } else if (langName === 'c' || langName === 'cpp') {
      if (t === 'preproc_include') {
        const p =
          node.childForFieldName?.('path') ||
          findDirectChildByTypes(node, ['string_literal', 'system_lib_string']);
        if (p) {
          const val = stripOuterQuotes(p.text);
          if (val) imports.add(val);
        }
        return;
      }
    } else if (langName === 'rust') {
      if (t === 'use_declaration') {
        for (const p of extractRustUsePaths(node.text)) {
          imports.add(p);
        }
        return;
      }
      if (t === 'mod_item') {
        const body = node.childForFieldName?.('body') || findDirectChildByTypes(node, ['declaration_list']);
        if (!body) {
          const name = extractNodeName(node);
          if (name) imports.add(name);
        }
        return;
      }
    } else if (langName === 'kotlin' || langName === 'java') {
      if (t === 'import_header' || t === 'import_declaration') {
        const m = node.text.match(/^\s*import\s+(?:static\s+)?([A-Za-z0-9_.*]+)/);
        if (m) imports.add(m[1]);
        return;
      }
    } else if (langName === 'go') {
      if (t === 'import_spec') {
        const p =
          node.childForFieldName?.('path') ||
          findDirectChildByTypes(node, ['interpreted_string_literal', 'raw_string_literal']);
        if (p) {
          const val = stripOuterQuotes(p.text);
          if (val) imports.add(val);
        }
        return;
      }
    } else if (langName === 'c_sharp') {
      if (t === 'using_directive') {
        const m = node.text.match(CSHARP_USING);
        if (m) imports.add(m[1]);
        return;
      }
    }

    for (let i = 0; i < node.namedChildCount; i++) {
      const c = node.namedChild(i);
      if (c) walk(c, depth + 1);
    }
  }

  walk(rootNode, 0);
  return [...imports];
}

function extractImportsByRegex(source, langName) {
  const imports = new Set();
  const lf = normalizeToLf(source);

  if (langName === 'typescript' || langName === 'tsx' || langName === 'javascript' || langName === 'vue') {
    for (const m of lf.matchAll(/^\s*import[ \t]+['"]([^'"]+)['"]/gm)) {
      imports.add(m[1]);
    }
    for (const m of lf.matchAll(/(?:import|export)\s+(?:type\s+)?(?:[^'";]+?)\s+from\s+['"]([^'"]+)['"]/g)) {
      imports.add(m[1]);
    }
    for (const m of lf.matchAll(/\b(?:require|import)\s*\(\s*['"]([^'"]+)['"]\s*\)/g)) {
      imports.add(m[1]);
    }
  } else if (langName === 'kotlin' || langName === 'java') {
    for (const m of lf.matchAll(/^\s*import\s+(?:static\s+)?([A-Za-z0-9_.*]+)/gm)) {
      imports.add(m[1]);
    }
  } else if (langName === 'python') {
    for (const m of lf.matchAll(/^\s*from[ \t]+([.A-Za-z0-9_]+)[ \t]+import\b/gm)) {
      imports.add(m[1]);
    }
    for (const m of lf.matchAll(/^\s*import[ \t]+([A-Za-z0-9_., \t]+)/gm)) {
      for (const part of m[1].split(',')) {
        const clean = part.trim().split(/[ \t]+as[ \t]+/)[0].trim();
        if (clean) imports.add(clean);
      }
    }
  } else if (langName === 'c' || langName === 'cpp') {
    for (const m of lf.matchAll(/^\s*#include\s+["<]([^">]+)[">]/gm)) {
      imports.add(m[1]);
    }
  } else if (langName === 'c_sharp') {
    for (const m of lf.matchAll(new RegExp(CSHARP_USING.source,'gm'))) {
      imports.add(m[1]);
    }
  } else if (langName === 'go') {
    for (const m of lf.matchAll(/^\s*(?:import\s+)?(?:[A-Za-z0-9_.]+\s+)?"([^"]+)"/gm)) {
      imports.add(m[1]);
    }
  } else if (langName === 'rust') {
    for (const m of lf.matchAll(/^\s*(?:pub(?:\([^)]*\))?\s+)?(?:use|mod)\s+([A-Za-z0-9_:]+)/gm)) {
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

const GRAPH_FILE_BYTES = 512 * 1024;
const SCRIPT_EXTS = ['.ts', '.tsx', '.mts', '.cts', '.js', '.mjs', '.cjs', '.jsx'];
const TS_SOURCES = { '.js':['.ts','.tsx'], '.jsx':['.tsx','.ts'], '.mjs':['.mts'], '.cjs':['.cts'] };
const graphKey = rel => process.platform === 'win32' ? rel.toLowerCase() : rel;

function graphPath(name) {
  if (typeof name !== 'string') return '';
  const rel = (process.platform === 'win32' ? name.replaceAll('\\', '/') : name).replace(/^(?:\.\/)+/, '');
  if (/[\\\p{Cc}\u2028\u2029\ufffd]/u.test(rel) || path.isAbsolute(rel)) return '';
  return rel.split('/').every(s => s && s !== '.' && s !== '..') ? rel : '';
}

function loadTsPathAliases(workspaceRoot, snapshots) {
  const aliases = [];
  for (const cfgName of ['tsconfig.json', 'jsconfig.json']) {
    const cfgPath = path.join(workspaceRoot, cfgName);
    if (!fs.existsSync(cfgPath)) continue;
    try {
      const snapshot = snapshots?.get(cfgName);
      if (snapshot && Buffer.byteLength(snapshot.safeText) > GRAPH_FILE_BYTES) continue;
      const raw = (snapshot?.safeText ?? readFile(cfgPath, GRAPH_FILE_BYTES).toString('utf8'))
        .replace(/\/\*[\s\S]*?\*\//g, '')
        .replace(/^\s*\/\/.*$/gm, '')
        .replace(/,\s*([}\]])/g, '$1');
      const parsed = JSON.parse(raw);
      const co = parsed?.compilerOptions || {};
      const baseUrl = String(co.baseUrl || '.').replace(/\\/g, '/').replace(/^\.\//, '');
      const pathsObj = co.paths && typeof co.paths === 'object' ? co.paths : {};
      for (const [pattern, targets] of Object.entries(pathsObj)) {
        if (!Array.isArray(targets) || targets.length === 0) continue;
        const starIdx = pattern.indexOf('*');
        const prefix = starIdx >= 0 ? pattern.slice(0, starIdx) : pattern;
        const target = String(targets[0]).replace(/\\/g, '/').replace(/\*$/, '').replace(/^\.\//, '');
        const resolvedBase = baseUrl && baseUrl !== '.' ? path.posix.join(baseUrl, target) : target;
        aliases.push({ prefix, targetBase: resolvedBase });
      }
      break;
    } catch {}
  }
  if (aliases.length === 0) {
    aliases.push({ prefix: '@/', targetBase: 'src/' });
    aliases.push({ prefix: '~/', targetBase: 'src/' });
  }
  return aliases;
}

export async function analyzeFileAst(source, filePath) {
  const lf = normalizeToLf(source);
  const parsed = await parseSource(lf, filePath);
  const langName = parsed?.langName ?? detectLanguage(filePath, lf);
  const packageName = extractPackageName(lf, langName);
  const symbols = [];
  let imports = null;

  if (parsed) {
    const { tree } = parsed;
    try {
      if (langName !== 'vue') {
        imports = extractImportsFromAst(tree.rootNode, langName);
      }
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
    }
  }

  if (imports === null) {
    imports = extractImportsByRegex(lf, langName);
  }

  return { filePath, language: langName, packageName, imports, symbols };
}

// Restart and dangling mass have the same distribution. With no seeds this
// reduces to ordinary forward PageRank with uniform teleportation.
function graphRanks(nodes, adjOut, adjIn, seeds, penalty) {
  const starts = seeds.length ? seeds : nodes;
  const links = new Map();
  for (const u of nodes) {
    const forward = adjOut.get(u), reverse = adjIn.get(u);
    const total = forward.size + (seeds.length ? 0.45 * reverse.size : 0);
    const row = [];
    for (const v of forward) row.push([v, (seeds.length ? penalty.get(v) : 1) / total]);
    if (seeds.length) for (const v of reverse) row.push([v, 0.45 * penalty.get(v) / total]);
    // Return the hub discount to the restart pool instead of normalizing it away.
    const loss = Math.max(0, 1 - row.reduce((sum, [,share]) => sum + share, 0));
    links.set(u, {row, loss});
  }
  const zero = () => new Map(nodes.map(u => [u, 0]));
  let ranks = zero();
  for (const u of starts) ranks.set(u, 1 / starts.length);
  const d = 0.85;
  for (let i = 0; i < (seeds.length ? 20 : 15); i++) {
    const next = zero();
    let restart = 1 - d;
    for (const [u, {row, loss}] of links) {
      const mass = d * ranks.get(u);
      restart += mass * loss;
      for (const [v, share] of row) next.set(v, next.get(v) + mass * share);
    }
    for (const u of starts) next.set(u, next.get(u) + restart / starts.length);
    ranks = next;
  }
  return ranks;
}

export async function buildDependencyGraphAndRepoMap(
  workspaceRoot,
  relFiles,
  { maxAnalyzeFiles = 350, seedFiles = [], cacheDir, gitHints = false, snapshots,
    allowReverseSearch = true, include = [], exclude = [], isTestPath = () => false } = {},
) {
  const limit = Number.isSafeInteger(maxAnalyzeFiles) && maxAnalyzeFiles > 0 ? maxAnalyzeFiles : 0;
  const cache = await graphCache(workspaceRoot,cacheDir,limit,gitHints);
  const fileSet = new Map();
  for (const name of relFiles) {
    const rel = graphPath(name), key = graphKey(rel);
    if (rel && !fileSet.has(key) && detectLanguage(rel)) fileSet.set(key, rel);
  }
  const lookup = name => fileSet.get(graphKey(name));
  const canonical = name => {
    const rel = graphPath(name);
    return lookup(rel) ?? graphKey(rel);
  };
  if (snapshots && process.platform === 'win32') {
    snapshots = new Map([...snapshots].map(([rel, file]) => [graphKey(rel), file]));
  }
  const analyses = new Map();
  const sourceCache = new Map();
  const byStem = new Map();
  const byPackageSymbol = new Map();
  const byPackageDir = new Map();
  const tsAliases = limit && fileSet.size ? loadTsPathAliases(workspaceRoot, snapshots) : [];

  const allCodeFiles = [...fileSet.values()];
  for (const rel of allCodeFiles) {
    const stem = path.posix.basename(rel, path.posix.extname(rel));
    if (!byStem.has(stem)) byStem.set(stem, []);
    byStem.get(stem).push(rel);
  }

  async function analyzeAndIndex(rel, keepSource = false) {
    if (analyses.has(rel)) return analyses.get(rel);
    let abs, content;
    try {
      abs = resolveInsideWorkspace(workspaceRoot,rel);
      assertNotSymlinkTarget(workspaceRoot,abs);
      const snapshot = snapshots?.get(graphKey(rel));
      if (snapshot?.safeText !== undefined) {
        const st = fs.lstatSync(abs);
        if (!st.isFile() || st.size > GRAPH_FILE_BYTES || Buffer.byteLength(snapshot.safeText) > GRAPH_FILE_BYTES) return null;
        content = snapshot.safeText;
      } else {
        const bytes = readFile(abs, GRAPH_FILE_BYTES);
        if (isLikelyBinaryBuffer(bytes)) return null;
        content = bytes.toString('utf8');
      }
    } catch { return null; }
    const hash = sha256Text(content);
    const cached = astFileCache.get(abs);
    let info;
    if (cached?.hash === hash) {
      info = { ...cached.info, filePath: rel };
      cache.stats.memory_hits++;
    } else {
      info = cache.get(rel,hash);
      if (info) cache.stats.disk_hits++;
      else {
        info = await analyzeFileAst(content, rel);
        cache.stats.parsed++;
      }
      if (astFileCache.size >= MAX_AST_CACHE_SIZE) {
        const dropCount = Math.floor(MAX_AST_CACHE_SIZE * 0.2);
        let dropped = 0;
        for (const k of astFileCache.keys()) {
          astFileCache.delete(k);
          if (++dropped >= dropCount) break;
        }
      }
      astFileCache.set(abs, { hash, info });
    }

    cache.record(rel,hash,info);
    analyses.set(rel, info);

    if (info.packageName) {
      if (keepSource) sourceCache.set(rel, content);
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

  const requested = new Set(Array.from(seedFiles || [], canonical).filter(Boolean));
  const seeds = [...requested].filter(s => lookup(s)).slice(0, limit);
  const priorityQueue = new Set(seeds);
  const looseImports = new Set();

  for (const s of seeds) {
    const info = await analyzeAndIndex(s, true);
    if (!info) continue;

    for (const imp of info.imports) {
      const exact = pathImport(s, info.language, imp);
      if (exact) {
        priorityQueue.add(exact);
        continue;
      }
      if (imp.startsWith('.')) continue;
      const cleaned = imp.replace(/\.\*$/, '');
      const ext = path.posix.extname(cleaned);
      const seg = (EXT_TO_LANG[ext.toLowerCase()] ? cleaned.slice(0, -ext.length) : cleaned).split(/::|[./\\]/).pop();
      if (seg && byStem.has(seg)) {
        for (const c of byStem.get(seg).slice(0, 6)) looseImports.add(c);
      }
    }
  }

  const indexed = seeds.filter(s => analyses.has(s));
  const preferOrdinary = indexed.some(s => !isTestPath(s));
  function reverseTerms() {
    // Use stems first, then round-robin symbols so one large file cannot use all eight terms.
    const terms = new Set();
    for (let i = -1; i < 4; i++) {
      for (const s of indexed) {
        const name = i < 0 ? path.posix.basename(s, path.posix.extname(s)) : analyses.get(s).symbols[i]?.name;
        if (name?.length >= (i < 0 ? 3 : 4) && !GENERIC_STEMS.has(name.toLowerCase())) terms.add(name);
        if (terms.size === 8) return [...terms];
      }
    }
    return [...terms];
  }
  const terms = allowReverseSearch && fileSet.size > limit && priorityQueue.size < limit ? reverseTerms() : [];
  if (terms.length) {
    try {
      const rev = await searchFilesMatchingAny(workspaceRoot, terms, {
        include, exclude, maxFiles: 60,
        caseSensitive: true,
      });
      const hits = rev.files.map(lookup).filter(Boolean);
      if (preferOrdinary) hits.sort((a,b) => Number(isTestPath(a)) - Number(isTestPath(b)));
      for (const f of hits) priorityQueue.add(f);
    } catch {}
  }

  for (const rel of looseImports) priorityQueue.add(rel);
  // A single expansion of the first wave can fill spare slots, never enlarge the budget.
  const wave = [...priorityQueue].slice(seeds.length, limit);
  for (const rel of wave) {
    const info = await analyzeAndIndex(rel);
    if (!info || priorityQueue.size >= limit) continue;
    for (const imp of info.imports) {
      const dep = pathImport(rel, info.language, imp);
      if (dep) priorityQueue.add(dep);
      if (priorityQueue.size >= limit) break;
    }
  }
  const remaining = new Map(seeds.map(s => [path.posix.dirname(s), 12]));
  for (const rel of allCodeFiles) {
    if (priorityQueue.size >= limit || !remaining.size) break;
    const dir = path.posix.dirname(rel);
    if (!remaining.get(dir) || priorityQueue.has(rel)) continue;
    priorityQueue.add(rel);
    remaining.set(dir, remaining.get(dir) - 1);
  }
  for (const rel of allCodeFiles) {
    if (priorityQueue.size >= limit) break;
    priorityQueue.add(rel);
  }
  // Failed attempts occupy their slots too.
  for (const rel of [...priorityQueue].slice(seeds.length + wave.length, limit)) {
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

  function resolveCandidatePath(joined, script = false) {
    const clean = path.posix.normalize(joined).replace(/\/$/, '');
    if (!clean || clean === '..' || clean.startsWith('../') || clean.startsWith('/')) return null;
    const candidates = [];
    if (clean !== '.' && !joined.endsWith('/')) {
      candidates.push(clean);
      const ext = graphKey(path.posix.extname(clean));
      if (script && TS_SOURCES[ext]) {
        for (const src of TS_SOURCES[ext]) candidates.push(clean.slice(0, -ext.length) + src);
      }
      for (const suffix of SCRIPT_EXTS) candidates.push(clean + suffix);
      if (!script) for (const suffix of ['.py','.kt','.java','.rs']) candidates.push(clean + suffix);
    }
    const dir = clean === '.' ? '' : `${clean}/`;
    for (const suffix of SCRIPT_EXTS) candidates.push(`${dir}index${suffix}`);
    if (!script) candidates.push(`${dir}__init__.py`, `${dir}mod.rs`);
    for (const c of candidates) if (lookup(c)) return lookup(c);
    return null;
  }

  function resolveRelativeImport(fromRel, spec, script) {
    const baseDir = path.posix.dirname(fromRel);
    return resolveCandidatePath(path.posix.join(baseDir, spec), script);
  }

  function resolvePythonRelativeImport(fromRel, spec) {
    const m = spec.match(/^(\.+)(.*)$/);
    if (!m) return null;
    const dotCount = m[1].length;
    const rest = m[2].replace(/\./g, '/');
    const upPrefix = dotCount <= 1 ? './' : '../'.repeat(dotCount - 1);
    return resolveRelativeImport(fromRel, upPrefix + rest);
  }

  // Use exactly the same path resolution for scheduling and for edges.
  function pathImport(rel, language, imp) {
    const script = ['typescript', 'tsx', 'javascript', 'vue'].includes(language);
    if (imp.startsWith('.')) {
      return language === 'python' ? resolvePythonRelativeImport(rel, imp) : resolveRelativeImport(rel, imp, script);
    }
    if (script) {
      for (const al of tsAliases) {
        if (!imp.startsWith(al.prefix)) continue;
        const resolved = resolveCandidatePath(path.posix.join(al.targetBase, imp.slice(al.prefix.length)), true);
        if (resolved) return resolved;
      }
    }
    return null;
  }

  const reusable = cache.reuse(allCodeFiles, tsAliases, indexed);
  for (const [rel, info] of analyses.entries()) {
    if (reusable.has(rel)) {
      for (const to of reusable.get(rel).edges) addEdge(rel,to);
      continue;
    }
    for (const imp of info.imports) {
      const resolved = pathImport(rel, info.language, imp);
      if (resolved || imp.startsWith('.')) {
        if (resolved) addEdge(rel, resolved);
        continue;
      }

      if (info.language === 'c' || info.language === 'cpp') {
        const normInc = imp.replace(/\\/g, '/');
        const exactSuffix = allCodeFiles.find((c) => c === normInc || c.endsWith(`/${normInc}`));
        if (exactSuffix) {
          addEdge(rel, exactSuffix);
          continue;
        }
        const incStem = path.posix.basename(normInc, path.posix.extname(normInc));
        if (byStem.has(incStem)) {
          const cands = byStem.get(incStem);
          if (cands.length === 1) addEdge(rel, cands[0]);
        }
        continue;
      }

      if (info.language === 'rust') {
        const parts = imp.split('::').filter((p) => p && p !== 'crate' && p !== 'self' && p !== 'super');
        if (parts.length > 0) {
          const joinedAll = parts.join('/');
          const joinedParent = parts.length > 1 ? parts.slice(0, -1).join('/') : '';
          const match =
            resolveCandidatePath(`src/${joinedAll}`) ||
            (joinedParent ? resolveCandidatePath(`src/${joinedParent}`) : null);
          if (match) {
            addEdge(rel, match);
            continue;
          }
          for (let k = parts.length - 1; k >= 0; k--) {
            if (byStem.has(parts[k])) {
              const cands = byStem.get(parts[k]);
              if (cands.length === 1) {
                addEdge(rel, cands[0]);
                break;
              }
            }
          }
        }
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

      const ext = path.posix.extname(imp);
      const withoutKnownExt = EXT_TO_LANG[ext.toLowerCase()] ? imp.slice(0, -ext.length) : imp;
      const normalizedPath = withoutKnownExt.replace(/\./g, '/');
      const lastSeg = normalizedPath.split('/').pop();
      if (lastSeg && byStem.has(lastSeg)) {
        const cands = byStem.get(lastSeg);
        if (cands.length === 1) {
          addEdge(rel, cands[0]);
        } else {
          const suffixMatch = cands.find((c) => c.endsWith(`${normalizedPath}${path.posix.extname(c)}`));
          if (suffixMatch) addEdge(rel, suffixMatch);
        }
      }
    }

    if ((info.language === 'kotlin' || info.language === 'java') && info.packageName && sourceCache.has(rel)) {
      const src = sourceCache.get(rel);
      const siblings = (byPackageDir.get(info.packageName) || []).slice(0, 40);
      for (const sib of siblings) {
        if (sib === rel) continue;
        const sibInfo = analyses.get(sib);
        if (!sibInfo) continue;
        const sibTypes = sibInfo.symbols.filter(
          (s) => s.name.length >= 3 && s.kind !== 'function' && s.kind !== 'method',
        );
        const sibStem = path.posix.basename(sib, path.posix.extname(sib));
        const namesToCheck = sibTypes.length > 0 ? sibTypes.map((s) => s.name) : [sibStem];
        for (const symName of namesToCheck.slice(0, 6)) {
          if (new RegExp(`\\b${symName.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}\\b`).test(src)) {
            addEdge(rel, sib);
            break;
          }
        }
      }
    }
  }

  const nodes = [...analyses.keys()];
  const n = nodes.length;
  const active = new Set(indexed);
  const penalty = new Map();
  for (const v of nodes) {
    let unrelated = 0;
    for (const u of adjIn.get(v)) if (!active.has(u)) unrelated++;
    penalty.set(v, 1 / Math.sqrt(1 + unrelated));
  }
  const ranks = cache.stats.ranks_reused
    ? new Map(nodes.map(u => [u, reusable.get(u).rank]))
    : graphRanks(nodes, adjOut, adjIn, indexed, penalty);
  const comparePaths = (a,b) => a < b ? -1 : a > b ? 1 : 0;

  function getNeighbors(seeds, maxCount = 12) {
    const seedSet = new Set(Array.from(seeds, canonical));
    const score = new Map();
    const callers = new Set(), deps = new Set();
    for (const seed of seedSet) {
      for (const out of adjOut.get(seed) || []) {
        deps.add(out);
        if (!seedSet.has(out)) score.set(out, (score.get(out) || 0) + 2 * penalty.get(out) + ranks.get(out));
      }
      for (const inc of adjIn.get(seed) || []) {
        callers.add(inc);
        if (!seedSet.has(inc)) score.set(inc, (score.get(inc) || 0) + 1.5 * penalty.get(inc) + ranks.get(inc));
      }
    }
    const ordered = [...score.keys()].sort((a, b) => score.get(b) - score.get(a) ||
      (preferOrdinary && Number(isTestPath(a)) - Number(isTestPath(b))) || comparePaths(a,b));
    const chosen = ordered.slice(0, Math.max(0, maxCount));
    // Reserve one ordinary caller slot only if test callers crowded it out.
    if (preferOrdinary && chosen.length < ordered.length) {
      const caller = ordered.findIndex(p => callers.has(p) && !isTestPath(p));
      const slot = chosen.findLastIndex(p => !deps.has(p) && isTestPath(p));
      if (slot >= 0 && caller >= chosen.length) chosen[slot] = ordered[caller];
    }
    return chosen;
  }

  function formatRepoMap({ maxTokens = 1500, priorityFiles = [] } = {}) {
    const prio = new Set(Array.from(priorityFiles, canonical));
    const ordered = [...nodes].sort((a, b) => {
      const pa = prio.has(a) ? 1 : 0;
      const pb = prio.has(b) ? 1 : 0;
      if (pa !== pb) return pb - pa;
      return ranks.get(b) - ranks.get(a) || comparePaths(a,b);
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

  cache.save(adjOut,ranks);
  const coverage = { eligible: fileSet.size, analyzed: n, seeds: requested.size,
    indexed_seeds: indexed.length, limit, analysis_truncated: fileSet.size > limit };
  return { analyses, adjOut, adjIn, ranks, getNeighbors, formatRepoMap, stats:cache.stats, coverage };
}

function collectSyntaxErrors(rootNode, source, redactedSource) {
  const errors = [];
  const rawLines = normalizeToLf(source).split('\n');
  const safeLines = normalizeToLf(redactedSource).split('\n');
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
        const line = node.startPosition.row + 1;
        const column = node.startPosition.column + 1;
        const type = node.isMissing ? 'MISSING' : 'ERROR';
        const rawTrimmed = (rawLines[line - 1] || '').trim();
        const safeSnippet = (safeLines[line - 1] || '').trim().slice(0, 120);
        errors.push({
          type,
          nodeType: node.type,
          line,
          column,
          spanLines: span,
          snippet: safeSnippet,
          sig: `${type}:${node.type}:${sha256Text(rawTrimmed)}`,
        });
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

export async function checkSyntaxDiff(originalSource, newSource, filePath) {
  // Compare both trees in the same grammar, even when this edit adds the first C++ construct.
  let langName = detectLanguage(filePath, newSource);
  if (langName === 'c') langName = detectLanguage(filePath, originalSource);
  if (!langName) {
    return { checked: false, status: 'unsupported_language', language: null, ok: true, introducedErrors: [] };
  }
  let parsed;
  try {
    const origLf = normalizeToLf(String(originalSource ?? ''));
    const newLf = normalizeToLf(String(newSource ?? ''));
    parsed = await parseVersions(filePath, langName, origLf, newLf);
    if (!parsed) {
      return { checked: false, status: 'parser_unavailable', language: langName, ok: true, introducedErrors: [] };
    }
    langName = parsed.langName;
    const [oldTree, newTree] = parsed.trees;
    const redactedOld = redactSecrets(origLf);
    const safeRedactedNew = scrubKnownSecrets(newLf, redactedOld.secretFragments);

    const oldStats = collectSyntaxErrors(oldTree.rootNode, origLf, redactedOld.text);
    const newStats = collectSyntaxErrors(newTree.rootNode, newLf, safeRedactedNew);

    const oldSigs = new Map();
    for (const e of oldStats.errors) {
      oldSigs.set(e.sig, (oldSigs.get(e.sig) || 0) + 1);
    }

    const unmatchedNew = [];
    for (const e of newStats.errors) {
      const remaining = oldSigs.get(e.sig) || 0;
      if (remaining > 0) {
        oldSigs.set(e.sig, remaining - 1);
      } else {
        unmatchedNew.push(e);
      }
    }

    const netIncrease = newStats.totalErrorNodes > oldStats.totalErrorNodes;
    const majorSpanCollapse =
      newStats.totalErrorNodes > 0 && newStats.topErrorSpanLines > oldStats.topErrorSpanLines + 2;
    const failed = unmatchedNew.length > 0 || netIncrease || majorSpanCollapse;

    const outwardErrors = (failed ? (unmatchedNew.length > 0 ? unmatchedNew : newStats.errors) : [])
      .slice(0, MAX_OUTWARD_SYNTAX_ERRORS)
      .map(({ sig: _sig, ...publicErr }) => publicErr);

    return {
      checked: true,
      status: failed ? 'syntax_error' : 'ok',
      language: langName,
      ok: !failed,
      originalErrorCount: oldStats.totalErrorNodes,
      newErrorCount: newStats.totalErrorNodes,
      introducedErrors: outwardErrors,
    };
  } catch (err) {
    return {
      checked: false,
      status: 'parse_error',
      language: langName,
      ok: true,
      error: redactSecrets(err?.message || String(err)).text,
      introducedErrors: [],
    };
  } finally {
    if (parsed) deleteTrees(parsed.trees);
  }
}

// The Kotlin grammar may infer an invisible semicolon before a real closing
// class brace. Do not recover through an ERROR or a missing delimiter.
function damagedKotlin(n, depth = 0) {
  if (n.isMissing || n.type === 'ERROR' || depth > 96) return true;
  if (!n.hasError) return false;
  const bad = n.children.filter(c=>c.hasError || c.isMissing);
  return bad.length ? bad.some(c=>damagedKotlin(c,depth+1)) :
    !(n.type === 'class_body' && n.lastChild?.type === '}');
}

// Auto scopes must not use the legacy first-hit/string fallback. Inspect the
// entire tree once, including nested declarations beyond the graph's index.
export async function exactSymbolMatches(source, filePath, symbols) {
  if (symbols.size > 128 || Buffer.byteLength(source) > 1024 * 1024) return null;
  const text = normalizeToLf(source);
  const parsed = await parseSource(text, filePath);
  if (!parsed) return null;
  const { tree, langName } = parsed;
  try {
    const root = tree.rootNode, kotlin = langName === 'kotlin';
    if (kotlin ? damagedKotlin(root) : root.hasError) return null;
    const matches = new Map();
    let remaining = 100000;
    function walk(node, depth) {
      if (--remaining < 0 || depth > 96) return false;
      const decl = navDeclaration(node, kotlin);
      if (decl && symbols.has(decl.name)) {
        if (matches.has(decl.name)) return false;
        // A Hashline grant covers entire physical lines, not substrings.
        // Refuse a second statement sharing the first or last line.
        const left = text.lastIndexOf('\n', node.startIndex - 1) + 1;
        const right = text.indexOf('\n', node.endIndex);
        const prefix = text.slice(left, node.startIndex).trim();
        const suffix = node.endPosition.column === 0 ? '' :
          text.slice(node.endIndex, right < 0 ? text.length : right);
        if (prefix && !/^(?:export(?:\s+default)?|(?:export\s+)?(?:let|const|var))$/.test(prefix)) return false;
        if (!/^\s*;?\s*(?:\/\/.*)?$/.test(suffix)) return false;
        matches.set(decl.name, {
          kind: node.type.replace(/_(declaration|definition|item|specifier)$/, ''),
          startLine: node.startPosition.row + 1,
          endLine: node.endPosition.row + Number(node.endPosition.column > 0),
        });
      }
      for (let i = 0; i < node.namedChildCount; i++) {
        if (!walk(node.namedChild(i), depth + 1)) return false;
      }
      return true;
    }
    return walk(root, 0) && matches.size === symbols.size ? matches : null;
  } finally {
    tree.delete();
  }
}

export async function findSymbolLineRange(source, filePath, symbolName, matches = null) {
  const info = await analyzeFileAst(source, filePath);
  const match = info.symbols.find((s) => s.name === symbolName);
  if (match) {
    matches?.set(symbolName,match);
    return [Math.max(1, match.startLine - 2), match.endLine + 2];
  }
  const lines = normalizeToLf(source).split('\n');
  const idx = lines.findIndex((l) => l.includes(symbolName));
  if (idx >= 0) {
    const range = [Math.max(1, idx - 5), Math.min(lines.length, idx + 45)];
    matches?.set(symbolName,{startLine:range[0],endLine:range[1]});
    return range;
  }
  return null;
}
