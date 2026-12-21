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

const SECRET_PATTERNS = [
  {
    name: 'private_key_block',
    regex: /-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----/g,
    replacement: '[REDACTED_PRIVATE_KEY]',
  },
  {
    name: 'aws_access_key',
    regex: /\b(AKIA|ASIA)[0-9A-Z]{16}\b/g,
    replacement: '[REDACTED_AWS_KEY]',
  },
  {
    name: 'github_token',
    regex: /\b(?:gh[pousr]_[A-Za-z0-9_]{30,}|github_pat_[A-Za-z0-9_]{20,})\b/g,
    replacement: '[REDACTED_GITHUB_TOKEN]',
  },
  {
    name: 'google_api_key',
    regex: /\bAIza[0-9A-Za-z_-]{35}\b/g,
    replacement: '[REDACTED_GOOGLE_API_KEY]',
  },
  {
    name: 'openai_anthropic_key',
    regex: /\bsk-(?:proj-|ant-api\d+-)?[A-Za-z0-9_-]{24,}\b/g,
    replacement: '[REDACTED_API_KEY]',
  },
  {
    name: 'slack_token',
    regex: /\bxox[baprs]-[0-9A-Za-z-]{20,}\b/g,
    replacement: '[REDACTED_SLACK_TOKEN]',
  },
  {
    name: 'bearer_jwt_or_token',
    regex: /(\bBearer\s+)[A-Za-z0-9._-]{24,}/g,
    replacement: '$1[REDACTED_BEARER_TOKEN]',
  },
  {
    name: 'db_url_password',
    regex: /(\b(?:postgres(?:ql)?|mysql|mongodb(?:\+srv)?|redis|amqp):\/\/[^:\s/]+:)([^@\s]+)(@)/gi,
    replacement: '$1[REDACTED_PASSWORD]$3',
  },
  {
    name: 'generic_secret_assignment',
    regex: /(\b(?:api[_-]?key|secret[_-]?key|access[_-]?token|auth[_-]?token|private[_-]?key|client[_-]?secret|signing[_-]?password|store[_-]?password|key[_-]?password)\b\s*[:=]\s*["'])([^"'\r\n]{16,})(["'])/gi,
    replacement: (match, p1, value, p3) => {
      if (isPlaceholderValue(value)) return match;
      return `${p1}[REDACTED_SECRET]${p3}`;
    },
  },
];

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

export function redactSecrets(text) {
  let out = String(text || '');
  const hits = [];
  for (const rule of SECRET_PATTERNS) {
    let count = 0;
    out = out.replace(rule.regex, (...args) => {
      const fullMatch = args[0];
      const replaced = typeof rule.replacement === 'function'
        ? rule.replacement(...args)
        : fullMatch.replace(rule.regex, rule.replacement);
      if (replaced !== fullMatch) count++;
      return replaced;
    });
    if (count > 0) {
      hits.push({ rule: rule.name, count });
    }
  }
  return { text: out, redacted: hits.length > 0, hits };
}
