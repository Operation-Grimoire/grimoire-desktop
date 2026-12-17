import type { SpeechEngine } from "./readAloud";
import type { SpeechVoice } from "./readAloudVoices";
import { t } from "../i18n/runtime.ts";

export interface CloudReply {
  error?: string;
  hasElevenLabsApiKey?: boolean;
  voices?: SpeechVoice[];
  audio?: string;
}

export function speechError(code?: string) {
  switch (code) {
    case "unavailable": return t("readAloud.unavailable");
    case "emptyAccount": return t("readAloud.emptyAccount");
    case "auth": return t("readAloud.auth");
    case "plan": return t("readAloud.plan");
    case "limit": return t("readAloud.limit");
    case "missing": return t("readAloud.missing");
    case "offline": return t("chapterList.offline");
    case "storage": return t("readAloud.storage");
    default: return t("readAloud.request");
  }
}

/** Only one clip plays. Start at most one extra synthesis once playback actually begins. */
export function cloudSpeech(
  voices: () => Promise<CloudReply>,
  request: (method: string, params?: Record<string, unknown>) => Promise<CloudReply>,
): SpeechEngine {
  let current: HTMLAudioElement | null = null;
  let paused = false;
  let ahead: { id: string; result: Promise<CloudReply> } | null = null;
  function release() {
    const audio = current;
    current = null;
    if (!audio) return;
    audio.onended = audio.onerror = audio.onplaying = null;
    audio.pause();
    if (audio.src) URL.revokeObjectURL(audio.src);
    audio.removeAttribute("src");
    audio.load();
  }
  function cancel() {
    if (current || ahead) void request("elevenLabsCancel");
    ahead = null;
    release();
  }
  function play(audio: HTMLAudioElement) {
    void audio.play().catch(() => {
      if (!paused && current === audio && audio.paused) audio.dispatchEvent(new Event("error"));
    });
  }
  return {
    speak(text, { rate, cloud, nextText }, { onEnd, onError }) {
      if (!cloud) throw new Error();
      // A skip to the prefetched clip should reuse its in-flight request. Any
      // different synthesis supersedes the previous one in the sidecar.
      release();
      const audio = new Audio();
      current = audio;
      paused = false;
      const fail = (message: string) => {
        if (current !== audio) return;
        cancel();
        onError(message);
      };
      audio.onended = () => {
        if (current !== audio) return;
        release();
        onEnd();
      };
      audio.onerror = () => fail(t("readAloud.playError"));
      void voices().then(async ({ voices: list = [], error }) => {
        if (current !== audio) return;
        if (error) return fail(speechError(error));
        const voice = list.find(v => v.voiceURI === cloud.preferred) ??
          list.find(v => v.voiceURI === cloud.fallback) ?? list.find(v => v.default);
        if (!voice) return fail(list.length ? t("readAloud.noVoice") : speechError("emptyAccount"));
        const synthesize = (chunk: string) => {
          const params = { text: chunk, voice: voice.voiceURI, model: cloud.model, rate };
          const id = JSON.stringify(params);
          return { id, result: ahead?.id === id ? ahead.result : request("elevenLabsSynthesize", params) };
        };
        const pending = synthesize(text);
        ahead = null;
        const reply = await pending.result;
        if (current !== audio) return;
        if (!reply.audio) return fail(speechError(reply.error));
        const bytes = Uint8Array.from(atob(reply.audio), c => c.charCodeAt(0));
        audio.src = URL.createObjectURL(new Blob([bytes], { type: "audio/mpeg" }));
        audio.onplaying = () => {
          audio.onplaying = null;
          if (nextText && current === audio) ahead = synthesize(nextText);
        };
        if (!paused) play(audio);
      }).catch(() => fail(speechError()));
    },
    cancel,
    pause() {
      paused = true;
      current?.pause();
    },
    resume() {
      if (!current) return false;
      paused = false;
      if (current.src) play(current);
      return true;
    },
  };
}

/** Keep pause and cancellation routed to the engine that owns the current audio. */
export function switchableSpeech(system: SpeechEngine | null, cloud: SpeechEngine): SpeechEngine {
  let active: SpeechEngine | null = null;
  return {
    speak(text, options, callbacks) {
      const engine = options.cloud ? cloud : system;
      if (active !== engine) active?.cancel();
      active = engine;
      if (engine) engine.speak(text, options, callbacks);
      else callbacks.onError(t("readAloud.unavailable"));
    },
    pause: () => active?.pause(),
    resume: () => active?.resume() ?? false,
    cancel() {
      active?.cancel();
      active = null;
    },
  };
}
