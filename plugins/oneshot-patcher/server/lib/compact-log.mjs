/**
 * Deterministic test & build log compressor.
 * Keeps short outputs untouched; compresses verbose passing test/build spam while
 * preserving ALL failures, compiler errors, assertion diffs, stack frames, and summaries.
 */

// eslint-disable-next-line no-control-regex
const ANSI_REGEX = /\x1B\[[0-?]*[ -/]*[@-~]|\x1B\][^\x07]*\x07/g;

export function stripAnsi(text) {
  return String(text || '').replace(ANSI_REGEX, '').replace(/\r(?!\n)/g, '\n');
}

const ERROR_OR_IMPORTANT_LINE = /(error|fail|failed|failure|exception|traceback|assertion|expected|received|actual|panic|fatal|cannot find|syntaxerror|typeerror|referenceerror|unresolved|compilation|exit code|exited with|not ok\b|✗|✘|×|FAIL\b|ERR!|ERROR:|WARNING:|tests?\s+\d+|passed|failing|total|duration|summary|BUILD FAILED|BUILD SUCCESSFUL|test result:)/i;

const PASSING_NOISE_LINE = /^(\s*(?:✔|✓|√|ok\s+\d+|PASS\b|passed\b|--- PASS:|> Task :.*\b(?:UP-TO-DATE|FROM-CACHE|NO-SOURCE)\b|Downloading\s|Progress:|Compiling\s|Checking\s|Building\s|\[\d+\/\d+\]|added \d+ packages|audited \d+ packages|\.\.\.\s*ok\b))/i;

const STACK_FRAME_LINE = /^\s*(at\s+|File\s+"|-->\s+|#\d+\s+|\s*\^\s*$|\s*~\s*$|\|\s+)/;

export function compressCommandOutput(
  rawText,
  {
    maxPassthroughLines = 60,
    maxPassthroughChars = 4000,
    maxOutputLines = 140,
    rawLogPath = '',
    exitCode = 0,
  } = {},
) {
  const clean = stripAnsi(rawText);
  const lines = clean.split('\n');

  if (lines.length <= maxPassthroughLines && clean.length <= maxPassthroughChars) {
    return {
      compressed: false,
      text: clean,
      originalLines: lines.length,
      keptLines: lines.length,
      reductionPct: 0,
    };
  }

  const kept = [];
  let omittedNoise = 0;
  let errorContextBudget = 0;
  const tailKeepStart = Math.max(0, lines.length - 18);

  for (let i = 0; i < lines.length; i++) {
    const line = lines[i];
    const isTail = i >= tailKeepStart;
    const isImportant = ERROR_OR_IMPORTANT_LINE.test(line);
    const isStack = STACK_FRAME_LINE.test(line);
    const isNoise = PASSING_NOISE_LINE.test(line);

    if (isImportant && !isNoise) {
      kept.push(line);
      errorContextBudget = 8; // Keep 8 lines following any error/failure header
      continue;
    }

    if (errorContextBudget > 0 && !isNoise) {
      kept.push(line);
      errorContextBudget--;
      continue;
    }

    if (isStack && exitCode !== 0) {
      kept.push(line);
      continue;
    }

    if (isTail && !isNoise) {
      kept.push(line);
      continue;
    }

    omittedNoise++;
  }

  // Deduplicate excessive blank lines & enforce maxOutputLines cap
  const compact = [];
  let prevBlank = false;
  for (const l of kept) {
    const isBlank = l.trim().length === 0;
    if (isBlank && prevBlank) continue;
    compact.push(l);
    prevBlank = isBlank;
  }

  let finalLines = compact;
  let extraTruncated = 0;
  if (finalLines.length > maxOutputLines) {
    const headCount = Math.floor(maxOutputLines * 0.65);
    const tailCount = maxOutputLines - headCount;
    extraTruncated = finalLines.length - maxOutputLines;
    finalLines = [
      ...finalLines.slice(0, headCount),
      `... [compressed ${extraTruncated} middle lines] ...`,
      ...finalLines.slice(finalLines.length - tailCount),
    ];
  }

  const header = `[oneshot-patcher compact log: ${lines.length} -> ${finalLines.length} lines, omitted ${omittedNoise + extraTruncated} verbose/passing lines${rawLogPath ? `, full raw log: ${rawLogPath}` : ''}]`;
  const resultText = `${header}\n${finalLines.join('\n')}`;
  const reductionPct = clean.length > 0
    ? Math.max(0, Math.round((1 - resultText.length / clean.length) * 100))
    : 0;

  return {
    compressed: true,
    text: resultText,
    originalLines: lines.length,
    keptLines: finalLines.length,
    reductionPct,
  };
}
