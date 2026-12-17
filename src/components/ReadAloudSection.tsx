import { speechError } from "../utils/cloudSpeech";
import { SpeechSelect, SpeechKey } from "./SpeechControls";
import { onboardingLanguages } from "../utils/onboarding";
import { useEffect, useState } from "react";
import type { ReaderState } from "../api/types";
import { useDesktopPrefs } from "../utils/desktopPrefs";
import { readAloud, toggleVoicePreview, useReadAloud, useSpeechVoices } from "../utils/readAloudRuntime";
import { FALLBACK_VOICE_KEY, CLOUD_RATES, TTS_RATES, voiceKey, voicePatch } from "../utils/readAloudVoices";
import { PitchControls, PreviewButton } from "./ReadAloudBar";
import { SettingRow } from "./SettingRow";
import { ToggleSwitch } from "./ToggleSwitch";
import { OptionSelect } from "./OptionSelect";
import { languageLabel, VoiceSelect } from "./VoiceSelect";
import { useI18n } from "../i18n";

/** Read-aloud settings: playback, and a voice for each language in the library. */
export function ReadAloudSection({ state }: { state: ReaderState }) {
  const { t } = useI18n();
  const [prefs, updatePrefs] = useDesktopPrefs();
  const cloud = prefs.ttsEngine === "elevenLabs";
  const { voices = [], error: voiceError } = useSpeechVoices(cloud);

  const [added, setAdded] = useState<string[]>([]);
  const previewKey = useReadAloud()?.previewKey ?? null;

  useEffect(() => () => readAloud?.stopPreview(), []);

  if (!readAloud) return null;

  const languages = [
    ...new Set([
      ...state.library.map((b) => voiceKey(b.novel.lang)),
      ...Object.keys(cloud ? prefs.cloudVoices : prefs.ttsVoiceByLanguage),
      ...added,
    ]),
  ]
    .filter((key) => key !== FALLBACK_VOICE_KEY)
    .sort((a, b) => languageLabel(a).localeCompare(languageLabel(b)));

  const otherLanguages = onboardingLanguages(
    [...state.sources.map(s => voiceKey(s.lang)), ...voices.map(v => voiceKey(v.lang)), "hi"],
    prefs.contentLanguages.map(voiceKey),
  ).filter(lang => !languages.includes(lang)).sort((a, b) => languageLabel(a).localeCompare(languageLabel(b)));

  return (
    <section className="border-t border-[var(--border-hairline)] pt-6">
      <h2 className="text-[11.5px] font-semibold uppercase tracking-wider text-[var(--accent)]">{t("readAloud.title")}</h2>
      <p className="mt-1 text-[12px] text-[var(--text-secondary)]">{cloud ? t("readAloud.cloudSummary") : t("readAloud.sectionDescription")}</p>

      <div className="mt-3 divide-y divide-[var(--border-hairline)] rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/60">
        <SpeechSelect />
        {cloud && <><SpeechKey /><SpeechSelect model /></>}
        {cloud && !voiceError && voices.length === 0 && (
          <p className="px-4 py-3 text-meta text-muted-foreground" role="status">
            {t("common.loading")}
          </p>
        )}
        {voiceError && voiceError !== "missing" && (
          <p className="px-4 py-3 text-meta text-muted-foreground" role="status">{speechError(voiceError)}</p>
        )}
        <SettingRow title={t("readAloud.speed")} subtitle={t("readAloud.speedSummary")}>
          <OptionSelect
            label={t("readAloud.speed")}
            value={String(cloud ? prefs.cloudRate : prefs.ttsRate)}
            onChange={(value) => updatePrefs(cloud ? { cloudRate: Number(value) } : { ttsRate: Number(value) })}
            className="w-[96px] tabular-nums"
            options={(cloud ? CLOUD_RATES : TTS_RATES).map((r) => ({ value: String(r), label: `${r}×` }))}
          />
        </SettingRow>
        {!cloud && <SettingRow title={t("readAloud.pitch")} subtitle={t("readAloud.pitchSummary")}>
          <PitchControls
            value={prefs.ttsPitch}
            onChange={(ttsPitch) => updatePrefs({ ttsPitch })}
            buttonClass="flex h-7 w-7 items-center justify-center rounded-md border border-[var(--border-hairline)] bg-[var(--bg-elevated)] hover:bg-[var(--bg-surface-hover)] disabled:opacity-30"
          />
        </SettingRow>}
        <SettingRow title={t("readAloud.autoAdvance")} subtitle={t("readAloud.autoAdvanceSummary")}>
          <ToggleSwitch
            label={t("readAloud.autoAdvance")}
            checked={prefs.ttsAutoAdvance}
            onChange={(ttsAutoAdvance) => updatePrefs({ ttsAutoAdvance })}
          />
        </SettingRow>
        {(!cloud || voices.length > 0) && [...languages, FALLBACK_VOICE_KEY].map((lang) => {
          const name = lang === FALLBACK_VOICE_KEY ? t("readAloud.defaultVoice") : languageLabel(lang);
          return (
            <SettingRow
              key={lang || "fallback"}
              title={t("readAloud.voiceFor", { name })}
              subtitle={
                lang === FALLBACK_VOICE_KEY
                  ? cloud ? t("readAloud.automatic") : t("readAloud.fallbackVoiceSummary")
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
                  className="w-[190px]"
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
        {(!cloud || voices.length > 0) && otherLanguages.length > 0 && (
          <SettingRow title={t("readAloud.otherLanguages")} subtitle={t("readAloud.voicesSummary")}>
            <OptionSelect
              label={t("readAloud.otherLanguages")}
              value=""
              options={[
                { value: "", label: t("onboarding.contentLanguages") },
                ...otherLanguages.map(value => ({ value, label: languageLabel(value) })),
              ]}
              onChange={value => { if (value) setAdded(previous => [...previous, value]); }}
            />
          </SettingRow>
        )}
      </div>
    </section>
  );
}
