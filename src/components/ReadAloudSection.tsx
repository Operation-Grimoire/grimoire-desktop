import { useEffect } from "react";
import type { ReaderState } from "../api/types";
import { useDesktopPrefs } from "../utils/desktopPrefs";
import { readAloud, toggleVoicePreview, useReadAloud, useSpeechVoices } from "../utils/readAloudRuntime";
import { FALLBACK_VOICE_KEY, TTS_RATES, voiceKey, voicePatch } from "../utils/readAloudVoices";
import { PitchControls, PreviewButton } from "./ReadAloudBar";
import { SettingRow } from "./SettingRow";
import { ToggleSwitch } from "./ToggleSwitch";
import { languageLabel, VoiceSelect } from "./VoiceSelect";
import { useI18n } from "../i18n";

/** Read-aloud settings: playback, and a voice for each language in the library. */
export function ReadAloudSection({ state }: { state: ReaderState }) {
  const { t } = useI18n();
  const [prefs, updatePrefs] = useDesktopPrefs();
  const voices = useSpeechVoices();
  const previewKey = useReadAloud()?.previewKey ?? null;

  useEffect(() => () => readAloud?.stopPreview(), []);

  if (!readAloud) return null;

  const languages = [
    ...new Set([...state.library.map((b) => voiceKey(b.novel.lang)), ...Object.keys(prefs.ttsVoiceByLanguage)]),
  ]
    .filter((key) => key !== FALLBACK_VOICE_KEY)
    .sort((a, b) => languageLabel(a).localeCompare(languageLabel(b)));

  return (
    <section className="border-t border-[var(--border-hairline)] pt-6">
      <h2 className="text-[11.5px] font-semibold uppercase tracking-wider text-[var(--accent)]">{t("readAloud.title")}</h2>
      <p className="mt-1 text-[12px] text-[var(--text-secondary)]">{t("readAloud.sectionDescription")}</p>

      <div className="mt-3 divide-y divide-[var(--border-hairline)] rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/60">
        <SettingRow title={t("readAloud.speed")} subtitle={t("readAloud.speedSummary")}>
          <select
            aria-label={t("readAloud.speed")}
            value={prefs.ttsRate}
            onChange={(e) => updatePrefs({ ttsRate: Number(e.target.value) })}
            className="h-8 rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-2 text-[12.5px] tabular-nums text-[var(--text-primary)] focus:border-[var(--accent)] focus:outline-none"
          >
            {TTS_RATES.map((r) => (
              <option key={r} value={r} className="bg-[var(--bg-canvas)]">
                {r}×
              </option>
            ))}
          </select>
        </SettingRow>
        <SettingRow title={t("readAloud.pitch")} subtitle={t("readAloud.pitchSummary")}>
          <PitchControls
            value={prefs.ttsPitch}
            onChange={(ttsPitch) => updatePrefs({ ttsPitch })}
            buttonClass="flex h-7 w-7 items-center justify-center rounded-md border border-[var(--border-hairline)] bg-[var(--bg-elevated)] hover:bg-[var(--bg-surface-hover)] disabled:opacity-30"
          />
        </SettingRow>
        <SettingRow title={t("readAloud.autoAdvance")} subtitle={t("readAloud.autoAdvanceSummary")}>
          <ToggleSwitch
            label={t("readAloud.autoAdvance")}
            checked={prefs.ttsAutoAdvance}
            onChange={(ttsAutoAdvance) => updatePrefs({ ttsAutoAdvance })}
          />
        </SettingRow>
        {[...languages, FALLBACK_VOICE_KEY].map((lang) => {
          const name = lang === FALLBACK_VOICE_KEY ? t("readAloud.defaultVoice") : languageLabel(lang);
          return (
            <SettingRow
              key={lang || "fallback"}
              title={t("readAloud.voiceFor", { name })}
              subtitle={
                lang === FALLBACK_VOICE_KEY
                  ? t("readAloud.fallbackVoiceSummary")
                  : t("readAloud.languageVoiceSummary")
              }
            >
              <div className="flex shrink-0 items-center gap-2">
                <VoiceSelect
                  label={t("readAloud.voiceForAria", { name })}

                  voices={voices}
                  lang={lang}
                  prefs={prefs}
                  onSelect={(uri) => updatePrefs(voicePatch(lang, uri, prefs))}
                  className="h-8 w-[190px] text-[12.5px]"
                />
                <PreviewButton
                  name={name}
                  active={previewKey === `settings:${lang}`}
                  onClick={() => toggleVoicePreview(`settings:${lang}`, lang)}
                />
              </div>
            </SettingRow>
          );
        })}
      </div>
    </section>
  );
}
