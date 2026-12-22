import path from 'node:path';

const ALLOWED_ENV_EXAMPLES = new Set([
  '.env.example',
  '.env.sample',
  '.env.template',
  '.env.dist',
]);

const SECRET_EXTENSIONS = new Set([
  '.pem',
  '.key',
  '.p12',
  '.pfx',
  '.jks',
  '.keystore',
  '.pkcs12',
  '.der',
  '.crt',
  '.cer',
  '.kdbx',
]);

const SECRET_FILENAMES = new Set([
  'id_rsa',
  'id_ed25519',
  'id_ecdsa',
  'id_dsa',
  '.npmrc',
  '.pypirc',
  '.netrc',
  '.htpasswd',
  'credentials.json',
  'client_secret.json',
  'service-account.json',
  'google-services.json',
  'keystore.properties',
  'local.properties',
]);

const CODE_EXTENSIONS = new Set([
  '.js', '.mjs', '.cjs', '.jsx', '.ts', '.mts', '.cts', '.tsx',
  '.py', '.kt', '.kts', '.java', '.go', '.rs', '.rb', '.php',
  '.c', '.h', '.cc', '.cpp', '.hpp', '.cs', '.swift', '.dart', '.scala', '.md',
]);

export function isBlockedSecretFile(relPath) {
  const norm = String(relPath || '').replace(/\\/g, '/');
  const base = path.posix.basename(norm).toLowerCase();
  const ext = path.posix.extname(base).toLowerCase();

  if (base === '.env' || base.startsWith('.env.')) {
    return !ALLOWED_ENV_EXAMPLES.has(base);
  }
  if (SECRET_EXTENSIONS.has(ext)) return true;
  if (SECRET_FILENAMES.has(base)) return true;
  if (base.startsWith('service-account') && ext === '.json') return true;
  if (base.endsWith('.secret.json') || base.endsWith('.secrets.json') || base.endsWith('.secrets.yaml')) {
    return true;
  }
  if (!CODE_EXTENSIONS.has(ext) && /(^|[._-])(secret|secrets|credential|credentials|token|private_key)([._-]|$)/i.test(base)) {
    if (ext === '.json' || ext === '.yaml' || ext === '.yml' || ext === '.toml' || ext === '.ini' || ext === '.properties' || ext === '.txt' || ext === '') {
      return true;
    }
  }
  return false;
}

const REDACTED_MARKER_REGEX = /\[REDACTED_(?:PRIVATE_KEY(?:_LINE)?|AWS_KEY|GITHUB_TOKEN|GOOGLE_API_KEY|API_KEY|SLACK_TOKEN|BEARER_TOKEN|PASSWORD|SECRET)\]/;

export function containsRedactedPlaceholder(text) {
  return REDACTED_MARKER_REGEX.test(String(text || ''));
}

export function countRedactedPlaceholders(text) {
  const counts = new Map();
  const rx = new RegExp(REDACTED_MARKER_REGEX.source, 'g');
  for (const m of String(text || '').matchAll(rx)) {
    const marker = m[0];
    counts.set(marker, (counts.get(marker) || 0) + 1);
  }
  return counts;
}

export function hasNetNewRedactedPlaceholder(originalText, nextText) {
  const origCounts = countRedactedPlaceholders(originalText ?? '');
  const nextCounts = countRedactedPlaceholders(nextText ?? '');
  for (const [marker, count] of nextCounts.entries()) {
    if (count > (origCounts.get(marker) || 0)) {
      return true;
    }
  }
  return false;
}

function splitLinesLf(text) {
  const lf = String(text ?? '').replace(/\r\n/g, '\n');
  if (lf.length === 0) return [];
  return lf.endsWith('\n') ? lf.slice(0, -1).split('\n') : lf.split('\n');
}

function countMarkerLines(lines) {
  const counts = new Map();
  for (const line of lines) {
    if (REDACTED_MARKER_REGEX.test(line)) {
      counts.set(line, (counts.get(line) || 0) + 1);
    }
  }
  return counts;
}

function trimCommonSpanEdges(origSlice, repSlice) {
  let start = 0;
  const minLen = Math.min(origSlice.length, repSlice.length);
  while (start < minLen && origSlice[start] === repSlice[start]) start++;

  let origEnd = origSlice.length;
  let repEnd = repSlice.length;
  while (origEnd > start && repEnd > start && origSlice[origEnd - 1] === repSlice[repEnd - 1]) {
    origEnd--;
    repEnd--;
  }

  return {
    changedOrig: origSlice.slice(start, origEnd),
    changedRep: repSlice.slice(start, repEnd),
  };
}

/**
 * Protects original secret values from being overwritten by [REDACTED_*] markers:
 * 1. Allows untouched verbatim marker lines from originalText even if shifted by normal insertions.
 * 2. Blocks moving/reusing a same-category placeholder from a deleted comment onto another line (B10).
 * 3. Inspects each edited hunk's trimmed changed core so replaced secret lines can never be swapped
 *    for a [REDACTED_*] marker even when an identical marker line existed elsewhere in the file.
 */
export function hasUnauthorizedRedactedPlaceholder(
  originalText,
  nextText,
  { appliedSpans = null, originalHadSecrets = false } = {},
) {
  if (!containsRedactedPlaceholder(nextText)) return false;
  if (originalText === null || originalText === undefined) return true;

  if (hasNetNewRedactedPlaceholder(originalText, nextText)) return true;

  // Global verbatim-line traceability: every marker line in nextText must come verbatim from originalText
  const origMarkerLines = countMarkerLines(splitLinesLf(originalText));
  const nextMarkerLines = countMarkerLines(splitLinesLf(nextText));
  for (const [line, count] of nextMarkerLines.entries()) {
    if (count > (origMarkerLines.get(line) || 0)) {
      return true;
    }
  }

  // Per-hunk changed-core traceability (when spans are available)
  if (Array.isArray(appliedSpans) && appliedSpans.length > 0) {
    for (const span of appliedSpans) {
      const origSlice = Array.isArray(span?.origSlice) ? span.origSlice : [];
      const repSlice = Array.isArray(span?.repSlice) ? span.repSlice : [];
      const { changedOrig, changedRep } = trimCommonSpanEdges(origSlice, repSlice);
      if (changedRep.length === 0) continue;

      const repHasMarker = changedRep.some((l) => REDACTED_MARKER_REGEX.test(l));
      if (!repHasMarker) continue;

      // Reject any marker line introduced in the modified core that was not verbatim in changedOrig
      const spanOrigMarkers = countMarkerLines(changedOrig);
      const spanRepMarkers = countMarkerLines(changedRep);
      for (const [line, count] of spanRepMarkers.entries()) {
        if (count > (spanOrigMarkers.get(line) || 0)) {
          return true;
        }
      }

      // Conservative guard: if this modified core contained a real secret, refuse leaving/moving
      // any [REDACTED_*] marker inside the replaced core
      if (changedOrig.length > 0 && redactSecrets(changedOrig.join('\n')).redacted) {
        return true;
      }
    }
  } else if (originalHadSecrets && originalText !== nextText) {
    // Full-file overwrite (e.g. create + overwrite:true) on a file that contained real secrets
    return true;
  }

  return false;
}

function isPlaceholderValue(val) {
  const lower = String(val || '').toLowerCase();
  return (
    lower.includes('example') ||
    lower.includes('placeholder') ||
    lower.includes('your_') ||
    lower.includes('changeme') ||
    lower.includes('redacted') ||
    lower.includes('dummy') ||
    lower.includes('test_') ||
    /^\$\{.*\}$/.test(val.trim()) ||
    /^<.*>$/.test(val.trim()) ||
    /^[x*._-]+$/i.test(val.trim())
  );
}

function isPlainConfigSecret(value) {
  return !isPlaceholderValue(value) && !containsRedactedPlaceholder(value) &&
    !/^[A-Za-z_]\w*(?:\??\.[A-Za-z_]\w*)+$/.test(value);
}

const SECRET_PATTERNS = [
  {
    name: 'private_key_block',
    regex: /-----BEGIN [A-Z0-9 ]*PRIVATE KEY(?: BLOCK)?-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY(?: BLOCK)?-----/g,
    // Preserve exact line count so downstream Hashline anchors never shift!
    replacer: (match) => {
      const eol = match.includes('\r\n') ? '\r\n' : '\n';
      const lineCount = match.split('\n').length;
      if (lineCount <= 1) return '[REDACTED_PRIVATE_KEY]';
      const out = ['[REDACTED_PRIVATE_KEY]'];
      for (let i = 1; i < lineCount; i++) {
        out.push('[REDACTED_PRIVATE_KEY_LINE]');
      }
      return out.join(eol);
    },
    extractFragments: (match) => {
      const frags = [match];
      for (const ln of match.replace(/\r\n/g, '\n').split('\n')) {
        const t = ln.trim();
        if (t.length >= 8 && !/^-----/.test(t)) frags.push(t);
      }
      return frags;
    },
  },
  {
    name: 'aws_access_key',
    regex: /\b(AKIA|ASIA)[0-9A-Z]{16}\b/g,
    replacer: () => '[REDACTED_AWS_KEY]',
    extractFragments: (match) => [match],
  },
  {
    name: 'github_token',
    regex: /\b(?:gh[pousr]_[A-Za-z0-9_]{30,}|github_pat_[A-Za-z0-9_]{20,})\b/g,
    replacer: () => '[REDACTED_GITHUB_TOKEN]',
    extractFragments: (match) => [match],
  },
  {
    name: 'google_api_key',
    regex: /\bAIza[0-9A-Za-z_-]{35}\b/g,
    replacer: () => '[REDACTED_GOOGLE_API_KEY]',
    extractFragments: (match) => [match],
  },
  {
    name: 'openai_anthropic_key',
    regex: /\bsk-(?:proj-|ant-api\d+-)?[A-Za-z0-9_-]{24,}\b/g,
    replacer: () => '[REDACTED_API_KEY]',
    extractFragments: (match) => [match],
  },
  {
    name: 'slack_token',
    regex: /\bxox[baprs]-[0-9A-Za-z-]{20,}\b/g,
    replacer: () => '[REDACTED_SLACK_TOKEN]',
    extractFragments: (match) => [match],
  },
  {
    name: 'bearer_jwt_or_token',
    regex: /(\bBearer\s+)[A-Za-z0-9._-]{24,}/g,
    replacer: (_match, p1) => `${p1}[REDACTED_BEARER_TOKEN]`,
    extractFragments: (match, p1) => [match.slice(p1.length)],
  },
  {
    name: 'db_url_password',
    regex: /(\b(?:postgres(?:ql)?|mysql|mongodb(?:\+srv)?|redis|amqp):\/\/[^:\s/]+:)([^@\s]+)(@)/gi,
    replacer: (_match, p1, _pw, p3) => `${p1}[REDACTED_PASSWORD]${p3}`,
    extractFragments: (_match, _p1, pw) => (pw && pw.length >= 6 ? [pw] : []),
  },
  {
    name: 'plain_config_secret',
    regex: /^([ \t]*(?:[\w.-]+[.-])?(?:api[_-]?key|secret[_-]?key|access[_-]?token|auth[_-]?token|private[_-]?key|client[_-]?secret|(?:signing|store|key)?[_-]?password)\b[ \t]*[:=](?!=)[ \t]*)([^\s"'`#(){}\[\]<>|&;,]{16,})([ \t]*(?:#[^\r\n]*)?)(?=\r?$)/gim,
    ...secretAssignmentHandlers(isPlainConfigSecret),
  },
  {
    name: 'generic_secret_assignment',
    regex: /(\b(?:api[_-]?key|secret[_-]?key|access[_-]?token|auth[_-]?token|private[_-]?key|client[_-]?secret|signing[_-]?password|store[_-]?password|key[_-]?password)\b\s*[:=]\s*["'])([^"'\r\n]{16,})(["'])/gi,
    ...secretAssignmentHandlers(value => !isPlaceholderValue(value)),
  },
];

// Both assignment patterns capture prefix, value and suffix (closing quote or config comment).
function secretAssignmentHandlers(isSecret) {
  return {
    replacer: (match, p1, value, p3) => {
      if (!isSecret(value)) return match;
      return `${p1}[REDACTED_SECRET]${p3}`;
    },
    extractFragments: (_match, _prefix, value) => isSecret(value) ? [value] : [],
  };
}

export function redactSecrets(text) {
  const original = String(text || '');
  let out = original;
  const hits = [];
  const fragmentSet = new Set();

  for (const rule of SECRET_PATTERNS) {
    let count = 0;
    const rx = new RegExp(rule.regex.source, rule.regex.flags);
    out = out.replace(rx, (...args) => {
      const fullMatch = args[0];
      const replaced = rule.replacer(...args);
      if (replaced !== fullMatch) {
        count++;
        if (typeof rule.extractFragments === 'function') {
          for (const frag of rule.extractFragments(...args)) {
            if (typeof frag === 'string' && frag.length >= 6) {
              fragmentSet.add(frag);
            }
          }
        }
      }
      return replaced;
    });
    if (count > 0) {
      hits.push({ rule: rule.name, count });
    }
  }

  const redactedLines = new Set();
  if (hits.length > 0) {
    const origLines = original.replace(/\r\n/g, '\n').split('\n');
    const outLines = out.replace(/\r\n/g, '\n').split('\n');
    const len = Math.min(origLines.length, outLines.length);
    for (let i = 0; i < len; i++) {
      if (origLines[i] !== outLines[i]) redactedLines.add(i + 1);
    }
  }

  const secretFragments = [...fragmentSet].sort((a, b) => b.length - a.length);
  return { text: out, redacted: hits.length > 0, hits, redactedLines, secretFragments };
}

/**
 * Scrubs any literal occurrences of previously identified secret values from outward diagnostics,
 * preventing leakage even if an intermediate or broken edit altered the surrounding syntax/context
 * that originally matched SECRET_PATTERNS (e.g. broken PEM headers or renamed assignment keys).
 */
export function scrubKnownSecrets(text, secretFragments = []) {
  let out = redactSecrets(String(text ?? '')).text;
  if (!secretFragments || secretFragments.length === 0) return out;
  for (const frag of secretFragments) {
    if (frag && out.includes(frag)) {
      out = out.split(frag).join('[REDACTED_SECRET]');
    }
  }
  return out;
}

export function redactErrorMessage(msg, secretFragments = []) {
  return scrubKnownSecrets(String(msg ?? ''), secretFragments);
}
