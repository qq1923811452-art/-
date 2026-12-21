import {readFile} from './bound-file.mjs';
import {assertNotSymlinkTarget, resolveInsideWorkspace, sha256Buffer} from '../server/lib/paths.mjs';
import {parseSource} from '../server/lib/treesitter.mjs';
import {assertVisibleHunk} from '../server/lib/visible-grants.mjs';

const owners = {
  javascript: ['function_declaration', 'generator_function_declaration', 'method_definition', 'arrow_function'],
  kotlin: ['function_declaration'],
  java: ['method_declaration', 'constructor_declaration'],
  c_sharp: ['method_declaration', 'constructor_declaration'],
  c: ['function_definition'],
  cpp: ['function_definition'],
  python: ['function_definition'],
};
owners.typescript = owners.tsx = owners.javascript;

// Only lift a function into syntax that belongs to that declaration alone.
function declaration(node) {
  if (node.type === 'arrow_function') {
    const binding = node.parent, statement = binding?.parent;
    if (binding?.type !== 'variable_declarator' || binding.childForFieldName('value')?.id !== node.id ||
        statement?.type !== 'lexical_declaration' || statement.namedChildCount !== 1) return null;
    node = statement;
  } else if (!node.namedChildren.some(n =>
    ['statement_block','block','function_body','constructor_body','compound_statement'].includes(n.type))) {
    return null;
  }
  if (['export_statement','decorated_definition'].includes(node.parent?.type)) return node.parent;
  if (node.parent?.type === 'template_declaration') return null;
  return node;
}

function cleanEdge(node,side) {
  // Some grammars attach a trailing comment *inside* a statement_block.
  while (node) {
    if (node.isExtra || node.type.includes('comment')) return false;
    node = node[side];
  }
  return true;
}

// Unlike symbol discovery, a write authorization must never use a text fallback.
async function indexBlocks(text, rel) {
  const parsed = await parseSource(text,rel);
  const index = new Map();
  if (!parsed) return index;
  const {tree,langName} = parsed;
  try {
    const types = owners[langName];
    if (!types || tree.rootNode.hasError) return index;
    for (const node of tree.rootNode.descendantsOfType(types)) {
      const decl = declaration(node);
      if (!decl) continue;
      const first = decl.startPosition.row + 1, last = decl.endPosition.row + 1;
      const left = text.lastIndexOf('\n',decl.startIndex-1) + 1;
      const right = text.indexOf('\n',decl.endIndex);
      // Whole-line replacement must not consume comments, siblings or enclosing syntax.
      const whole = cleanEdge(decl,'firstChild') && cleanEdge(decl,'lastChild') &&
        !/[^ \t]/.test(text.slice(left,decl.startIndex)) &&
        !/[^ \t]/.test(text.slice(decl.endIndex,right < 0 ? text.length : right));
      index.set(first, whole && !index.has(first) ? last : null);
    }
    return index;
  } finally { tree.delete(); }
}

export async function resolveBlocks(workspace, rel, grant, pending) {
  const file = resolveInsideWorkspace(workspace,rel);
  assertNotSymlinkTarget(workspace,file);
  const bytes = readFile(file,2 * 1024 * 1024);
  if (sha256Buffer(bytes) !== grant.sha) throw new Error('Rejected: STALE_CONFLICT');
  const text = new TextDecoder('utf-8',{fatal:true}).decode(bytes);
  if (/\0|\r(?!\n)/.test(text) || (text.includes('\r\n') && /(?<!\r)\n/.test(text))) {
    throw new Error('Ambiguous block source');
  }
  const lf = text.replaceAll('\r\n','\n');
  const lines = lf.split('\n');
  const index = await indexBlocks(lf,rel);
  for (const {hunk,line,occupied} of pending) {
    const first = parseInt(hunk.start_anchor,10);
    const last = index.get(first);
    if (!last || !grant.anchors.has(last)) throw new Error(`Line ${line}: expected one visible function`);
    hunk.end_anchor = grant.anchors.get(last).key;
    try { assertVisibleHunk(grant,hunk); }
    catch { throw new Error(`Line ${line}: block crosses a slice boundary`); }
    for (let n=first; n<=last; n++) {
      if (grant.anchors.get(n)?.text !== lines[n-1]) throw new Error(`Line ${line}: block source mismatch`);
      if (n === first) continue; // The raw parser has already reserved the start.
      if (occupied.has(n)) throw new Error(`Line ${line}: overlapping block edit`);
      occupied.add(n);
    }
  }
}
