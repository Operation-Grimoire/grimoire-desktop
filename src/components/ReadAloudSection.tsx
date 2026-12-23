import { speechError } from "../utils/cloudSpeech";
import { SpeechSelect, SpeechKey } from "./SpeechControls";
import { onboardingLanguages } from "../utils/onboarding";
import { useEffect, useState } from "react";
import type { ReaderState } from "../api/types";
import { useDesktopPrefs } from "../utils/desktopPrefs";
import { readAloud, toggleVoicePreview, useReadAloud, useSpeechVoices } from "../utils/readAloudRuntime";
import { FALLBACK_VOICE_KEY, CLOUD_RATES, TTS_RATES, voiceKey, voicePatch } from "../utils/readAloudVoices";
import { PitchControls, PreviewButton } from "./ReadAloudBar";
import { SettingGroup, SettingRow, SettingsPage, SwitchRow } from "./SettingRow";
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
    <SettingsPage title={t("readAloud.title")}>
      <SettingGroup>
        <SpeechSelect />
        {cloud && <><SpeechKey /><SpeechSelect model /></>}
        <SettingRow title={t("readAloud.speed")}>
          <OptionSelect
            label={t("readAloud.speed")}
            value={String(cloud ? prefs.cloudRate : prefs.ttsRate)}
            onChange={(value) => updatePrefs(cloud ? { cloudRate: Number(value) } : { ttsRate: Number(value) })}
            className="w-[96px] tabular-nums"
            options={(cloud ? CLOUD_RATES : TTS_RATES).map((r) => ({ value: String(r), label: `${r}×` }))}
          />
        </SettingRow>
        {!cloud && (
          <SettingRow title={t("readAloud.pitch")}>
            <PitchControls value={prefs.ttsPitch} onChange={(ttsPitch) => updatePrefs({ ttsPitch })} />
          </SettingRow>
        )}
        <SwitchRow
          title={t("readAloud.autoAdvance")}
          checked={prefs.ttsAutoAdvance}
          onChange={(ttsAutoAdvance) => updatePrefs({ ttsAutoAdvance })}
        />
      </SettingGroup>

      <SettingGroup title={t("readAloud.voice")}>
        {voiceError && voiceError !== "missing" ? (
          <p className="py-2 text-body text-muted-foreground" role="status">{speechError(voiceError)}</p>
        ) : cloud && voices.length === 0 ? (
          <p className="py-2 text-body text-muted-foreground" role="status">{t("common.loading")}</p>
        ) : null}
        {(!cloud || voices.length > 0) && [...languages, FALLBACK_VOICE_KEY].map((lang) => {
          const name = lang === FALLBACK_VOICE_KEY ? t("readAloud.defaultVoice") : languageLabel(lang);
          return (
            <SettingRow
              key={lang || "fallback"}
              title={name}
              hint={lang === FALLBACK_VOICE_KEY && !cloud ? t("readAloud.fallbackVoiceSummary") : undefined}
            >
              <div className="flex shrink-0 items-center gap-1">
                <PreviewButton
                  name={name}
                  active={previewKey === `settings:${lang}`}
                  onClick={() => toggleVoicePreview(`settings:${lang}`, lang)}
                />
                <VoiceSelect
                  label={t("readAloud.voiceForAria", { name })}
                  voices={voices}
                  lang={lang}
                  prefs={prefs}
                  onSelect={(uri) => updatePrefs(voicePatch(lang, uri, prefs))}
                  className="w-[220px]"
                />
              </div>
            </SettingRow>
          );
        })}
        {(!cloud || voices.length > 0) && otherLanguages.length > 0 && (
          <SettingRow title={t("readAloud.otherLanguages")}>
            <OptionSelect
              label={t("readAloud.otherLanguages")}
              value=""
              className="w-[220px]"
              options={[
                { value: "", label: t("onboarding.contentLanguages") },
                ...otherLanguages.map(value => ({ value, label: languageLabel(value) })),
              ]}
              onChange={value => { if (value) setAdded(previous => [...previous, value]); }}
            />
          </SettingRow>
        )}
      </SettingGroup>
    </SettingsPage>
  );
}
