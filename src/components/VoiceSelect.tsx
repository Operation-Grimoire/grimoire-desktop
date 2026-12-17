import { groupVoices, selectedVoiceUri, voiceKey, type SpeechPrefs } from "../utils/readAloudVoices";
import { currentLang, useI18n } from "../i18n";
import { OptionSelect, type SelectOption, type SelectOptionGroup } from "./OptionSelect";

const languageNames = new Map<string, Intl.DisplayNames>();

/** A language's name in the UI language. */
export function languageLabel(lang: string): string {
  const key = voiceKey(lang);
  const ui = currentLang();
  let names = languageNames.get(ui);
  if (!names) {
    names = new Intl.DisplayNames([ui], { type: "language", fallback: "code" });
    languageNames.set(ui, names);
  }
  return names.of(key || "und") ?? key;
}

/** Picks the voice that reads novels in [lang]; voices that speak it come first. */
export function VoiceSelect({
  label,
  voices,
  lang,
  prefs,
  onSelect,
  size = "md",
  className,
}: {
  label: string;
  voices: SpeechSynthesisVoice[];
  lang: string;
  prefs: SpeechPrefs;
  onSelect: (voiceUri: string) => void;
  size?: "sm" | "md";
  className?: string;
}) {
  const { t } = useI18n();
  const { matching, other } = groupVoices(voices, lang);
  const options = (list: SpeechSynthesisVoice[]): SelectOption[] =>
    list.map((v) => ({ value: v.voiceURI, label: `${v.name} (${v.lang})` }));
  const system: SelectOption = { value: "", label: t("readAloud.systemVoice") };
  const groups: SelectOptionGroup[] =
    matching.length > 0
      ? [
          { options: [system] },
          { label: languageLabel(lang), options: options(matching) },
          ...(other.length > 0 ? [{ label: t("readAloud.otherLanguages"), options: options(other) }] : []),
        ]
      : [{ options: [system, ...options(other)] }];
  return (
    <OptionSelect
      label={label}
      value={selectedVoiceUri(voices, lang, prefs)}
      onChange={onSelect}
      groups={groups}
      size={size}
      className={className}
      contentClassName="max-h-[min(360px,var(--radix-select-content-available-height))]"
    />
  );
}
