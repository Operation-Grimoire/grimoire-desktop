import { LOCALES, nativeLocaleName, useI18n, type AppLocalePref } from "../i18n";
import { htmlLangOf, isLocaleCode, resolveSystemLocale, systemLanguages } from "../i18n/locales";

/**
 * Android's App language picker: "System default" first, then every shipped language in its own
 * name. A choice applies at once, with no restart.
 */
export function AppLanguageSelect({ className = "" }: { className?: string }) {
  const { t, preference, setPreference } = useI18n();
  const system = nativeLocaleName(resolveSystemLocale(systemLanguages()));
  return (
    <select
      aria-label={t("onboarding.appLanguage")}
      value={preference}
      onChange={(e) => {
        const value = e.target.value;
        setPreference(isLocaleCode(value) ? value : ("system" satisfies AppLocalePref));
      }}
      className={`h-8 max-w-[220px] shrink-0 truncate rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-2 text-[12.5px] text-[var(--text-primary)] focus:border-[var(--accent)] focus:outline-none ${className}`}
    >
      <option value="system" className="bg-[var(--bg-canvas)]">
        {t("language.systemDefaultNamed", { name: system })}
      </option>
      {LOCALES.map((locale) => (
        <option key={locale.code} value={locale.code} lang={htmlLangOf(locale.code)} className="bg-[var(--bg-canvas)]">
          {locale.nativeName}
        </option>
      ))}
    </select>
  );
}
