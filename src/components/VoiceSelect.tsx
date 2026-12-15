import { groupVoices, selectedVoiceUri, voiceKey, type SpeechPrefs } from "../utils/readAloudVoices";
import { currentLang, useI18n } from "../i18n";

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
  className,
}: {
  label: string;
  voices: SpeechSynthesisVoice[];
  lang: string;
  prefs: SpeechPrefs;
  onSelect: (voiceUri: string) => void;
  className: string;
}) {
  const { t } = useI18n();
  const { matching, other } = groupVoices(voices, lang);
  const options = (list: SpeechSynthesisVoice[]) =>
    list.map((v) => (
      <option key={v.voiceURI} value={v.voiceURI} className="bg-[var(--bg-canvas)]">
        {v.name} ({v.lang})
      </option>
    ));
  return (
    <select
      aria-label={label}
      value={selectedVoiceUri(voices, lang, prefs)}
      onChange={(e) => onSelect(e.target.value)}
      className={`truncate rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-2 text-[var(--text-primary)] focus:border-[var(--accent)] focus:outline-none ${className}`}
    >
      <option value="" className="bg-[var(--bg-canvas)]">
        {t("readAloud.systemVoice")}
      </option>
      {matching.length > 0 ? (
        <>
          <optgroup label={languageLabel(lang)}>{options(matching)}</optgroup>
          {other.length > 0 && <optgroup label={t("readAloud.otherLanguages")}>
{options(other)}</optgroup>}
        </>
      ) : (
        options(other)
      )}
    </select>
  );
}
