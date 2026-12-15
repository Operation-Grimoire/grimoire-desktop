import { isMultiLanguage, normalizeLanguage } from "./extensionFilters.ts";
import type { MessageKey } from "../i18n/en.ts";

/** First-run steps, in order. */
export const ONBOARDING_STEPS = ["welcome", "languages", "appearance"] as const;
export type OnboardingStep = (typeof ONBOARDING_STEPS)[number];

export const ONBOARDING_STEP_TITLES: Record<OnboardingStep, MessageKey> = {
  welcome: "onboarding.welcomeTitle",
  languages: "onboarding.languagesTitle",
  appearance: "onboarding.appearanceTitle",
};

/** Offered before any repository has loaded, so a new install still has something to pick from. */
export const COMMON_CONTENT_LANGUAGES = [
  "en", "es", "pt", "fr", "de", "it", "ru", "uk", "pl", "tr", "ar", "id", "vi", "th", "ja", "ko", "zh",
];

export function clampOnboardingIndex(index: number): number {
  if (!Number.isFinite(index)) return 0;
  return Math.min(ONBOARDING_STEPS.length - 1, Math.max(0, Math.trunc(index)));
}

export function isLastOnboardingStep(index: number): boolean {
  return clampOnboardingIndex(index) === ONBOARDING_STEPS.length - 1;
}

export type OnboardingMove = { kind: "step"; index: number } | { kind: "finish" };

/** Where Next leads: the following step, or finishing on the last one. */
export function nextOnboardingMove(index: number): OnboardingMove {
  const current = clampOnboardingIndex(index);
  return isLastOnboardingStep(current) ? { kind: "finish" } : { kind: "step", index: current + 1 };
}

/** Where Back leads; it stays on the first step. */
export function previousOnboardingIndex(index: number): number {
  return Math.max(0, clampOnboardingIndex(index) - 1);
}

/**
 * Languages to offer: those of the known extensions plus the common ones and anything already saved,
 * without multi-language codes, sorted so the list does not jump as repositories load.
 */
export function onboardingLanguages(extensionLanguages: readonly string[], saved: readonly string[]): string[] {
  const codes = new Set<string>();
  for (const code of [...COMMON_CONTENT_LANGUAGES, ...extensionLanguages, ...saved]) {
    const lang = normalizeLanguage(code);
    if (lang && !isMultiLanguage(lang)) codes.add(lang);
  }
  return Array.from(codes).sort();
}

/** Toggles a language in an explicit selection; an empty selection means every language. */
export function toggleOnboardingLanguage(selected: readonly string[], code: string): string[] {
  const lang = normalizeLanguage(code);
  const next = new Set(selected.map(normalizeLanguage));
  if (next.has(lang)) next.delete(lang);
  else next.add(lang);
  return Array.from(next).sort();
}
