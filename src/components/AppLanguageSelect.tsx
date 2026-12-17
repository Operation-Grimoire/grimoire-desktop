import { LOCALES, nativeLocaleName, useI18n, type AppLocalePref } from "../i18n";
import { htmlLangOf, isLocaleCode, resolveSystemLocale, systemLanguages } from "../i18n/locales";
import { OptionSelect } from "./OptionSelect";

/**
 * Android's App language picker: "System default" first, then every shipped language in its own
 * name. A choice applies at once, with no restart.
 */
export function AppLanguageSelect({ className = "" }: { className?: string }) {
  const { t, preference, setPreference } = useI18n();
  const system = nativeLocaleName(resolveSystemLocale(systemLanguages()));
  return (
    <OptionSelect
      label={t("onboarding.appLanguage")}
      value={preference}
      onChange={(value) => setPreference(isLocaleCode(value) ? value : ("system" satisfies AppLocalePref))}
      className={`w-[220px] ${className}`}
      contentClassName="max-h-[min(360px,var(--radix-select-content-available-height))]"
      options={[
        { value: "system", label: t("language.systemDefaultNamed", { name: system }) },
        ...LOCALES.map((locale) => ({ value: locale.code, label: locale.nativeName, lang: htmlLangOf(locale.code) })),
      ]}
    />
  );
}
