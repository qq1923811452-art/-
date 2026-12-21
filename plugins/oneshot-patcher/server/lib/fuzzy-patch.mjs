import { detectLineEnding, normalizeToLf, restoreLineEnding } from './paths.mjs';

/**
 * Parses standard SEARCH/REPLACE block text into structured { search, replace, start_line } hunks.
 * Supports optional `:start_line:N` hints inside the SEARCH section.
 */
export function parseSearchReplaceBlocks(rawText) {
  const lf = normalizeToLf(String(rawText || ''));
  const blocks = [];
  const regex = /<<<<<<< SEARCH\n([\s\S]*?)\n=======\n([\s\S]*?)\n>>>>>>> REPLACE/g;
  let m;
  while ((m = regex.exec(lf)) !== null) {
    let searchBody = m[1];
    const replaceBody = m[2];
    let startLine = null;
    const hintMatch = searchBody.match(/^:start_line:(\d+)\n(?:-------\n)?/);
    if (hintMatch) {
      startLine = Number(hintMatch[1]);
      searchBody = searchBody.slice(hintMatch[0].length);
    }
    blocks.push({ search: searchBody, replace: replaceBody, start_line: startLine });
  }
  return blocks;
}

function leadingWhitespace(line) {
  const m = String(line || '').match(/^([ \t]*)/);
  return m ? m[1] : '';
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

  return replaceLines.map((line) => {
    if (line.trim().length === 0) return '';
    const lineIndent = leadingWhitespace(line);
    const content = line.slice(lineIndent.length);

    if (lineIndent.startsWith(searchIndent)) {
      let extra = lineIndent.slice(searchIndent.length);
      if (fileUsesTabs && !searchUsesTabs) {
        extra = extra.replace(/  /g, '\t');
      } else if (!fileUsesTabs && searchUsesTabs) {
        extra = extra.replace(/\t/g, '  ');
      }
      return fileIndent + extra + content;
    }

    // Fallback: shift by column width delta
    const delta = fileIndent.length - searchIndent.length;
    if (delta > 0) {
      const unit = fileUsesTabs ? '\t' : ' ';
      return unit.repeat(delta) + line;
    }
    const trimCount = Math.min(lineIndent.length, -delta);
    return line.slice(trimCount);
  });
}

function levenshteinDistance(a, b) {
  if (a === b) return 0;
  let s1 = a;
  let s2 = b;
  if (s1.length < s2.length) {
    const tmp = s1;
    s1 = s2;
    s2 = tmp;
  }
  const m = s1.length;
  const n = s2.length;
  if (n === 0) return m;

  let prev = new Uint32Array(n + 1);
  let curr = new Uint32Array(n + 1);
  for (let j = 0; j <= n; j++) prev[j] = j;

  for (let i = 1; i <= m; i++) {
    curr[0] = i;
    const ch1 = s1.charCodeAt(i - 1);
    for (let j = 1; j <= n; j++) {
      const cost = ch1 === s2.charCodeAt(j - 1) ? 0 : 1;
      const del = prev[j] + 1;
      const ins = curr[j - 1] + 1;
      const sub = prev[j - 1] + cost;
      curr[j] = del < ins ? (del < sub ? del : sub) : (ins < sub ? ins : sub);
    }
    const tmp = prev;
    prev = curr;
    curr = tmp;
  }
  return prev[n];
}

function stringSimilarity(a, b) {
  const maxLen = Math.max(a.length, b.length);
  if (maxLen === 0) return 1;
  const dist = levenshteinDistance(a, b);
  return 1 - dist / maxLen;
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

  const searchNorm = searchLines.map((l) => l.trim()).join('\n');
  if (searchNorm.length === 0) return { found: false };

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

  // Evaluate similarity (bounded window around hint when file is huge)
  const scanLimit = fileLines.length > 1500 && Number.isInteger(startLineHint) ? 250 : order.length;
  let bestScore = -1;
  let bestIdx = -1;
  let secondScore = -1;

  for (let k = 0; k < Math.min(scanLimit, order.length); k++) {
    const idx = order[k];
    const windowNorm = fileLines
      .slice(idx, idx + winLen)
      .map((l) => l.trim())
      .join('\n');

    // Quick length ratio pre-filter to skip obviously unrelated blocks
    const lenMax = Math.max(searchNorm.length, windowNorm.length);
    const lenMin = Math.min(searchNorm.length, windowNorm.length);
    if (lenMax > 0 && lenMin / lenMax < minSimilarity - 0.05) continue;

    const sim = stringSimilarity(searchNorm, windowNorm);
    if (sim > bestScore) {
      if (bestIdx >= 0 && Math.abs(idx - bestIdx) >= winLen) {
        secondScore = bestScore;
      }
      bestScore = sim;
      bestIdx = idx;
    } else if (sim > secondScore && Math.abs(idx - bestIdx) >= winLen) {
      secondScore = sim;
    }
  }

  if (bestScore >= minSimilarity) {
    // Require unique clear winner when runner-up is also above threshold
    if (secondScore >= minSimilarity && bestScore - secondScore < 0.015) {
      return {
        found: false,
        ambiguous: true,
        bestScore: Number(bestScore.toFixed(4)),
        secondScore: Number(secondScore.toFixed(4)),
      };
    }
    return {
      found: true,
      index: bestIdx,
      similarity: Number(bestScore.toFixed(4)),
    };
  }

  return { found: false, bestScore: bestScore > 0 ? Number(bestScore.toFixed(4)) : 0 };
}

function buildLocalWindow(fileLines, startLineHint, radius = 8) {
  const center = Number.isInteger(startLineHint) && startLineHint > 0
    ? Math.max(1, Math.min(fileLines.length, startLineHint))
    : 1;
  const from = Math.max(1, center - radius);
  const to = Math.min(fileLines.length, center + radius);
  const snippet = [];
  for (let ln = from; ln <= to; ln++) {
    snippet.push(`${ln}|${fileLines[ln - 1]}`);
  }
  return { from_line: from, to_line: to, snippet: snippet.join('\n') };
}

/**
 * 4-tier cascading fuzzy matcher for SEARCH/REPLACE edits:
 *   Tier 1: Exact line-by-line match
 *   Tier 2: Trailing-whitespace-insensitive match
 *   Tier 3: Indentation-insensitive match with automatic relative re-indentation
 *   Tier 4: Middle-out line-hinted Levenshtein fuzzy match (>= 0.92, unique best)
 */
export function applySearchReplaceEdits(source, rawEdits, { minFuzzySimilarity = 0.92 } = {}) {
  const eol = detectLineEnding(source);
  const lf = normalizeToLf(source);
  const hadTrailingNewline = lf.endsWith('\n');
  let lines = hadTrailingNewline ? lf.slice(0, -1).split('\n') : (lf.length === 0 ? [] : lf.split('\n'));

  const edits = [];
  for (const item of rawEdits || []) {
    if (typeof item === 'string') {
      edits.push(...parseSearchReplaceBlocks(item));
    } else if (item && typeof item.diff === 'string') {
      edits.push(...parseSearchReplaceBlocks(item.diff));
    } else if (item && typeof item === 'object') {
      edits.push({
        search: item.search ?? '',
        replace: item.replace ?? item.replacement ?? '',
        start_line: item.start_line ?? null,
      });
    }
  }

  const failures = [];
  const matchTiers = [];
  let appliedCount = 0;

  for (let idx = 0; idx < edits.length; idx++) {
    const edit = edits[idx];
    const searchLf = normalizeToLf(String(edit.search ?? ''));
    const replaceLf = normalizeToLf(String(edit.replace ?? ''));
    const searchLines = searchLf === ''
      ? []
      : (searchLf.endsWith('\n') ? searchLf.slice(0, -1).split('\n') : searchLf.split('\n'));
    const replaceLines = replaceLf === ''
      ? []
      : (replaceLf.endsWith('\n') ? replaceLf.slice(0, -1).split('\n') : replaceLf.split('\n'));

    if (searchLines.length === 0) {
      failures.push({
        hunk_index: idx,
        reason: 'Empty SEARCH block is not allowed; specify surrounding anchor lines or use create_file.',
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

    // Tier 4: Middle-out Levenshtein fuzzy match (>= 0.92, unique winner)
    if (!res.found && !res.ambiguous) {
      res = findMiddleOutFuzzyMatch(lines, searchLines, edit.start_line, minFuzzySimilarity);
      tierUsed = 4;
      reindent = true;
    }

    if (!res.found) {
      failures.push({
        hunk_index: idx,
        reason: res.ambiguous
          ? `Ambiguous match across multiple locations (${res.candidates ? 'lines ' + res.candidates.join(', ') : `best=${res.bestScore} vs second=${res.secondScore}`}); provide start_line or more surrounding lines.`
          : `Failed all 4 match tiers (best similarity=${res.bestScore ?? 0}, threshold=${minFuzzySimilarity}).`,
        local_window: buildLocalWindow(lines, edit.start_line),
      });
      continue;
    }

    const matchedFileLines = lines.slice(res.index, res.index + searchLines.length);
    const finalReplace = reindent
      ? reindentReplacement(replaceLines, searchLines, matchedFileLines)
      : replaceLines;

    lines.splice(res.index, searchLines.length, ...finalReplace);
    appliedCount++;
    matchTiers.push({
      hunk_index: idx,
      tier: tierUsed,
      matched_line: res.index + 1,
      similarity: res.similarity ?? 1,
    });
  }

  const nextHadTrailing = hadTrailingNewline || (source.length === 0 && lines.length > 0);
  const body = lines.length === 0 ? '' : lines.join('\n') + (nextHadTrailing ? '\n' : '');

  return {
    ok: failures.length === 0,
    content: restoreLineEnding(body, eol),
    appliedCount,
    matchTiers,
    failures,
  };
}
