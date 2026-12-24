// Only for native main XML after its digest and workspace binding have been checked.
import { lineHash2 } from './hashline.mjs';
import { sha256Buffer } from './paths.mjs';

function requireOk(ok, reason) {
  if (!ok) throw new Error(reason);
}

const coverageKeys = ['listed', 'list_truncated', 'eligible', 'analyzed', 'seeds', 'indexed_seeds', 'limit', 'analysis_truncated'];

export function coverageSummary(c) {
  const prefix = 'scope=eligible_static_only graph=';
  if (!c) return prefix + 'unknown';
  const complete = !c.list_truncated && !c.analysis_truncated &&
    c.analyzed === c.eligible && c.indexed_seeds === c.seeds;
  return prefix + (complete ? 'complete ' : 'partial ') + coverageKeys.map(k => `${k}=${c[k]}`).join(' ');
}

// Compare the entire canonical record, including spelling, ordering and state.
function validateCoverage(text) {
  if (text === coverageSummary()) return;
  requireOk(text.length <= 320, 'Invalid coverage');
  const fields = text.split(' ');
  const c = {};
  for (const [i, key] of coverageKeys.entries()) {
    const value = fields[i + 2]?.slice(key.length + 1);
    if (key.endsWith('_truncated')) c[key] = value === 'true';
    else {
      c[key] = Number(value);
      requireOk(Number.isSafeInteger(c[key]) && c[key] >= 0, 'Invalid coverage count');
    }
  }
  requireOk(text === coverageSummary(c), 'Invalid coverage');
}

const entities = { amp: '&', quot: '"', lt: '<', gt: '>', '#9': '\t', '#10': '\n', '#13': '\r' };
function decode(value) {
  requireOk(!/&(?!amp;|quot;|lt;|gt;|#9;|#10;|#13;)/.test(value), 'Invalid XML attribute');
  return value.replace(/&([^;]+);/g, (_, key) => entities[key]);
}

function readAnchors(body, ranges, count) {
  const anchors = new Map();
  if (count === 0 && !ranges && !body) return anchors;
  const spans = (ranges || `1-${count}`).split(',');
  const blocks = body.split('\n// ... [slice gap] ...\n');
  requireOk(spans.length === blocks.length, 'Slice count mismatch');
  for (const [i, span] of spans.entries()) {
    requireOk(/^[1-9]\d*-[1-9]\d*$/.test(span), 'Invalid slice range');
    const [first, last] = span.split('-').map(Number);
    const lines = blocks[i].split('\n');
    requireOk(first <= last && last <= count && lines.length === last - first + 1, 'Incomplete range');
    for (const [offset, row] of lines.entries()) {
      const n = first + offset;
      const text = row.slice(row.indexOf('|') + 1);
      const key = `${n}:${lineHash2(text)}`;
      requireOk(!anchors.has(n) && row.startsWith(key + '|'), 'Invalid or repeated visible anchor');
      anchors.set(n, { key, last, text });
    }
  }
  return anchors;
}

export function readMainGrants(xml, workspace, { slicesOnly = false } = {}) {
  return parseMain(xml, workspace, slicesOnly).files;
}

// The editor allows new paths, so it must distinguish an omitted path from
// a read-only one. Both restrictions come from the same verified XML bytes.
export function readEditorRestrictions(xml, workspace) {
  const key = path => process.platform === 'win32' ? path.toLowerCase() : path;
  const { files, skeletons } = parseMain(xml, workspace, true, key);
  return {
    isSkeleton: rel => skeletons.has(key(rel)),
    sliceFor: rel => files.get(key(rel)),
  };
}

function parseMain(xml, workspace, slicesOnly, key = path => path) {
  const open = /^<oneshot_bundle bundle_id="bnd_\d{14}_[0-9a-f]{6}" workspace="([^"<>\n]+)" edit_format="(?:selective_hashline|search_replace)" token_budget="\d+"(?: mixed_formats="true")?>\n/.exec(xml);
  requireOk(open, 'Expected native main XML');
  requireOk(decode(open[1]) === workspace, 'Canonical workspace moved; repack before continuing');
  let pos = open[0].length;
  function take(s) {
    requireOk(xml.startsWith(s, pos), 'Unexpected XML structure');
    pos += s.length;
  }
  // Consume all CDATA chunks before reading another tag, even in ignored metadata.
  function body(tag) {
    const chunks = [];
    do {
      take('<![CDATA[');
      const end = xml.indexOf(']]>', pos);
      requireOk(end !== -1, 'Unclosed CDATA');
      chunks.push(xml.slice(pos, end));
      pos = end + 3;
    } while (xml.startsWith('<![CDATA[', pos));
    take(`</${tag}>\n`);
    return chunks.join('');
  }
  if (xml.startsWith('  <repo_map>', pos)) {
    take('  <repo_map>');
    body('repo_map');
  }
  const outline = /  <outline path="[^"<>\n]+" readonly="true">/y;
  while (xml.startsWith('  <outline ', pos)) {
    outline.lastIndex = pos;
    requireOk(outline.test(xml), 'Unsupported outline');
    pos = outline.lastIndex;
    body('outline');
  }
  take('  <files>\n');
  const files = new Map(), skeletons = new Set(), seen = new Set();
  const header = /    <file path="([^"<>\n]+)" tier="(editable|skeleton)" sha256="([0-9a-f]{64})" total_lines="(\d+)"([^>\n]*)>/y;
  while (xml.startsWith('    <file ', pos)) {
    header.lastIndex = pos;
    const m = header.exec(xml);
    requireOk(m, 'Unsupported file header');
    pos = header.lastIndex;
    const [, raw, tier, sha, total, attrs] = m;
    const path = key(decode(raw)), count = Number(total);
    requireOk(!seen.has(path) && !path.split('/').some(p => !p || p === '.' || p === '..'), 'Invalid or duplicate path');
    seen.add(path);
    const content = body('file');
    if (tier === 'skeleton') {
      skeletons.add(path);
      continue;
    }
    const fields = /^ format="(selective_hashline|search_replace)"(?: ranges="([0-9,-]+)")?(?: redacted_lines="([0-9,]+)")?$/.exec(attrs);
    requireOk(fields && Number.isSafeInteger(count), 'Invalid editable header');
    const [, format, ranges, redacted] = fields;
    if (slicesOnly && (!ranges || format !== 'selective_hashline')) continue;
    let anchors = null;
    if (format === 'selective_hashline' && !redacted) {
      try {
        anchors = readAnchors(content, ranges, count);
      } catch (err) {
        // A native pack may repeat a line in overlapping slices. Keep this path
        // restricted with no grants, without blocking unrelated files in the core.
        if (!slicesOnly) throw err;
      }
    }
    files.set(path, { sha, format, sliced: !!ranges, count, anchors });
  }
  if (!seen.size) take('\n');
  take('  </files>\n');
  if (xml.startsWith('  <coverage ', pos)) {
    take('  <coverage readonly="true">');
    validateCoverage(body('coverage'));
  }
  take('</oneshot_bundle>\n');
  requireOk(pos === xml.length, 'Unexpected bundle end');
  return { files, skeletons };
}

// Each start anchor stores its own segment end. Two visible endpoints do not authorize the gap.
export function assertVisibleHunk(file, hunk) {
  requireOk(file?.anchors && hunk && !hunk.insert_at_top, 'Expected visible, unredacted Hashline edit');
  const anchor = key => {
    requireOk(typeof key === 'string', 'Missing visible anchor');
    const n = Number(key.split(':', 1)[0]);
    requireOk(file.anchors.get(n)?.key === key, 'Anchor not visible in original XML');
    return n;
  };
  if (hunk.after_anchor != null) {
    requireOk(hunk.start_anchor == null && hunk.end_anchor == null, 'Conflicting anchors');
    const n = anchor(hunk.after_anchor);
    requireOk(n < file.anchors.get(n).last || n === file.count, 'Insertion at hidden boundary');
    return;
  }
  const first = anchor(hunk.start_anchor);
  const last = anchor(hunk.end_anchor ?? hunk.start_anchor);
  requireOk(first <= last && last <= file.anchors.get(first).last, 'Edit crosses a slice boundary');
}

export function assertVisibleEdits(file, hunks, originalBuf) {
  requireOk(file?.anchors && Array.isArray(hunks) && hunks.length, 'Missing visible Hashline edits');
  for (const [offset, hunk] of hunks.entries()) {
    try {
      assertVisibleHunk(file, hunk);
    } catch (err) {
      err.hunkOffset = offset;
      throw err;
    }
  }
  if (!file.sliced) return;
  requireOk(Buffer.isBuffer(originalBuf) && sha256Buffer(originalBuf) === file.sha, 'STALE_CONFLICT: slice snapshot changed');
  // Consume exactly one optional BOM, as the writer restores it separately.
  const text = new TextDecoder('utf-8', { fatal: true, ignoreBOM: false }).decode(originalBuf);
  requireOk(!text.startsWith('\uFEFF'), 'Repeated BOM in sliced file');
  // The existing writer joins the entire file with one EOL. Refuse hidden byte changes.
  requireOk(!/\r(?!\n)/.test(text) &&
    !(text.includes('\r\n') && /(?<!\r)\n/.test(text)), 'Unsupported or mixed line endings in sliced file');
  const rows = text.replace(/\r\n/g, '\n').split('\n');
  if (rows.at(-1) === '') rows.pop();
  requireOk(rows.length === file.count, 'Slice source length mismatch');
  for (const [n, anchor] of file.anchors) {
    requireOk(anchor.text === rows[n-1], 'Visible row does not match the bound source');
  }
  if (!text.endsWith('\n')) {
    // Removing the entire unterminated tail would strip the preceding hidden line's newline.
    const deletions = new Map();
    for (const h of hunks) {
      if (h.start_anchor && (typeof h.replacement === 'string' ? h.replacement : h.replace) === '') {
        deletions.set(parseInt(h.end_anchor ?? h.start_anchor, 10), parseInt(h.start_anchor, 10));
      }
    }
    let n = file.count;
    while (deletions.has(n)) n = deletions.get(n) - 1;
    requireOk(n === file.count || !n || file.anchors.has(n), 'Deletion would change a hidden line ending');
  }
}
