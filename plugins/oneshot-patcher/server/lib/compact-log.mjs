/**
 * Deterministic test & build log compressor.
 * Keeps short outputs untouched; compresses verbose passing test/build spam while
 * preserving ALL failures (even progress-prefixed ones — R24), compiler errors,
 * assertion diffs, stack frames, summaries, and long-line head/tail markers.
 */

// eslint-disable-next-line no-control-regex
const ANSI_REGEX = /\x1B\[[0-?]*[ -/]*[@-~]|\x1B\][^\x07]*\x07/g;

export function stripAnsi(text) {
  return String(text || '').replace(ANSI_REGEX, '').replace(/\r(?!\n)/g, '\n');
}

// Passing/progress spam lines across node:test, vitest/jest, pytest, cargo, go test, gradle, maven, npm
const PASSING_NOISE_LINE = new RegExp(
  [
    '^\\s*(?:✔|✓|√|ok\\s+\\d+|PASS\\b|passed\\b|---\\s*PASS:|===\\s*RUN\\b|#\\s*Subtest:)',
    '^\\s*> Task :.*\\b(?:UP-TO-DATE|FROM-CACHE|NO-SOURCE)\\b',
    '^\\s*(?:Downloading\\s|Progress:|Compiling\\s|Checking\\s|Building\\s|\\[\\d+\\/\\d+\\]|added \\d+ packages|audited \\d+ packages)',
    '^\\s*test\\s+\\S+.*\\.\\.\\.\\s*(?:ok|ignored)\\b',
    '^\\s*\\S+::\\S+.*\\b(?:PASSED|SKIPPED|XFAIL)\\b',
    '^\\s*ok\\s+\\S+\\s+[0-9.]+s\\b',
  ].join('|'),
  'i',
);

// Explicit passing test-case markers (used only to avoid treating a passing test named "test_error" as failure)
const EXPLICIT_PASS_TEST_LINE = new RegExp(
  [
    '^\\s*(?:✔|✓|√|---\\s*PASS:|ok\\s+\\d+\\s+-)',
    '^\\s*test\\s+\\S+.*\\.\\.\\.\\s*(?:ok|ignored)\\s*$',
    '^\\s*\\S+::\\S+.*\\b(?:PASSED|SKIPPED|XFAIL)\\b',
    '^\\s*ok\\s+\\S+\\s+[0-9.]+s\\s*$',
  ].join('|'),
);

// Case-sensitive strong failure markers on explicit pass-formatted lines so lowercase test names
// like "ok 1 - should fail on invalid input" are NOT misclassified as failures (H08).
const HARD_FAIL_ON_PASS_LINE =
  /(?:\b(?:FAIL|FAILED|FAILURE|FATAL|PANIC)\b|BUILD FAILED|(?:ERROR|FAILED|FAIL):|ERR!|AssertionError|Traceback\s*\(|✗|✘|✖)/;

// Only suppress complete progress records, never trailing compiler diagnostics.
const GRADLE_PROGRESS = /^\s*> Task :\S+\s+(?:UP-TO-DATE|FROM-CACHE|NO-SOURCE)\s*$/;
const BUILD_PREFIX = /^\s*(?:\[\d+\/\d+\]|(?:Downloading|Compiling|Checking|Building)\s|> Task :)/i;
// Keep diagnostics distinct from package names such as panic-abort and failure-crate.
const BUILD_DIAGNOSTIC =
  /error\[E|(?:error|warning|failure|exception)\s*:|\b(?:fatal|panic(?:ked)?|fail(?:ed)?|cannot\s+find|unresolved|undefined\s+reference)(?=[\s:!)]|$)|\b\d+\s+(?:errors?|failures?)\b/i;
const BUILD_ITEM =
  /^(?:Downloading(?:\s+from\s+\S+:)?|Compiling|Checking|Building)\s+\S+(?:\s+v?\d[\w.+-]*)?(?:\s+(?:\[\d+\/\d+\]|\((.+)\)))?(?:\s*\.{3})?$/;
// Permit path components like "Program Files (x86)", not a second diagnostic after ")".
const BUILD_PATH = /^(?!\d+\/\d+)[^\s/\\()]*[/\\](?:[^()]|\([^()]*\))*$/;
const RATIO_OR_SIZE = /^(?:\d+\s*\/\s*\d+|\d+(?:\.\d+)?\s*(?:[KMGT]?i?B|bytes?))$/i;
const BUILD_OBJECT = /^(?:Building|Compiling)\s+\S+\s+object\s+\S.*?\.(?:o|obj)(?=\s|$)/i;
const NINJA_STEP =
  /^(?:Linking\s+(?:\S+\s+)?(?:(?:static|shared)\s+)?(?:library|module|executable)|Built\s+target|Generating|Copying|Installing)\s+\S+$/;

function isBuildProgress(line) {
  const text = line.trim();
  const step = text.replace(/^\[\d+\/\d+\]\s+/, '');
  if (step !== text && NINJA_STEP.test(step)) return true;
  const object = BUILD_OBJECT.exec(step);
  if (object) return object[0] === step;
  const match = BUILD_ITEM.exec(step);
  if (!match) return false;
  const detail = match[1];
  return !detail || RATIO_OR_SIZE.test(detail) || BUILD_PATH.test(detail);
}

// Lines that signal real errors/failures and open multi-line context capture (e.g. assertion diffs)
const ERROR_TRIGGER_LINE =
  /(\b(?:errors?|[A-Za-z]+Error|fail(?:ed|ures?|ing)?|expected|received|actual)\b|exception|traceback|assertion|panic|panicked|fatal|cannot find|unresolved|compilation|not ok\b|✗|✘|×|✖|ERR!|ERROR:|BUILD FAILED|^e:\s+file:\/\/|error\[E\d+\]|^\s*E\s{2,})/i;

// Summary/diagnostic single lines kept on their own WITHOUT opening multi-line context capture.
// Banner summaries (`=== ... passed/failed/error ... ===`) are matched in O(n) via isBannerSummaryLine (H07).
const SUMMARY_ONLY_LINE =
  /(tests?\s*:\s*\d+|test files?\s+\d+|\b\d+\s+(?:passed|failed|failing|skipped|errors?)\b|test result:|BUILD SUCCESSFUL|WARNING:|exit code|exited with|^\s*#\s*(?:tests|pass|fail|suites|duration_ms)\s+\d+)/i;

const STACK_FRAME_LINE = /^\s*(at\s+|File\s+"|-->\s+|#\d+\s+|\s*\^\s*$|\s*~\s*$|\|\s+)/;

function isBannerSummaryLine(line) {
  const first = line.indexOf('===');
  if (first < 0) return false;
  const last = line.lastIndexOf('===');
  if (last <= first + 2) return false;
  const middle = line.slice(first + 3, last);
  return /\b(?:passed|failed|error|errors)\b/i.test(middle);
}

function isHighSurrogate(code) {
  return code >= 0xd800 && code <= 0xdbff;
}

function isLowSurrogate(code) {
  return code >= 0xdc00 && code <= 0xdfff;
}

/**
 * Clamps ultra-long single lines while preserving both head and tail markers
 * and never splitting UTF-16 surrogate pairs (prevents U+FFFD corruption — H09).
 */
function clampLongLine(line, maxLineChars) {
  if (!maxLineChars || line.length <= maxLineChars) return line;
  let headEnd = Math.max(64, Math.floor(maxLineChars * 0.55));
  let tailStart = line.length - Math.max(64, Math.floor(maxLineChars * 0.35));
  if (headEnd > 0 && headEnd < line.length && isHighSurrogate(line.charCodeAt(headEnd - 1))) {
    headEnd--;
  }
  if (tailStart > 0 && tailStart < line.length && isLowSurrogate(line.charCodeAt(tailStart))) {
    tailStart++;
  }
  const omitted = tailStart - headEnd;
  if (omitted <= 0) return line;
  return `${line.slice(0, headEnd)} ... [truncated ${omitted} chars] ... ${line.slice(tailStart)}`;
}

function isRealFailureLine(line) {
  if (GRADLE_PROGRESS.test(line)) return HARD_FAIL_ON_PASS_LINE.test(line);
  const build = BUILD_PREFIX.test(line);
  if (build && BUILD_DIAGNOSTIC.test(line)) return true;
  if (!ERROR_TRIGGER_LINE.test(line)) return false;
  if (HARD_FAIL_ON_PASS_LINE.test(line)) return true;
  return build ? !isBuildProgress(line) : !EXPLICIT_PASS_TEST_LINE.test(line);
}

export function compressCommandOutput(
  rawText,
  {
    maxPassthroughLines = 60,
    maxPassthroughChars = 4000,
    maxOutputLines = 150,
    maxLineChars = 2000,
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

    // R24: Check real failure signals BEFORE dropping progress/passing noise lines!
    if (isRealFailureLine(line)) {
      kept.push({ text: clampLongLine(line, maxLineChars), isError: true });
      errorContextBudget = 16;
      continue;
    }

    if (PASSING_NOISE_LINE.test(line)) {
      omittedNoise++;
      continue;
    }

    if (SUMMARY_ONLY_LINE.test(line) || isBannerSummaryLine(line)) {
      kept.push({ text: clampLongLine(line, maxLineChars), isError: false });
      continue;
    }

    if (errorContextBudget > 0) {
      kept.push({ text: clampLongLine(line, maxLineChars), isError: false });
      errorContextBudget--;
      continue;
    }

    if (STACK_FRAME_LINE.test(line) && exitCode !== 0) {
      kept.push({ text: clampLongLine(line, maxLineChars), isError: false });
      continue;
    }

    if (isTail) {
      kept.push({ text: clampLongLine(line, maxLineChars), isError: false });
      continue;
    }

    omittedNoise++;
  }

  // Deduplicate excessive blank lines
  const compact = [];
  let prevBlank = false;
  for (const item of kept) {
    const isBlank = item.text.trim().length === 0;
    if (isBlank && prevBlank) continue;
    compact.push(item);
    prevBlank = isBlank;
  }

  let finalLines = compact.map((item) => item.text);
  let extraTruncated = 0;
  if (compact.length > maxOutputLines) {
    const headCount = Math.floor(maxOutputLines * 0.6);
    const tailCount = Math.floor(maxOutputLines * 0.3);
    const middleBudget = Math.max(0, maxOutputLines - headCount - tailCount);

    const headSlice = compact.slice(0, headCount);
    const middleSlice = compact.slice(headCount, compact.length - tailCount);
    const tailSlice = compact.slice(compact.length - tailCount);

    // Preserve critical error trigger lines from the compressed middle if any
    const middleErrors = middleBudget > 0
      ? middleSlice.filter((item) => item.isError).slice(0, middleBudget)
      : [];

    extraTruncated = middleSlice.length - middleErrors.length;
    finalLines = [
      ...headSlice.map((item) => item.text),
      `... [compressed ${extraTruncated} middle lines] ...`,
      ...middleErrors.map((item) => item.text),
      ...tailSlice.map((item) => item.text),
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
