import { useEffect, useMemo, useState, useSyncExternalStore } from "react";
import { invoke } from "@tauri-apps/api/core";
import { cloudSpeech, switchableSpeech, type CloudReply } from "./cloudSpeech";
import type { SpeechVoice } from "./readAloudVoices";
import { coverUrl, rpc } from "../api/client";
import type { ReaderState } from "../api/types";
import { PREFS_EVENT, readDesktopPrefs } from "./desktopPrefs";
import { ReadAloudController, type ChapterTarget, type ReadAloudChapter, type SpeechEngine } from "./readAloud";
import { ReadAloudMediaSession, silentWav, type MediaAnchor } from "./readAloudMediaSession";
import { buildUtterances, previewSample, speechOptions } from "./readAloudVoices";
import { flushReaderBeforeNavigate } from "./readerFlush";
import { utteranceIndexForPlace } from "./readerProgress";
import type { ReaderPage } from "../api/types";

export const readAloudSupported = typeof window !== "undefined" && ("speechSynthesis" in window || "Audio" in window);

export async function speechRpc(method: string, params = {}): Promise<CloudReply> {
  try {
    return await invoke<CloudReply>("rpc_call", { method, params });
  } catch {
    return { error: "request" };
  }
}

let catalog: Promise<CloudReply> | null = null;
const voicesEvent = "grimoire:cloud-voices";
function loadVoices() {
  if (!catalog) {
    const pending = speechRpc("elevenLabsVoices");
    catalog = pending;
    void pending.then(reply => {
      if (reply.error && catalog === pending) catalog = null;
    });
  }
  return catalog;
}

export function refreshVoices(reply?: CloudReply) {
  catalog = reply?.voices ? Promise.resolve(reply) : null;
  window.dispatchEvent(new Event(voicesEvent));
}

function optionsFor(lang: string) {
  return speechOptions(window.speechSynthesis?.getVoices() ?? [], lang, readDesktopPrefs());
}

/** Chapters are opened through App's switch handling, which covers the gap while one loads. */
let chapterSwitch: { start: () => void; fail: () => void } | null = null;
/** Supplies the reader's current reading place in [0, 1] so Read-aloud starts at the page place. */
let currentPagePlace: { key: string; pages: readonly ReaderPage[]; place: () => number } | null = null;

export function setReadAloudStartPlace(
  binding: { key: string; pages: readonly ReaderPage[]; place: () => number } | null,
): void {
  currentPagePlace = binding;
}

function webSpeechEngine(synth: SpeechSynthesis): SpeechEngine {
  // Chromium collects an utterance nobody references, and its end event with it.
  let current: SpeechSynthesisUtterance | null = null;
  const clear = () => {
    current = null;
    if (synth.speaking || synth.pending || synth.paused) synth.cancel();
    // Cancelling keeps the paused state, which would hold back the next utterance.
    if (synth.paused) synth.resume();
  };
  return {
    speak(text, options, { onEnd, onError }) {
      clear();
      const utterance = new SpeechSynthesisUtterance(text);
      utterance.rate = options.rate;
      utterance.pitch = options.pitch;
      if (options.voice) utterance.voice = options.voice as SpeechSynthesisVoice;
      if (options.lang) utterance.lang = options.lang;
      utterance.onend = onEnd;
      utterance.onerror = () => onError();
      current = utterance;
      synth.speak(utterance);
    },
    pause: () => synth.pause(),
    resume() {
      if (!current || (!synth.paused && !synth.speaking)) return false;
      synth.resume();
      return true;
    },
    cancel: clear,
  };
}

function silentAnchor(): MediaAnchor {
  let audio: HTMLAudioElement | null = null;
  return {
    play() {
      if (!audio) {
        audio = new Audio(URL.createObjectURL(new Blob([silentWav()], { type: "audio/wav" })));
        audio.loop = true;
      }
      // Without it only the system media controls are missing.
      void audio.play().catch(() => {});
    },
    pause: () => audio?.pause(),
    stop() {
      if (!audio) return;
      audio.pause();
      URL.revokeObjectURL(audio.src);
      audio.removeAttribute("src");
      audio.load();
      audio = null;
    },
  };
}

const chapterIdentity = (chapter: ReadAloudChapter) => ({
  sourceId: chapter.sourceId,
  novelUrl: chapter.novelUrl,
  chapterUrl: chapter.url,
  chapterSession: chapter.chapterSession,
});

// The controller outlives ReaderView. A private utterance can finish after recording resumes.
let recording = false;
let publicUtterance = false;

function createReadAloud(): ReadAloudController {
  const controller = new ReadAloudController({
    engine: switchableSpeech(
      window.speechSynthesis ? webSpeechEngine(window.speechSynthesis) : null,
      cloudSpeech(loadVoices, speechRpc),
    ),
    options: optionsFor,
    autoAdvance: () => readDesktopPrefs().ttsAutoAdvance,
    async openChapter(target, finished) {
      void flushReaderBeforeNavigate();
      chapterSwitch?.start();
      try {
        await (finished ? rpc("readNext", { chapterSession: target.chapterSession }) : rpc("read", { chapterSession: target.chapterSession, chapterUrl: target.url }));
      } catch (err) {
        chapterSwitch?.fail();
        throw err;
      }
    },
    startIndex(chapter) {
      if (!currentPagePlace || currentPagePlace.key !== chapter.key) return 0;
      return utteranceIndexForPlace(currentPagePlace.pages, chapter.utterances, currentPagePlace.place());
    },
    savePosition(chapter, ordinal, progress, letter = 0) {
      publicUtterance = recording;
      if (!recording) return;
      void rpc("position", {
        ...chapterIdentity(chapter),
        paragraph: ordinal,
        offset: 0,
        progress,
        top: { kind: "text", ordinal, letter },
        userInitiated: true,
        final: true,
      }).catch(() => {});
    },
    markRead(chapter) {
      if (!recording || !publicUtterance) return;
      const lastOrdinal = chapter.utterances.at(-1)?.ordinal ?? 0;
      const identity = chapterIdentity(chapter);
      void rpc("markCurrentChapterRead", identity)
        .catch(() => {})
        .finally(() => {
          if (!recording || !publicUtterance) return;
          void rpc("position", {
            ...identity,
            paragraph: lastOrdinal,
            offset: 0,
            progress: 1,
            top: { kind: "end" },
            userInitiated: true,
            final: true,
          }).catch(() => {});
        });
    },
  });

  window.addEventListener("pagehide", () => controller.close());
  let speech = speechKey();
  window.addEventListener(PREFS_EVENT, () => {
    const next = speechKey();
    if (next === speech) return;
    speech = next;
    controller.settingsChanged();
  });

  if ("mediaSession" in navigator && "MediaMetadata" in window) {
    const media = new ReadAloudMediaSession(
      navigator.mediaSession as ConstructorParameters<typeof ReadAloudMediaSession>[0],
      silentAnchor(),
      (fields) => new MediaMetadata(fields),
      controller,
    );
    controller.subscribe(() => media.update(controller.getSnapshot()));
  }
  return controller;
}

/** The preferences that change how the current paragraph sounds. */
function speechKey(): string {
  const prefs = readDesktopPrefs();
  const { ttsEngine, cloudModel, cloudRate, cloudVoice, cloudVoices } = prefs;
  if (ttsEngine === "elevenLabs") return JSON.stringify([ttsEngine, cloudModel, cloudRate, cloudVoice, cloudVoices]);
  const { ttsRate, ttsPitch, ttsVoiceUri, ttsVoiceByLanguage } = prefs;
  return JSON.stringify([ttsRate, ttsPitch, ttsVoiceUri, ttsVoiceByLanguage]);
}

/** Null when neither audio nor Web Speech is available. */
export const readAloud: ReadAloudController | null = readAloudSupported ? createReadAloud() : null;

const noSubscription = () => () => {};
const noSnapshot = () => null;

export function useReadAloud() {
  return useSyncExternalStore(readAloud?.subscribe ?? noSubscription, readAloud?.getSnapshot ?? noSnapshot);
}

export function useSpeechVoices(cloud: boolean, enabled = true) {
  const [remote, setRemote] = useState<CloudReply>({});
  const [local, setLocal] = useState<SpeechVoice[]>([]);
  useEffect(() => {
    if (!enabled) return;
    if (cloud) {
      let version = 0;
      const refresh = () => {
        const ticket = ++version;
        setRemote({});
        void loadVoices().then(reply => { if (ticket === version) setRemote(reply); });
      };
      refresh();
      window.addEventListener(voicesEvent, refresh);
      return () => {
        version++;
        window.removeEventListener(voicesEvent, refresh);
      };
    }
    const synth = window.speechSynthesis;
    if (!synth) return;
    const load = () => setLocal(synth.getVoices());
    load();
    synth.addEventListener?.("voiceschanged", load);
    return () => synth.removeEventListener?.("voiceschanged", load);
  }, [cloud, enabled]);
  if (cloud && remote.voices?.length === 0) return { voices: [], error: "emptyAccount" };
  return cloud ? remote : { voices: local, error: window.speechSynthesis ? undefined : "unavailable" };
}

/** Speaks or stops a sample of the voice that reads novels in [lang]. */
export function toggleVoicePreview(key: string, lang: string): void {
  if (!readAloud) return;
  const options = optionsFor(lang);
  readAloud.preview(key, previewSample(options.voice?.lang ?? (lang || navigator.language)), options);
}

const chapterKey = (sourceId: string, novelUrl: string, url: string) => JSON.stringify([sourceId, novelUrl, url]);

function readAloudChapter(state: ReaderState, coverBaseUrl: string | null): ReadAloudChapter | null {
  const { book, chapter } = state;
  if (state.recoveryOpen || state.view !== "READER" || !book || !chapter) return null;
  const ordered = book.chapters ?? [];
  const index = ordered.findIndex((c) => c.url === chapter.url);
  // The engine steps over locked chapters; one that cannot load offline ends read-aloud instead.
  const target = (candidates: typeof ordered): ChapterTarget | null => {
    const found = candidates.find((c) => !c.locked);
    if (index < 0 || !found || (state.offline && !found.downloaded)) return null;
    return { chapterSession: state.chapterSession, key: chapterKey(book.sourceId, book.novelUrl, found.url), url: found.url };
  };
  return {
    key: chapterKey(book.sourceId, book.novelUrl, chapter.url),
    chapterSession: state.chapterSession,
    sourceId: book.sourceId,
    novelUrl: book.novelUrl,
    url: chapter.url,
    name: chapter.name,
    bookTitle: book.novel.title,
    author: book.novel.author,
    coverUrl: coverUrl(coverBaseUrl, book.novel.thumbnailUrl),
    lang: book.novel.lang,
    utterances: buildUtterances(state.pages),
    previous: target(ordered.slice(0, Math.max(0, index)).reverse()),
    next: target(ordered.slice(index + 1)),
  };
}

/** Keeps read-aloud in step with the engine. Call once, from the component that outlives the reader. */
export function useReadAloudSync(
  state: ReaderState | null,
  coverBaseUrl: string | null,
  onSwitchStart: () => void,
  onSwitchFail: () => void,
): void {
  useEffect(() => {
    if (state?.offline && readDesktopPrefs().ttsEngine === "elevenLabs") readAloud?.stop();
    if (state && !state.offline && readDesktopPrefs().ttsEngine === "elevenLabs") refreshVoices();
  }, [state?.offline]);

  const chapter = useMemo(() => (state ? readAloudChapter(state, coverBaseUrl) : null), [state, coverBaseUrl]);

  useEffect(() => {
    chapterSwitch = { start: onSwitchStart, fail: onSwitchFail };
    return () => {
      chapterSwitch = null;
    };
  }, [onSwitchStart, onSwitchFail]);

  useEffect(() => {
    recording = state?.historyRecording ?? false;
    if (!recording) publicUtterance = false;
    if (!state) return;
    readAloud?.observe({ chapter, switching: state.view === "BOOK" && state.busy, busy: state.busy });
  }, [state, chapter]);
}
