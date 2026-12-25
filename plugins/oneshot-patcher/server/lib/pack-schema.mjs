import { z } from 'zod';

export const evidenceFields = {
  include_navigation: z.boolean().describe('Pack only: add read-only slice navigation and static graph coverage if space permits.').optional(),
  reference_slices: z.preprocess(
    // Reject a mixed request before record parsing silently strips this key.
    v => v && Object.hasOwn(v, '__proto__') ? null : v,
    z.record(
      z.string().min(1).max(512),
      z.array(z.array(z.number().int().positive()).length(2).refine(([a, b]) => a <= b)).min(1).max(128),
    ).refine(refs => {
      const lists = Object.values(refs);
      return lists.length > 0 && lists.length <= 32 && lists.reduce((n, v) => n + v.length, 0) <= 128;
    }),
  ).meta({ minProperties: 1, maxProperties: 32,
    description: 'Pack only: read-only ranges per relative path, 1-based inclusive; 128 ranges total.' }).optional(),
  include_test_contracts: z.boolean().describe('Pack only: include matching JS/TS and Kotlin JUnit tests as read-only evidence, never execute them.').optional(),
  include_contracts: z.boolean().describe('Pack only: read-only JS/TS caller and argument sources or Kotlin type and consumer excerpts.').optional(),
  mentioned_refs: z.array(z.string().min(3).max(641).regex(
    /^[^:\\\p{Cc}]+:[A-Za-z_$][\w$]{0,127}$/u)).min(1).max(8)
    .describe('Read-only path:name references to JS/TS exports or Kotlin .kt top-level declarations; requires include_contracts.').optional(),
  test_hint: z.string().min(1).max(160).refine(
    v => !!v.trim() && v.isWellFormed() && !/[\p{Cc}\u2028\u2029]/u.test(v))
    .describe('Optional literal test title or Kotlin method name hint for include_test_contracts.').optional(),
};
