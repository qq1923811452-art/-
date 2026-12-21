import zlib from 'node:zlib';
import { detectLineEnding, normalizeToLf, restoreLineEnding } from './paths.mjs';

/**
 * Computes a 2-hex-digit CRC32 hash of a line after stripping leading/trailing whitespace.
 * This matches the Selective Hashline protocol (line:hh|content).
 */
export function lineHash2(line) {
  const trimmed = String(line ?? '').trim();
  const crc = zlib.crc32(Buffer.from(trimmed, 'utf8')) >>> 0;
  return (crc & 0xff).toString(16).padStart(2, '0');
}

export function encodeSelectiveHashline(source, startLine = 1) {
  const lf = normalizeToLf(source);
  const lines = lf.split('\n');
  // Do not annotate phantom empty trailing element after final newline
  const hasTrailingNewline = lf.endsWith('\n');
  const limit = hasTrailingNewline ? lines.length - 1 : lines.length;
  const out = [];
  for (let i = 0; i < limit; i++) {
    const lineNo = startLine + i;
    const raw = lines[i];
    out.push(`${lineNo}:${lineHash2(raw)}|${raw}`);
  }
  return out.join('\n');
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

/**
 * Deterministically validates and applies Selective Hashline edits to a single file's content.
 * Each edit supports:
 *  - { start_anchor: "10:a1", end_anchor?: "12:b2", replacement: "..." } (replaces inclusive 1-based range)
 *  - { after_anchor: "10:a1", replacement: "..." } (inserts lines immediately after line 10)
 *  - { start_anchor: "0:00", replacement: "..." } or { insert_at_top: true, replacement: "..." }
 */
export function applyHashlineEdits(source, edits) {
  const { eol, hadTrailingNewline, lines } = splitPreservingFinalNewline(source);
  const ops = [];
  const failures = [];

  for (let idx = 0; idx < edits.length; idx++) {
    const edit = edits[idx];
    const replacementText = edit.replacement ?? edit.replace ?? '';
    const repLf = normalizeToLf(String(replacementText));
    const repLines = repLf === ''
      ? []
      : (repLf.endsWith('\n') ? repLf.slice(0, -1).split('\n') : repLf.split('\n'));

    try {
      if (edit.insert_at_top === true || edit.after_anchor === '0:00') {
        ops.push({ idx, startIdx: 0, deleteCount: 0, repLines });
        continue;
      }

      if (edit.after_anchor) {
        const after = parseAnchor(edit.after_anchor);
        if (after.line < 1 || after.line > lines.length) {
          failures.push({
            hunk_index: idx,
            reason: `after_anchor line ${after.line} out of bounds (file has ${lines.length} lines)`,
          });
          continue;
        }
        const actualHash = lineHash2(lines[after.line - 1]);
        if (actualHash !== after.hash) {
          failures.push({
            hunk_index: idx,
            reason: `Stale after_anchor ${edit.after_anchor}: disk line ${after.line} has hash ${actualHash}`,
            actual_line: `${after.line}:${actualHash}|${lines[after.line - 1]}`,
          });
          continue;
        }
        ops.push({ idx, startIdx: after.line, deleteCount: 0, repLines });
        continue;
      }

      const start = parseAnchor(edit.start_anchor);
      const end = edit.end_anchor ? parseAnchor(edit.end_anchor) : start;

      if (start.line < 1 || start.line > lines.length || end.line < start.line || end.line > lines.length) {
        failures.push({
          hunk_index: idx,
          reason: `Anchor range ${start.line}..${end.line} out of bounds (file has ${lines.length} lines)`,
        });
        continue;
      }

      const actualStartHash = lineHash2(lines[start.line - 1]);
      if (actualStartHash !== start.hash) {
        failures.push({
          hunk_index: idx,
          reason: `Stale start_anchor ${edit.start_anchor}: disk line ${start.line} has hash ${actualStartHash}`,
          actual_line: `${start.line}:${actualStartHash}|${lines[start.line - 1]}`,
        });
        continue;
      }

      const actualEndHash = lineHash2(lines[end.line - 1]);
      if (actualEndHash !== end.hash) {
        failures.push({
          hunk_index: idx,
          reason: `Stale end_anchor ${edit.end_anchor}: disk line ${end.line} has hash ${actualEndHash}`,
          actual_line: `${end.line}:${actualEndHash}|${lines[end.line - 1]}`,
        });
        continue;
      }

      ops.push({
        idx,
        startIdx: start.line - 1,
        deleteCount: end.line - start.line + 1,
        repLines,
      });
    } catch (err) {
      failures.push({
        hunk_index: idx,
        reason: err.message,
      });
    }
  }

  if (failures.length > 0) {
    return { ok: false, content: source, failures, appliedCount: 0 };
  }

  // Check overlapping edit intervals
  const sortedAsc = [...ops].sort((a, b) => a.startIdx - b.startIdx || a.idx - b.idx);
  for (let i = 1; i < sortedAsc.length; i++) {
    const prev = sortedAsc[i - 1];
    const curr = sortedAsc[i];
    const prevEnd = prev.startIdx + prev.deleteCount;
    if (curr.startIdx < prevEnd) {
      return {
        ok: false,
        content: source,
        failures: [{
          hunk_index: curr.idx,
          reason: `Overlapping Hashline edit ranges between hunk ${prev.idx} and hunk ${curr.idx}`,
        }],
        appliedCount: 0,
      };
    }
  }

  // Apply from bottom to top so earlier indices remain valid
  const nextLines = [...lines];
  const sortedDesc = [...ops].sort((a, b) => b.startIdx - a.startIdx || b.idx - a.idx);
  for (const op of sortedDesc) {
    nextLines.splice(op.startIdx, op.deleteCount, ...op.repLines);
  }

  const nextHadTrailing = hadTrailingNewline || (source.length === 0 && nextLines.length > 0);
  return {
    ok: true,
    content: joinPreservingFinalNewline(nextLines, eol, nextHadTrailing),
    failures: [],
    appliedCount: ops.length,
  };
}
