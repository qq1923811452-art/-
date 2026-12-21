import { detectLineEnding, normalizeToLf, restoreLineEnding } from './paths.mjs';
import { redactSecrets } from './secrets.mjs';

const MAX_CHAR_LEVENSHTEIN_LEN = 3500;

/**
 * Strict deterministic line-state-machine parser for SEARCH/REPLACE blocks.
 * Supports empty REPLACE blocks (explicit deletion), intentional blank-line replacements,
 * multiple consecutive blocks, and optional `:start_line:N` hints.
 * Rejects truncated/unclosed blocks at EOF, unexpected control markers inside blocks (B12),
 * and empty diffs without valid blocks.
 */
export function parseSearchReplaceBlocks(rawText) {
  const lf = normalizeToLf(String(rawText ?? ''));
  if (lf.trim().length === 0) {
    throw new Error('Malformed SEARCH/REPLACE diff: empty diff string.');
  }

  const lines = lf.split('\n');
  const blocks = [];
  let state = 'IDLE';
  let searchLines = [];
  let replaceLines = [];

  for (let i = 0; i < lines.length; i++) {
    const line = lines[i];
    if (state === 'IDLE') {
      if (line === '<<<<<<< SEARCH') {
        state = 'SEARCH';
        searchLines = [];
        replaceLines = [];
      } else if (line === '=======' || line === '>>>>>>> REPLACE') {
        throw new Error(`Malformed SEARCH/REPLACE diff: unexpected "${line}" outside block at line ${i + 1}.`);
      }
    } else if (state === 'SEARCH') {
      if (line === '=======') {
        state = 'REPLACE';
      } else if (line === '<<<<<<< SEARCH' || line === '>>>>>>> REPLACE') {
        throw new Error(
          `Malformed SEARCH/REPLACE diff: unexpected "${line}" inside SEARCH block at line ${i + 1} (missing "=======").`,
        );
      } else {
        searchLines.push(line);
      }
    } else if (state === 'REPLACE') {
      if (line === '>>>>>>> REPLACE') {
        let startLine = null;
        if (searchLines.length > 0) {
          const hintMatch = searchLines[0].match(/^:start_line:(\d+)$/);
          if (hintMatch) {
            startLine = Number(hintMatch[1]);
            searchLines.shift();
            if (searchLines[0] === '-------') searchLines.shift();
          }
        }
        let replaceText;
        if (replaceLines.length === 0) {
          replaceText = '';
        } else if (replaceLines[replaceLines.length - 1] === '') {
          // Preserve explicit trailing blank line across newline-stripping split
          replaceText = replaceLines.join('\n') + '\n';
        } else {
          replaceText = replaceLines.join('\n');
        }
        blocks.push({
          search: searchLines.join('\n'),
          replace: replaceText,
          start_line: startLine,
        });
        state = 'IDLE';
      } else if (line === '<<<<<<< SEARCH' || line === '=======') {
        throw new Error(
          `Malformed SEARCH/REPLACE diff: unexpected "${line}" inside REPLACE block at line ${i + 1} (missing ">>>>>>> REPLACE" before next block).`,
        );
      } else {
        replaceLines.push(line);
      }
    }
  }

  if (state !== 'IDLE') {
    const expected = state === 'SEARCH' ? '=======' : '>>>>>>> REPLACE';
    throw new Error(`Malformed SEARCH/REPLACE diff: truncated block before EOF (missing "${expected}").`);
  }
  if (blocks.length === 0) {
    throw new Error('Malformed SEARCH/REPLACE diff: no valid SEARCH/REPLACE blocks found.');
  }

  return blocks;
}

function leadingWhitespace(line) {
  const m = String(line || '').match(/^([ \t]*)/);
  return m ? m[1] : '';
}

function detectSpaceIndentUnit(lines, fallback = 2) {
  const spaceWidths = [];
  for (const line of lines) {
    if (!line || line.trim().length === 0) continue;
    const ws = leadingWhitespace(line);
    if (ws.length > 0 && !ws.includes('\t')) {
      spaceWidths.push(ws.length);
    }
  }
  if (spaceWidths.length === 0) return fallback;
  const uniq = [...new Set(spaceWidths)].sort((a, b) => a - b);
  let minDelta = Infinity;
  for (let i = 1; i < uniq.length; i++) {
    const d = uniq[i] - uniq[i - 1];
    if (d > 0 && d < minDelta) minDelta = d;
  }
  if (minDelta >= 2 && minDelta <= 8) return minDelta;
  if (uniq[0] >= 2 && uniq[0] <= 8) return uniq[0];
  return fallback;
}

function indentToColumns(ws, tabWidth) {
  let cols = 0;
  for (let i = 0; i < ws.length; i++) {
    cols += ws[i] === '\t' ? tabWidth : 1;
  }
  return cols;
}

function reindentReplacement(replaceLines, searchLines, matchedFileLines) {
  const firstSearchIdx = searchLines.findIndex((l) => l.trim().length > 0);
  const firstFileIdx = matchedFileLines.findIndex((l) => l.trim().length > 0);
  if (firstSearchIdx < 0 || firstFileIdx < 0) return replaceLines;

  const searchIndent = leadingWhitespace(searchLines[firstSearchIdx]);
  const fileIndent = leadingWhitespace(matchedFileLines[firstFileIdx]);
  if (searchIndent === fileIndent) return replaceLines;

  const fileUsesTabs = fileIndent.includes('\t');
  const searchUsesTabs = searchIndent.includes('\t');
  const searchSpaceUnit = detectSpaceIndentUnit([...searchLines, ...replaceLines], 2);
  const fileSpaceUnit = detectSpaceIndentUnit(matchedFileLines, searchSpaceUnit);
  const searchBaseCols = indentToColumns(searchIndent, searchSpaceUnit);
  const fileBaseCols = indentToColumns(fileIndent, fileSpaceUnit);

  return replaceLines.map((line) => {
    if (line.trim().length === 0) return '';
    const lineIndent = leadingWhitespace(line);
    const content = line.slice(lineIndent.length);

    if (lineIndent.startsWith(searchIndent)) {
      let extra = lineIndent.slice(searchIndent.length);
      if (fileUsesTabs && !searchUsesTabs) {
        const extraSpaces = extra.length;
        const tabCount = Math.floor(extraSpaces / searchSpaceUnit);
        const remSpaces = extraSpaces % searchSpaceUnit;
        extra = '\t'.repeat(tabCount) + ' '.repeat(remSpaces);
      } else if (!fileUsesTabs && searchUsesTabs) {
        extra = extra.replace(/\t/g, ' '.repeat(fileSpaceUnit));
      } else if (!fileUsesTabs && !searchUsesTabs && searchSpaceUnit !== fileSpaceUnit && extra.length > 0) {
        const levels = Math.floor(extra.length / searchSpaceUnit);
        const rem = extra.length % searchSpaceUnit;
        extra = ' '.repeat(levels * fileSpaceUnit + rem);
      }
      return fileIndent + extra + content;
    }

    // Dedented or mixed-whitespace line: compute relative level shift without ever slicing content
    const lineCols = indentToColumns(lineIndent, searchSpaceUnit);
    const deltaLevels = (lineCols - searchBaseCols) / searchSpaceUnit;
    if (fileUsesTabs) {
      const targetTabs = Math.max(0, Math.round(fileBaseCols / fileSpaceUnit + deltaLevels));
      return '\t'.repeat(targetTabs) + content;
    }
    const targetSpaces = Math.max(0, Math.round(fileBaseCols + deltaLevels * fileSpaceUnit));
    return ' '.repeat(targetSpaces) + content;
  });
}

/**
 * Ukkonen banded Levenshtein distance with early-abort above maxDist.
 * Mathematically exact for all pairs with distance <= maxDist, 50x-200x faster on mismatches.
 */
function boundedLevenshteinDistance(a, b, maxDist) {
  if (a === b) return 0;
  let s1 = a;
  let s2 = b;
  if (s1.length < s2.length) {
    s1 = b;
    s2 = a;
  }
  const m = s1.length;
  const n = s2.length;
  if (m - n > maxDist) return maxDist + 1;
  if (n === 0) return m;

  const INF = maxDist + 1;
  let prev = new Uint32Array(n + 1);
  let curr = new Uint32Array(n + 1);
  for (let j = 0; j <= n; j++) prev[j] = j <= maxDist ? j : INF;

  for (let i = 1; i <= m; i++) {
    const jStart = Math.max(1, i - maxDist);
    const jEnd = Math.min(n, i + maxDist);
    curr.fill(INF, Math.max(0, jStart - 1), Math.min(n + 1, jEnd + 2));
    curr[0] = i <= maxDist ? i : INF;
    let rowMin = curr[0];
    const ch1 = s1.charCodeAt(i - 1);

    for (let j = jStart; j <= jEnd; j++) {
      const cost = ch1 === s2.charCodeAt(j - 1) ? 0 : 1;
      const del = prev[j] + 1;
      const ins = curr[j - 1] + 1;
      const sub = prev[j - 1] + cost;
      const val = del < ins ? (del < sub ? del : sub) : (ins < sub ? ins : sub);
      curr[j] = val;
      if (val < rowMin) rowMin = val;
    }
    if (rowMin > maxDist) return INF;
    const tmp = prev;
    prev = curr;
    curr = tmp;
  }
  return prev[n];
}

function boundedStringSimilarity(a, b, minSimilarity) {
  const maxLen = Math.max(a.length, b.length);
  if (maxLen === 0) return 1;
  const maxDist = Math.floor(maxLen * (1 - minSimilarity));
  const dist = boundedLevenshteinDistance(a, b, maxDist);
  if (dist > maxDist) return -1;
  return 1 - dist / maxLen;
}

function boundedLongLineSimilarity(a, b) {
  const maxL = Math.max(a.length, b.length);
  if (maxL === 0) return 1;
  const minL = Math.min(a.length, b.length);
  let prefix = 0;
  while (prefix < minL && a.charCodeAt(prefix) === b.charCodeAt(prefix)) prefix++;
  let suffix = 0;
  while (
    suffix < minL - prefix &&
    a.charCodeAt(a.length - 1 - suffix) === b.charCodeAt(b.length - 1 - suffix)
  ) {
    suffix++;
  }
  return (prefix + suffix) / maxL;
}

/**
 * Line-aligned similarity: compares searchTrimmed[i] with windowTrimmed[i].
 * Prevents false ambiguity from 1-line-shifted windows of long unique blocks,
 * handles long lines (> 600 chars) cleanly via bounded Levenshtein / O(L) prefix-suffix scoring,
 * and accurately scores genuinely repetitive overlapping candidates.
 */
function lineLevelSimilarity(searchTrimmed, windowTrimmed, minSimilarity) {
  const total = searchTrimmed.length;
  if (total === 0) return 0;
  const lineThresh = Math.max(0.5, minSimilarity - 0.15);
  let exactChars = 0;
  let totalChars = 0;
  for (let i = 0; i < total; i++) {
    const a = searchTrimmed[i];
    const b = windowTrimmed[i];
    const maxL = Math.max(a.length, b.length);
    totalChars += maxL || 1;
    if (a === b) {
      exactChars += maxL || 1;
    } else if (maxL > 0 && maxL <= MAX_CHAR_LEVENSHTEIN_LEN) {
      const sim = boundedStringSimilarity(a, b, lineThresh);
      if (sim > 0) exactChars += sim * maxL;
    } else if (maxL > MAX_CHAR_LEVENSHTEIN_LEN) {
      const sim = boundedLongLineSimilarity(a, b);
      if (sim >= lineThresh) exactChars += sim * maxL;
    }
  }
  return totalChars > 0 ? exactChars / totalChars : 0;
}

function pickUniqueOrHinted(matches, startLineHint) {
  if (matches.length === 0) return { found: false };
  if (matches.length === 1) return { found: true, index: matches[0] };
  if (Number.isInteger(startLineHint) && startLineHint > 0) {
    const targetIdx = startLineHint - 1;
    const sorted = [...matches].sort((a, b) => Math.abs(a - targetIdx) - Math.abs(b - targetIdx));
    const d0 = Math.abs(sorted[0] - targetIdx);
    const d1 = Math.abs(sorted[1] - targetIdx);
    if (d0 < d1) {
      return { found: true, index: sorted[0] };
    }
  }
  return { found: false, ambiguous: true, candidates: matches.map((i) => i + 1) };
}

function findLineMatches(fileLines, searchLines, comparator) {
  const matches = [];
  const winLen = searchLines.length;
  if (winLen === 0 || winLen > fileLines.length) return matches;

  for (let i = 0; i <= fileLines.length - winLen; i++) {
    let ok = true;
    for (let j = 0; j < winLen; j++) {
      if (!comparator(fileLines[i + j], searchLines[j])) {
        ok = false;
        break;
      }
    }
    if (ok) matches.push(i);
  }
  return matches;
}

function findMiddleOutFuzzyMatch(fileLines, searchLines, startLineHint, minSimilarity = 0.92) {
  const winLen = searchLines.length;
  if (winLen === 0 || winLen > fileLines.length) return { found: false };

  const searchTrimmed = searchLines.map((l) => l.trim());
  const searchNorm = searchTrimmed.join('\n');
  if (searchNorm.length === 0) return { found: false };

  const fileTrimmed = fileLines.map((l) => l.trim());
  const maxStart = fileLines.length - winLen;
  const center = Number.isInteger(startLineHint) && startLineHint > 0
    ? Math.max(0, Math.min(maxStart, startLineHint - 1))
    : Math.floor(maxStart / 2);

  // Build middle-out candidate index order
  const order = [];
  for (let delta = 0; delta <= maxStart; delta++) {
    const up = center - delta;
    const down = center + delta;
    if (up >= 0 && up <= maxStart) order.push(up);
    if (delta > 0 && down >= 0 && down <= maxStart) order.push(down);
  }

  const bounded = fileLines.length > 1500 && Number.isInteger(startLineHint);
  const scanLimit = bounded ? Math.min(400, order.length) : order.length;
  const scannedSlice = order.slice(0, scanLimit);
  const searchScope = {
    bounded,
    from_line: scannedSlice.length > 0 ? Math.min(...scannedSlice) + 1 : 1,
    to_line: scannedSlice.length > 0 ? Math.max(...scannedSlice) + winLen : fileLines.length,
  };

  const useLineFallback = searchNorm.length > MAX_CHAR_LEVENSHTEIN_LEN;
  let bestScore = -1;
  let bestIdx = -1;
  let secondScore = -1;
  let secondIdx = -1;

  for (let k = 0; k < scanLimit; k++) {
    const idx = order[k];
    const windowTrimmed = fileTrimmed.slice(idx, idx + winLen);
    const windowNorm = windowTrimmed.join('\n');

    // Quick length ratio pre-filter to skip obviously unrelated blocks
    const lenMax = Math.max(searchNorm.length, windowNorm.length);
    const lenMin = Math.min(searchNorm.length, windowNorm.length);
    if (lenMax > 0 && lenMin / lenMax < minSimilarity - 0.02) continue;

    let sim;
    if (useLineFallback) {
      sim = lineLevelSimilarity(searchTrimmed, windowTrimmed, minSimilarity);
    } else {
      const wholeSim = boundedStringSimilarity(searchNorm, windowNorm, minSimilarity);
      if (wholeSim < minSimilarity) continue;
      if (winLen === 1) {
        // For a single-line search, wholeSim IS exact line-aligned similarity (avoids B13 regression)
        sim = wholeSim;
      } else {
        // Combine whole-block similarity with line-aligned similarity so:
        // 1. Overlapping equally good repetitive locations compete fairly (R15)
        // 2. A 1-line shift of a long unique block scores low on line alignment (B16)
        const lineSim = lineLevelSimilarity(searchTrimmed, windowTrimmed, minSimilarity);
        sim = Math.min(wholeSim, lineSim);
      }
    }

    if (sim < minSimilarity) continue;

    if (sim > bestScore) {
      if (bestIdx >= 0) {
        secondScore = bestScore;
        secondIdx = bestIdx;
      }
      bestScore = sim;
      bestIdx = idx;
    } else if (idx !== bestIdx && sim > secondScore) {
      secondScore = sim;
      secondIdx = idx;
    }
  }

  if (bestScore >= minSimilarity) {
    if (secondScore >= minSimilarity && bestScore - secondScore < 0.015) {
      return {
        found: false,
        ambiguous: true,
        candidates: [bestIdx + 1, secondIdx + 1].sort((a, b) => a - b),
        bestScore: Number(bestScore.toFixed(4)),
        secondScore: Number(secondScore.toFixed(4)),
        searchScope,
      };
    }
    return {
      found: true,
      index: bestIdx,
      similarity: Number(bestScore.toFixed(4)),
      searchScope,
    };
  }

  return { found: false, bestScore: bestScore > 0 ? Number(bestScore.toFixed(4)) : 0, searchScope };
}

export function buildLocalWindow(displayLines, startLineHint, radius = 8) {
  if (displayLines.length === 0) return { from_line: 0, to_line: 0, snippet: '' };
  const center = Number.isInteger(startLineHint) && startLineHint > 0
    ? Math.max(1, Math.min(displayLines.length, startLineHint))
    : 1;
  const from = Math.max(1, center - radius);
  const to = Math.min(displayLines.length, center + radius);
  const snippet = [];
  for (let ln = from; ln <= to; ln++) {
    snippet.push(`${ln}|${displayLines[ln - 1]}`);
  }
  return { from_line: from, to_line: to, snippet: snippet.join('\n') };
}

function splitLinesPreservingFinalNewline(text) {
  const lf = normalizeToLf(String(text ?? ''));
  const hadTrailingNewline = lf.endsWith('\n');
  const lines = hadTrailingNewline ? lf.slice(0, -1).split('\n') : (lf.length === 0 ? [] : lf.split('\n'));
  return { hadTrailingNewline, lines };
}

/**
 * 4-tier cascading fuzzy matcher for SEARCH/REPLACE edits:
 *   Tier 1: Exact line-by-line match
 *   Tier 2: Trailing-whitespace-insensitive match
 *   Tier 3: Indentation-insensitive match with automatic relative re-indentation
 *   Tier 4: Middle-out line-hinted banded Levenshtein + line-aligned fuzzy match (>= 0.92, unique best)
 *
 * Outward local_window diagnostics ALWAYS reflect the original pre-redacted disk source
 * (never leaking plaintext secrets and never displaying discarded in-memory batch mutations).
 */
export function applySearchReplaceEdits(
  source,
  rawEdits,
  { minFuzzySimilarity = 0.92, redactedSource = null } = {},
) {
  const eol = detectLineEnding(source);
  const { hadTrailingNewline, lines } = splitLinesPreservingFinalNewline(source);

  // Pre-redact full original disk source BEFORE any mutations so local_window is safe & disk-accurate
  const safeRedactedText = redactedSource !== null ? redactedSource : redactSecrets(source).text;
  const diskDisplayLines = splitLinesPreservingFinalNewline(safeRedactedText).lines;

  if (!Array.isArray(rawEdits) || rawEdits.length === 0) {
    return {
      ok: false,
      content: source,
      appliedCount: 0,
      appliedSpans: [],
      matchTiers: [],
      failures: [{ hunk_index: 0, reason: 'Empty SEARCH/REPLACE edits list is not allowed.' }],
    };
  }

  // Phase 1: Parse and validate ALL edits strictly before applying any hunk
  const edits = [];
  const parseFailures = [];

  for (let i = 0; i < rawEdits.length; i++) {
    const item = rawEdits[i];
    const metaFields = item && typeof item === 'object' && Number.isInteger(item._entryIndex)
      ? { entry_index: item._entryIndex, hunk_index: item._hunkIndex ?? i }
      : { hunk_index: i };

    if (typeof item === 'string' || (item && typeof item.diff === 'string')) {
      const diffText = typeof item === 'string' ? item : item.diff;
      try {
        const blocks = parseSearchReplaceBlocks(diffText);
        for (let bIdx = 0; bIdx < blocks.length; bIdx++) {
          edits.push({
            ...blocks[bIdx],
            _metaFields: Number.isInteger(item?._entryIndex)
              ? { entry_index: item._entryIndex, hunk_index: bIdx }
              : { hunk_index: edits.length },
          });
        }
      } catch (err) {
        parseFailures.push({
          ...metaFields,
          reason: err.message,
        });
      }
    } else if (item && typeof item === 'object') {
      if (typeof item.search !== 'string') {
        parseFailures.push({
          ...metaFields,
          reason: 'Missing required "search" string in SEARCH/REPLACE edit.',
        });
        continue;
      }
      const hasReplace = typeof item.replace === 'string' || typeof item.replacement === 'string';
      if (!hasReplace) {
        parseFailures.push({
          ...metaFields,
          reason: 'Missing required "replace" (or "replacement") string; pass explicit "" to delete matched lines.',
        });
        continue;
      }
      edits.push({
        search: item.search,
        replace: typeof item.replace === 'string' ? item.replace : item.replacement,
        start_line: item.start_line ?? null,
        _metaFields: metaFields,
      });
    } else {
      parseFailures.push({
        ...metaFields,
        reason: 'Invalid SEARCH/REPLACE edit item.',
      });
    }
  }

  if (parseFailures.length > 0) {
    return {
      ok: false,
      content: source,
      appliedCount: 0,
      appliedSpans: [],
      matchTiers: [],
      failures: parseFailures,
    };
  }

  if (edits.length === 0) {
    return {
      ok: false,
      content: source,
      appliedCount: 0,
      appliedSpans: [],
      matchTiers: [],
      failures: [{ hunk_index: 0, reason: 'No valid SEARCH/REPLACE hunks to apply.' }],
    };
  }

  // Phase 2: Apply validated hunks sequentially in memory
  const failures = [];
  const matchTiers = [];
  const appliedSpans = [];
  let appliedCount = 0;

  for (let idx = 0; idx < edits.length; idx++) {
    const edit = edits[idx];
    const metaFields = edit._metaFields || { hunk_index: idx };
    const searchLf = normalizeToLf(String(edit.search));
    const replaceLf = normalizeToLf(String(edit.replace));
    const searchLines = searchLf === ''
      ? []
      : (searchLf.endsWith('\n') ? searchLf.slice(0, -1).split('\n') : searchLf.split('\n'));
    const replaceLines = replaceLf === ''
      ? []
      : (replaceLf.endsWith('\n') ? replaceLf.slice(0, -1).split('\n') : replaceLf.split('\n'));

    if (searchLines.length === 0) {
      failures.push({
        ...metaFields,
        reason: 'Empty SEARCH block is not allowed; specify surrounding anchor lines or use action: "create".',
      });
      continue;
    }

    // Tier 1: Exact match
    let res = pickUniqueOrHinted(
      findLineMatches(lines, searchLines, (a, b) => a === b),
      edit.start_line,
    );
    let tierUsed = 1;
    let reindent = false;

    // Tier 2: Trim trailing whitespace
    if (!res.found && !res.ambiguous) {
      res = pickUniqueOrHinted(
        findLineMatches(lines, searchLines, (a, b) => a.trimEnd() === b.trimEnd()),
        edit.start_line,
      );
      tierUsed = 2;
    }

    // Tier 3: Indentation-insensitive match + re-indent replacement
    if (!res.found && !res.ambiguous) {
      res = pickUniqueOrHinted(
        findLineMatches(lines, searchLines, (a, b) => a.trim() === b.trim()),
        edit.start_line,
      );
      tierUsed = 3;
      reindent = true;
    }

    // Tier 4: Middle-out banded Levenshtein + line-aligned fuzzy match (>= 0.92, unique winner)
    if (!res.found && !res.ambiguous) {
      res = findMiddleOutFuzzyMatch(lines, searchLines, edit.start_line, minFuzzySimilarity);
      tierUsed = 4;
      reindent = true;
    }

    if (!res.found) {
      const scopeNote = res.searchScope?.bounded
        ? ` (searched local window lines ${res.searchScope.from_line}-${res.searchScope.to_line})`
        : '';
      failures.push({
        ...metaFields,
        failure_line: Number.isInteger(edit.start_line) ? edit.start_line : 1,
        reason: res.ambiguous
          ? `Ambiguous match across multiple locations (${res.candidates ? 'lines ' + res.candidates.join(', ') : `best=${res.bestScore} vs second=${res.secondScore}`})${scopeNote}; provide start_line or more surrounding lines.`
          : `Failed all 4 match tiers (best similarity=${res.bestScore ?? 0}, threshold=${minFuzzySimilarity})${scopeNote}.`,
        local_window: buildLocalWindow(diskDisplayLines, edit.start_line),
      });
      continue;
    }

    const matchedFileLines = lines.slice(res.index, res.index + searchLines.length);
    const finalReplace = reindent
      ? reindentReplacement(replaceLines, searchLines, matchedFileLines)
      : replaceLines;

    appliedSpans.push({
      origSlice: matchedFileLines,
      repSlice: finalReplace,
    });

    lines.splice(res.index, searchLines.length, ...finalReplace);
    appliedCount++;
    matchTiers.push({
      ...metaFields,
      tier: tierUsed,
      matched_line: res.index + 1,
      similarity: res.similarity ?? 1,
      ...(res.searchScope?.bounded ? { search_scope: res.searchScope } : {}),
    });
  }

  if (failures.length > 0) {
    return {
      ok: false,
      content: source,
      appliedCount: 0,
      appliedSpans: [],
      matchTiers: [],
      failures,
    };
  }

  const nextHadTrailing = hadTrailingNewline || (source.length === 0 && lines.length > 0);
  const body = lines.length === 0 ? '' : lines.join('\n') + (nextHadTrailing ? '\n' : '');

  return {
    ok: true,
    content: restoreLineEnding(body, eol),
    appliedCount,
    appliedSpans,
    matchTiers,
    failures: [],
  };
}
