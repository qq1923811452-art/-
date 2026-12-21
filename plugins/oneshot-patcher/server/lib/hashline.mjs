import zlib from 'node:zlib';
import { detectLineEnding, normalizeToLf, restoreLineEnding } from './paths.mjs';
import { redactSecrets } from './secrets.mjs';

const HASHLINE_PREFIX_RE = /^(\d+):([0-9a-f]{2})\|/;

/**
 * Computes a 2-hex-digit CRC32 hash of a line after stripping leading/trailing whitespace.
 * Matches the Selective Hashline protocol (line:hh|content).
 */
export function lineHash2(line) {
  const trimmed = String(line ?? '').trim();
  const crc = zlib.crc32(Buffer.from(trimmed, 'utf8')) >>> 0;
  return (crc & 0xff).toString(16).padStart(2, '0');
}

/**
 * Encodes an explicit array of logical lines directly so trailing real blank lines
 * inside a slice always keep their `line:00|` anchors (F06).
 */
export function encodeSelectiveHashlineLines(lines, startLine = 1) {
  const out = [];
  for (let i = 0; i < lines.length; i++) {
    const lineNo = startLine + i;
    const raw = lines[i];
    out.push(`${lineNo}:${lineHash2(raw)}|${raw}`);
  }
  return out.join('\n');
}

export function encodeSelectiveHashline(source, startLine = 1) {
  const lf = normalizeToLf(source);
  if (lf.length === 0) return '';
  // Do not annotate phantom empty trailing element after final file-ending newline
  const body = lf.endsWith('\n') ? lf.slice(0, -1) : lf;
  return encodeSelectiveHashlineLines(body.split('\n'), startLine);
}

export function parseAnchor(anchor) {
  if (typeof anchor !== 'string') {
    throw new Error(`Invalid anchor (must be string "line:hh"): ${String(anchor)}`);
  }
  const m = anchor.trim().match(/^(\d+):([0-9a-fA-F]{2})$/);
  if (!m) {
    throw new Error(`Malformed Hashline anchor "${anchor}" (expected "line:hh", e.g. "42:f1")`);
  }
  return { line: Number(m[1]), hash: m[2].toLowerCase() };
}

function splitPreservingFinalNewline(source) {
  const eol = detectLineEnding(source);
  const lf = normalizeToLf(source);
  const hadTrailingNewline = lf.endsWith('\n');
  const lines = hadTrailingNewline ? lf.slice(0, -1).split('\n') : (lf.length === 0 ? [] : lf.split('\n'));
  return { eol, hadTrailingNewline, lines };
}

function joinPreservingFinalNewline(lines, eol, hadTrailingNewline) {
  if (lines.length === 0) return '';
  const body = lines.join('\n') + (hadTrailingNewline ? '\n' : '');
  return restoreLineEnding(body, eol);
}

export function buildHashlineWindow(displayLines, centerLine, radius = 8) {
  if (displayLines.length === 0) return { from_line: 0, to_line: 0, snippet: '' };
  const c = Math.max(1, Math.min(displayLines.length, centerLine || 1));
  const from = Math.max(1, c - radius);
  const to = Math.min(displayLines.length, c + radius);
  const out = [];
  for (let ln = from; ln <= to; ln++) {
    const safeLine = displayLines[ln - 1];
    out.push(`${ln}:${lineHash2(safeLine)}|${safeLine}`);
  }
  return { from_line: from, to_line: to, snippet: out.join('\n') };
}

function maybeStripEchoedHashlinePrefixes(repLines, targetLines) {
  const nonEmpty = repLines.filter((l) => l.length > 0);
  if (nonEmpty.length === 0) return { lines: repLines, stripped: false };
  if (!nonEmpty.every((l) => HASHLINE_PREFIX_RE.test(l))) {
    return { lines: repLines, stripped: false };
  }
  // Never strip if target source itself contains literal Hashline lines (e.g. test fixtures)
  if (targetLines.some((l) => HASHLINE_PREFIX_RE.test(l))) {
    return { lines: repLines, stripped: false };
  }
  return {
    lines: repLines.map((l) => (l.length > 0 ? l.replace(HASHLINE_PREFIX_RE, '') : l)),
    stripped: true,
  };
}

/**
 * Deterministically validates and applies Selective Hashline edits to a single file's content.
 * Outward diagnostics (local_window, actual_line, displayed hashes) are ALWAYS built from
 * full-file pre-redacted source so secrets are never leaked in error responses.
 */
export function applyHashlineEdits(source, edits, { redactedSource = null } = {}) {
  const { eol, hadTrailingNewline, lines } = splitPreservingFinalNewline(source);
  const safeRedactedText = redactedSource !== null ? redactedSource : redactSecrets(source).text;
  const displayLines = splitPreservingFinalNewline(safeRedactedText).lines;

  if (!Array.isArray(edits) || edits.length === 0) {
    return {
      ok: false,
      content: source,
      failures: [{ hunk_index: 0, reason: 'Empty Hashline hunks list is not allowed.' }],
      appliedCount: 0,
      appliedSpans: [],
      strippedPrefixCount: 0,
    };
  }

  const ops = [];
  const failures = [];
  let strippedPrefixCount = 0;

  function displayLineAt(lineIdx) {
    return lineIdx >= 0 && lineIdx < displayLines.length ? displayLines[lineIdx] : '';
  }

  function displayHashAt(lineIdx) {
    return lineHash2(displayLineAt(lineIdx));
  }

  function matchesLineHash(lineIdx, expectedHash) {
    const rawHash = lineHash2(lines[lineIdx]);
    if (rawHash === expectedHash) return { ok: true, displayHash: displayHashAt(lineIdx) };
    if (lineIdx < displayLines.length) {
      const redHash = lineHash2(displayLines[lineIdx]);
      if (redHash === expectedHash) return { ok: true, displayHash: redHash };
    }
    return { ok: false, displayHash: displayHashAt(lineIdx) };
  }

  for (let idx = 0; idx < edits.length; idx++) {
    const edit = edits[idx];
    const metaFields = edit && typeof edit === 'object' && Number.isInteger(edit._entryIndex)
      ? { entry_index: edit._entryIndex, hunk_index: edit._hunkIndex ?? idx }
      : { hunk_index: idx };

    if (!edit || typeof edit !== 'object') {
      failures.push({ ...metaFields, reason: 'Invalid Hashline edit object.' });
      continue;
    }

    const hasReplacement = typeof edit.replacement === 'string' || typeof edit.replace === 'string';
    if (!hasReplacement) {
      failures.push({
        ...metaFields,
        reason: 'Missing required "replacement" (or "replace") string; pass explicit "" to delete matched lines.',
      });
      continue;
    }

    const hasInsertTop = edit.insert_at_top === true;
    const hasAfter = edit.after_anchor !== undefined && edit.after_anchor !== null && edit.after_anchor !== '';
    const hasStart = edit.start_anchor !== undefined && edit.start_anchor !== null && edit.start_anchor !== '';
    const hasEnd = edit.end_anchor !== undefined && edit.end_anchor !== null && edit.end_anchor !== '';

    if (hasInsertTop && (hasAfter || hasStart || hasEnd)) {
      failures.push({
        ...metaFields,
        reason: 'Conflicting anchor fields: insert_at_top cannot be combined with start_anchor, end_anchor, or after_anchor.',
      });
      continue;
    }
    if (hasAfter && (hasStart || hasEnd)) {
      failures.push({
        ...metaFields,
        reason: 'Conflicting anchor fields: after_anchor cannot be combined with start_anchor or end_anchor.',
      });
      continue;
    }
    if (hasEnd && !hasStart) {
      failures.push({
        ...metaFields,
        reason: 'Invalid anchor fields: end_anchor requires start_anchor.',
      });
      continue;
    }
    if (!hasInsertTop && !hasAfter && !hasStart) {
      failures.push({
        ...metaFields,
        reason: 'Missing anchor: provide start_anchor, after_anchor, or insert_at_top: true.',
      });
      continue;
    }

    const replacementText = typeof edit.replacement === 'string' ? edit.replacement : edit.replace;
    const repLf = normalizeToLf(replacementText);
    const rawRepLines = repLf === ''
      ? []
      : (repLf.endsWith('\n') ? repLf.slice(0, -1).split('\n') : repLf.split('\n'));

    try {
      if (
        hasInsertTop ||
        edit.after_anchor === '0:00' ||
        (edit.start_anchor === '0:00' && !hasEnd)
      ) {
        const cleaned = maybeStripEchoedHashlinePrefixes(rawRepLines, lines.slice(0, 3));
        if (cleaned.stripped) strippedPrefixCount++;
        ops.push({ idx, startIdx: 0, deleteCount: 0, repLines: cleaned.lines, metaFields });
        continue;
      }

      if (hasAfter) {
        const after = parseAnchor(edit.after_anchor);
        if (after.line < 1 || after.line > lines.length) {
          failures.push({
            ...metaFields,
            failure_line: after.line,
            reason: `after_anchor line ${after.line} out of bounds (file has ${lines.length} lines)`,
            local_window: buildHashlineWindow(displayLines, after.line),
          });
          continue;
        }
        const check = matchesLineHash(after.line - 1, after.hash);
        if (!check.ok) {
          failures.push({
            ...metaFields,
            failure_line: after.line,
            stale_anchor_kind: 'after_anchor',
            stale_anchor_value: edit.after_anchor,
            reason: `Stale after_anchor ${edit.after_anchor}: disk line ${after.line} has hash ${check.displayHash}`,
            actual_line: `${after.line}:${check.displayHash}|${displayLineAt(after.line - 1)}`,
            local_window: buildHashlineWindow(displayLines, after.line),
          });
          continue;
        }
        const cleaned = maybeStripEchoedHashlinePrefixes(rawRepLines, [lines[after.line - 1]]);
        if (cleaned.stripped) strippedPrefixCount++;
        ops.push({ idx, startIdx: after.line, deleteCount: 0, repLines: cleaned.lines, metaFields });
        continue;
      }

      const start = parseAnchor(edit.start_anchor);
      const end = hasEnd ? parseAnchor(edit.end_anchor) : start;

      if (start.line < 1 || start.line > lines.length || end.line < start.line || end.line > lines.length) {
        failures.push({
          ...metaFields,
          failure_line: start.line,
          reason: `Anchor range ${start.line}..${end.line} out of bounds (file has ${lines.length} lines)`,
          local_window: buildHashlineWindow(displayLines, start.line),
        });
        continue;
      }

      const startCheck = matchesLineHash(start.line - 1, start.hash);
      if (!startCheck.ok) {
        failures.push({
          ...metaFields,
          failure_line: start.line,
          stale_anchor_kind: 'start_anchor',
          stale_anchor_value: edit.start_anchor,
          reason: `Stale start_anchor ${edit.start_anchor}: disk line ${start.line} has hash ${startCheck.displayHash}`,
          actual_line: `${start.line}:${startCheck.displayHash}|${displayLineAt(start.line - 1)}`,
          local_window: buildHashlineWindow(displayLines, start.line),
        });
        continue;
      }

      const endCheck = matchesLineHash(end.line - 1, end.hash);
      if (!endCheck.ok) {
        failures.push({
          ...metaFields,
          failure_line: end.line,
          stale_anchor_kind: 'end_anchor',
          stale_anchor_value: edit.end_anchor,
          reason: `Stale end_anchor ${edit.end_anchor}: disk line ${end.line} has hash ${endCheck.displayHash}`,
          actual_line: `${end.line}:${endCheck.displayHash}|${displayLineAt(end.line - 1)}`,
          local_window: buildHashlineWindow(displayLines, end.line),
        });
        continue;
      }

      const targetSlice = lines.slice(start.line - 1, end.line);
      const cleaned = maybeStripEchoedHashlinePrefixes(rawRepLines, targetSlice);
      if (cleaned.stripped) strippedPrefixCount++;

      ops.push({
        idx,
        startIdx: start.line - 1,
        deleteCount: end.line - start.line + 1,
        repLines: cleaned.lines,
        metaFields,
      });
    } catch (err) {
      failures.push({
        ...metaFields,
        reason: err.message,
      });
    }
  }

  if (failures.length > 0) {
    return { ok: false, content: source, failures, appliedCount: 0, appliedSpans: [], strippedPrefixCount };
  }

  // Insertions at a replacement's left edge consume no source lines. Splice in exact reverse.
  const sortedAsc = [...ops].sort((a, b) =>
    a.startIdx - b.startIdx || a.deleteCount - b.deleteCount || a.idx - b.idx);
  for (let i = 1; i < sortedAsc.length; i++) {
    const prev = sortedAsc[i - 1];
    const curr = sortedAsc[i];
    const prevEnd = prev.startIdx + prev.deleteCount;
    if (curr.startIdx < prevEnd) {
      return {
        ok: false,
        content: source,
        failures: [{
          ...curr.metaFields,
          reason: `Overlapping Hashline edit ranges between hunk ${prev.idx} and hunk ${curr.idx}`,
        }],
        appliedCount: 0,
        appliedSpans: [],
        strippedPrefixCount,
      };
    }
  }

  const appliedSpans = sortedAsc.map((op) => ({
    origSlice: lines.slice(op.startIdx, op.startIdx + op.deleteCount),
    repSlice: op.repLines,
  }));

  const nextLines = [...lines];
  for (let i = sortedAsc.length - 1; i >= 0; i--) {
    const op = sortedAsc[i];
    nextLines.splice(op.startIdx, op.deleteCount, ...op.repLines);
  }

  const nextHadTrailing = hadTrailingNewline || (source.length === 0 && nextLines.length > 0);
  return {
    ok: true,
    content: joinPreservingFinalNewline(nextLines, eol, nextHadTrailing),
    failures: [],
    appliedCount: ops.length,
    appliedSpans,
    strippedPrefixCount,
  };
}
