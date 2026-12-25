import type { ReaderPage } from "../api/types";
import { lettersBefore } from "./readerProgress.ts";

/** Android's pitch stepper: 0.50×–2.00× in 0.05 steps, 1.00× by default. */
export const TTS_PITCH = { min: 0.5, max: 2, step: 0.05, default: 1 } as const;
export const TTS_RATE = { min: 0.5, max: 2.5, default: 1 } as const;
export const TTS_RATES = [0.75, 1.0, 1.25, 1.5, 1.75, 2.0] as const;

/** The voice in use when the novel's language is unknown; see [voiceKey]. */
export const FALLBACK_VOICE_KEY = "";

const UNKNOWN_LANGUAGES = new Set(["all", "multi", "mul", "und", "xx", "unknown"]);

/** The parts of a SpeechSynthesisVoice that selection needs. */
export interface SpeechVoice {
  voiceURI: string;
  name: string;
  lang: string;
  default: boolean;
  community?: boolean;
}

export const CLOUD_MODELS = {
  eleven_multilingual_v2: "Multilingual v2",
  eleven_flash_v2_5: "Flash v2.5",
  eleven_turbo_v2_5: "Turbo v2.5",
} as const;

export const CLOUD_RATES = Array.from({ length: 11 }, (_, i) => (70 + i * 5) / 100);

export interface EnginePrefs {
  ttsEngine: "system" | "elevenLabs";
  cloudModel: keyof typeof CLOUD_MODELS;
  cloudRate: number;
  cloudVoice: string;
  cloudVoices: Record<string, string>;
}

export interface SpeechPrefs extends EnginePrefs {
  ttsRate: number;
  ttsPitch: number;
  /** The voice for novels without a known language, and for its own language until one is picked. */
  ttsVoiceUri: string;
  /** Language code to voice URI; "" is an explicit choice of the system voice. */
  ttsVoiceByLanguage: Record<string, string>;
}

export interface SpeechOptions<V extends SpeechVoice = SpeechVoice> {
  cloud?: { model: string; preferred: string; fallback: string };
  nextText?: string;
  rate: number;
  pitch: number;
  /** Null lets the system pick. */
  voice: V | null;
  /** BCP 47 tag for the system's pick; null keeps the system default. */
  lang: string | null;
}

/** Snaps to the pitch step inside the range, so repeated steps never drift; anything else is the default. */
export function clampPitch(value: unknown): number {
  if (typeof value !== "number" || !Number.isFinite(value)) return TTS_PITCH.default;
  const bounded = Math.min(TTS_PITCH.max, Math.max(TTS_PITCH.min, value));
  return Math.round(Math.round(bounded / TTS_PITCH.step) * TTS_PITCH.step * 100) / 100;
}

/** Keeps the string entries of a stored language-to-voice map, keyed as [voiceKey]. */
export function normalizeVoiceMap(value: unknown): Record<string, string> {
  if (!value || typeof value !== "object" || Array.isArray(value)) return {};
  const entries = Object.entries(value)
    .map(([lang, uri]) => [voiceKey(lang), uri] as const)
    .filter((entry): entry is readonly [string, string] => entry[0] !== "" && typeof entry[1] === "string");
  return Object.fromEntries(entries);
}

/** The base language code ("pt" for "pt-BR" or "pt_BR"), or "" for several or unknown languages. */
export function voiceKey(lang: string | null | undefined): string {
  const base = (lang ?? "").trim().toLowerCase().split(/[-_]/)[0];
  return /^[a-z]{2,3}$/.test(base) && !UNKNOWN_LANGUAGES.has(base) ? base : FALLBACK_VOICE_KEY;
}

/**
 * The stored choice for [lang]: its own pick, else the fallback voice when that speaks the language,
 * else "" for the system voice. A voice that is no longer installed counts as not picked.
 */
export function selectedVoiceUri(voices: readonly SpeechVoice[], lang: string, prefs: SpeechPrefs): string {
  const key = voiceKey(lang);
  if (prefs.ttsEngine === "elevenLabs") {
    const preferred = prefs.cloudVoices[key] || prefs.cloudVoice;
    return voices.some(v => v.voiceURI === preferred) ? preferred :
      voices.find(v => v.voiceURI === prefs.cloudVoice)?.voiceURI ?? "";
  }
  const fallback = voices.find((v) => v.voiceURI === prefs.ttsVoiceUri);
  if (key === FALLBACK_VOICE_KEY) return fallback?.voiceURI ?? "";
  const pick = Object.hasOwn(prefs.ttsVoiceByLanguage, key) ? prefs.ttsVoiceByLanguage[key] : undefined;
  if (pick === "") return "";
  if (pick && voices.some((v) => v.voiceURI === pick)) return pick;
  return fallback && voiceKey(fallback.lang) === key ? fallback.voiceURI : "";
}

/** The preference change that picks [uri] ("" for the system voice) for novels in [lang]. */
export function voicePatch(lang: string, uri: string, prefs: SpeechPrefs): Partial<SpeechPrefs> {
  const key = voiceKey(lang);
  if (prefs.ttsEngine === "elevenLabs") {
    if (!key) return { cloudVoice: uri };
    const cloudVoices = { ...prefs.cloudVoices };
    if (uri) cloudVoices[key] = uri;
    else delete cloudVoices[key];
    return { cloudVoices };
  }
  if (key === FALLBACK_VOICE_KEY) return { ttsVoiceUri: uri };
  return { ttsVoiceByLanguage: { ...prefs.ttsVoiceByLanguage, [key]: uri } };
}

export function speechOptions<V extends SpeechVoice>(
  voices: readonly V[],
  lang: string,
  prefs: SpeechPrefs,
): SpeechOptions<V> {
  if (prefs.ttsEngine === "elevenLabs") {
    return {
      rate: prefs.cloudRate, pitch: 1, voice: null, lang,
      cloud: { model: prefs.cloudModel, preferred: prefs.cloudVoices[voiceKey(lang)] || "", fallback: prefs.cloudVoice },
    };
  }
  const uri = selectedVoiceUri(voices, lang, prefs);
  const voice = uri ? (voices.find((v) => v.voiceURI === uri) ?? null) : null;
  return {
    rate: prefs.ttsRate,
    pitch: clampPitch(prefs.ttsPitch),
    voice,
    lang: voice ? voice.lang : systemVoiceLang(voices, lang),
  };
}

/** A language tag the system can speak for [lang]; null when its default voice already does, or none can. */
function systemVoiceLang(voices: readonly SpeechVoice[], lang: string): string | null {
  const key = voiceKey(lang);
  if (key === FALLBACK_VOICE_KEY) return null;
  const matching = voices.filter((v) => voiceKey(v.lang) === key);
  if (matching.length === 0 || matching.some((v) => v.default)) return null;
  return matching[0].lang;
}

/** Splits [voices] into those that speak [lang] and the rest, each sorted by name. */
export function groupVoices<V extends SpeechVoice>(voices: readonly V[], lang: string): { matching: V[]; other: V[] } {
  const key = voiceKey(lang);
  const sorted = [...voices].sort((a, b) => a.name.localeCompare(b.name));
  if (key === FALLBACK_VOICE_KEY) return { matching: [], other: sorted };
  return {
    matching: sorted.filter((v) => voiceKey(v.lang) === key),
    other: sorted.filter((v) => voiceKey(v.lang) !== key),
  };
}

const PREVIEW_SAMPLES: Record<string, string> = {
  es: "Esta es una muestra de la voz seleccionada.",
  fr: "Ceci est un aperçu de la voix sélectionnée.",
  de: "Dies ist eine Hörprobe der ausgewählten Stimme.",
  it: "Questa è un'anteprima della voce selezionata.",
  pt: "Esta é uma amostra da voz selecionada.",
  ru: "Это пример выбранного голоса.",
  ja: "これは選択した音声のサンプルです。",
  ko: "선택한 음성의 미리듣기입니다.",
  zh: "这是所选语音的预览。",
  ar: "هذه عينة من الصوت المحدد.",
  hi: "यह चयनित आवाज़ का एक नमूना है।",
  id: "Ini adalah contoh suara yang dipilih.",
};

/** A short sample in the language the voice speaks, with Android's wording. */
export function previewSample(lang: string | null): string {
  const key = voiceKey(lang);
  return Object.hasOwn(PREVIEW_SAMPLES, key) ? PREVIEW_SAMPLES[key] : "This is a preview of the selected voice.";
}

export interface Utterance {
  /** The reader page the text comes from, for highlighting and the saved position. */
  ordinal: number;
  text: string;
  /** Letters of this paragraph before this utterance starts (for TextPlaces). */
  letter: number;
}

/** Android's limit; engines reject or cut off much longer input. */
export const MAX_UTTERANCE_CHARS = 3500;

/** One utterance per text paragraph; a paragraph over the limit is split between sentences. */
export function buildUtterances(pages: readonly ReaderPage[], maxChars = MAX_UTTERANCE_CHARS): Utterance[] {
  const out: Utterance[] = [];
  for (const page of pages) {
    if (page.kind !== "text") continue;
    let letter = 0;
    for (const text of splitText(page.text.trim(), maxChars)) {
      out.push({ ordinal: page.ordinal, text, letter });
      letter += lettersBefore(text, text.length);
    }
  }
  return out;
}

function splitText(text: string, maxChars: number): string[] {
  if (!text) return [];
  if (text.length <= maxChars) return [text];
  const slices: string[] = [];
  let current = "";
  const flush = () => {
    if (current.trim()) slices.push(current.trim());
    current = "";
  };
  for (const sentence of text.match(/[^.!?。！？\n]*[.!?。！？\n]+["'”’」』)\]]*\s*|[^.!?。！？\n]+$/g) ?? [text]) {
    if (current.length + sentence.length > maxChars) flush();
    let rest = sentence;
    while (rest.length > maxChars) {
      // A sentence over the limit breaks at its last space, or between whole characters.
      const space = rest.lastIndexOf(" ", maxChars);
      let cut = space > 0 ? space : maxChars;
      if (/[\uD800-\uDBFF]/.test(rest[cut - 1])) cut -= 1;
      slices.push(rest.slice(0, cut).trim());
      rest = rest.slice(cut);
    }
    current += rest;
  }
  flush();
  return slices.filter(Boolean);
}

export type ReadAloudShortcut = "toggle" | "previousParagraph" | "nextParagraph";

/** Extra reader keys while the read-aloud bar is open. None is bound elsewhere in the reader or the app. */
export function readAloudShortcut(key: string, open: boolean): ReadAloudShortcut | null {
  if (!open) return null;
  switch (key.toLowerCase()) {
    case "p":
      return "toggle";
    case ",":
      return "previousParagraph";
    case ".":
      return "nextParagraph";
    default:
      return null;
  }
}
