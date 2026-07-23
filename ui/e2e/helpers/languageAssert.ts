import { expect } from "@playwright/test";

function countMatches(value: string, pattern: RegExp): number {
  return value.match(pattern)?.length ?? 0;
}

export function expectEnglishDominant(text: string): void {
  const cjkCount = countMatches(text, /[\u3400-\u9fff]/g);
  const latinWordCount = countMatches(text, /\b[A-Za-z]{2,}\b/g);

  expect(latinWordCount, `Expected English-dominant answer: ${text}`).toBeGreaterThan(
    0,
  );
  expect(cjkCount, `Expected little or no Chinese text: ${text}`).toBeLessThan(4);
}

export function expectChineseDominant(text: string): void {
  const cjkCount = countMatches(text, /[\u3400-\u9fff]/g);
  const latinWordCount = countMatches(text, /\b[A-Za-z]{2,}\b/g);

  expect(cjkCount, `Expected Chinese-dominant answer: ${text}`).toBeGreaterThanOrEqual(
    4,
  );
  expect(
    cjkCount,
    `Expected Chinese to dominate Latin words: ${text}`,
  ).toBeGreaterThanOrEqual(latinWordCount);
}
