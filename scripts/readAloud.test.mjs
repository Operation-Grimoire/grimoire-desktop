import assert from "node:assert/strict";
import { mock, test } from "node:test";
import { t as translate } from "../src/i18n/runtime.ts";
import { cloudSpeech, switchableSpeech } from "../src/utils/cloudSpeech.ts";
import { ReadAloudController, REQUEST_TIMEOUT_MS } from "../src/utils/readAloud.ts";
import { ReadAloudMediaSession, silentWav } from "../src/utils/readAloudMediaSession.ts";
import {
  buildUtterances,
  clampPitch,
  groupVoices,
  normalizeVoiceMap,
  previewSample,
  readAloudShortcut,
  selectedVoiceUri,
  speechOptions,
  voiceKey,
  voicePatch,
} from "../src/utils/readAloudVoices.ts";

const settle = () => new Promise((resolve) => setImmediate(resolve));
const OPTIONS = { rate: 1, pitch: 1, voice: null, lang: null };

const target = (n) => ({ key: `k${n}`, url: `/c/${n}` });

/** Chapter [n] of [total], with two paragraphs unless [texts] says otherwise. */
function chapter(n, total = 3, texts = [`${n}a`, `${n}b`]) {
  return {
    key: `k${n}`,
    sourceId: "7",
    novelUrl: "/n",
    url: `/c/${n}`,
    name: `Chapter ${n}`,
    bookTitle: "Book",
    author: "Author",
    coverUrl: "http://127.0.0.1/cover",
    lang: "en",
    utterances: texts.map((text, i) => ({ ordinal: i * 2, text })),
    previous: n > 1 ? target(n - 1) : null,
    next: n < total ? target(n + 1) : null,
  };
}

function setup({ autoAdvance = true, canResume = true, openChapter } = {}) {
  const log = { spoken: [], opened: [], read: [], positions: [], cancels: 0, pauses: 0, resumes: 0 };
  let last = null;
  const prefs = { autoAdvance };
  const controller = new ReadAloudController({
    engine: {
      speak(text, options, callbacks) {
        log.spoken.push(text);
        last = callbacks;
      },
      pause: () => void log.pauses++,
      resume() {
        log.resumes++;
        return canResume;
      },
      cancel: () => void log.cancels++,
    },
    options: () => OPTIONS,
    autoAdvance: () => prefs.autoAdvance,
    openChapter:
      openChapter ??
      ((to, finished) => {
        log.opened.push([to.key, finished]);
        return Promise.resolve();
      }),
    savePosition: (c, ordinal, progress) => log.positions.push([c.key, ordinal, progress]),
    markRead: (c) => log.read.push(c.key),
  });
  const show = (c, busy = false) => controller.observe({ chapter: c, switching: false, busy });
  /** The engine's states while it loads: still reading but busy, then between chapters. */
  const load = (from) => {
    show(from, true);
    controller.observe({ chapter: null, switching: true, busy: true });
  };
  return {
    controller,
    log,
    prefs,
    show,
    load,
    end: () => last.onEnd(),
    fail: () => last.onError(),
    callbacks: () => last,
    get state() {
      return controller.getSnapshot();
    },
  };
}

function playing(options, first = chapter(1)) {
  const t = setup(options);
  t.show(first);
  t.controller.open();
  t.controller.play();
  return t;
}

test("paragraphs are spoken in order and each saves its position", () => {
  const t = playing();
  assert.equal(t.state.phase, "playing");
  t.end();
  assert.deepEqual(t.log.spoken, ["1a", "1b"]);
  assert.deepEqual(t.log.positions, [["k1", 0, 0], ["k1", 2, 0.5]]);
  assert.equal(t.state.index, 1);
});

test("a finished chapter opens the next and speech starts only once it has loaded", async () => {
  const t = playing();
  t.end();
  t.end();
  assert.deepEqual(t.log.opened, [["k2", true]]);
  assert.equal(t.state.phase, "loading");
  // The engine marks the chapter read as part of readNext.
  assert.deepEqual(t.log.read, []);
  t.show(chapter(1));
  assert.equal(t.state.phase, "loading", "a state from before the request changes nothing");
  t.load(chapter(1));
  await settle();
  assert.deepEqual(t.log.spoken, ["1a", "1b"]);
  assert.ok(t.state.open, "the bar stays up between chapters");
  t.show(chapter(2), true);
  assert.deepEqual(t.log.spoken, ["1a", "1b", "2a"]);
  assert.equal(t.state.phase, "playing");
  assert.equal(t.state.index, 0);
  t.show(chapter(2));
  assert.equal(t.log.spoken.length, 3, "the engine going idle does not restart it");
});

test("a chapter that loads between two published states is still recognised", () => {
  const t = playing();
  t.end();
  t.end();
  t.show(chapter(2));
  assert.equal(t.log.spoken.at(-1), "2a");
});

test("playback ends at the last chapter and marks it read", () => {
  const t = playing({}, chapter(3));
  t.end();
  t.end();
  assert.deepEqual(t.log.opened, []);
  assert.deepEqual(t.log.read, ["k3"]);
  assert.deepEqual([t.state.phase, t.state.index, t.state.open], ["idle", 0, true]);
});

test("without auto-advance a finished chapter is marked read and playback ends", () => {
  const t = playing({ autoAdvance: false });
  t.end();
  t.end();
  assert.deepEqual(t.log.opened, []);
  assert.deepEqual(t.log.read, ["k1"]);
  assert.equal(t.state.phase, "idle");
});

test("advancing waits for a busy engine, which would drop the request", () => {
  const t = playing();
  t.show(chapter(1), true);
  t.end();
  t.end();
  assert.deepEqual(t.log.opened, []);
  assert.equal(t.state.phase, "loading");
  t.show(chapter(1), false);
  assert.deepEqual(t.log.opened, [["k2", true]]);
});

test("pausing while the next chapter loads keeps it silent until played", () => {
  const t = playing();
  t.end();
  t.end();
  t.controller.pause();
  t.load(chapter(1));
  t.show(chapter(2));
  assert.equal(t.state.phase, "paused");
  assert.ok(!t.log.spoken.includes("2a"));
  t.controller.play();
  assert.equal(t.log.spoken.at(-1), "2a");
  assert.equal(t.log.resumes, 0, "nothing was held to resume");
});

test("resuming while the next chapter loads speaks it on arrival", () => {
  const t = playing();
  t.end();
  t.end();
  t.controller.pause();
  t.controller.play();
  assert.equal(t.state.phase, "loading");
  t.load(chapter(1));
  t.show(chapter(2));
  assert.deepEqual([t.state.phase, t.log.spoken.at(-1)], ["playing", "2a"]);
});

test("stopping while the next chapter loads does not speak it", () => {
  const t = playing();
  t.end();
  t.end();
  t.controller.stop();
  t.load(chapter(1));
  t.show(chapter(2));
  assert.equal(t.state.phase, "idle");
  assert.ok(!t.log.spoken.includes("2a"));
});

test("a failed load closes read-aloud with the reader", () => {
  const t = playing();
  t.end();
  t.end();
  t.load(chapter(1));
  t.controller.observe({ chapter: null, switching: false, busy: false });
  assert.deepEqual([t.state.phase, t.state.open, t.state.chapter], ["idle", false, null]);
});

test("a request the engine refuses, rejects or drops ends playback and still marks the chapter read", async () => {
  const refused = playing();
  refused.end();
  refused.end();
  refused.show(chapter(1), true);
  refused.show(chapter(1), false);
  assert.equal(refused.state.phase, "idle");
  assert.deepEqual(refused.log.read, ["k1"]);

  const rejected = playing({ openChapter: () => Promise.reject(new Error("engine stopped")) });
  rejected.end();
  rejected.end();
  await settle();
  assert.equal(rejected.state.phase, "idle");
  assert.deepEqual(rejected.log.read, ["k1"]);

  mock.timers.enable({ apis: ["setTimeout"] });
  try {
    const dropped = playing();
    dropped.end();
    dropped.end();
    await Promise.resolve();
    mock.timers.tick(REQUEST_TIMEOUT_MS - 1);
    assert.equal(dropped.state.phase, "loading");
    mock.timers.tick(1);
    assert.equal(dropped.state.phase, "idle");
    assert.deepEqual(dropped.log.read, ["k1"]);

    const slow = playing();
    slow.end();
    slow.end();
    await Promise.resolve();
    slow.load(chapter(1));
    mock.timers.tick(REQUEST_TIMEOUT_MS * 10);
    assert.equal(slow.state.phase, "loading", "a slow load is not a dropped request");
  } finally {
    mock.timers.reset();
  }
});

test("navigating or leaving the reader stops speech", () => {
  const away = playing();
  away.load(chapter(1));
  assert.equal(away.state.phase, "idle");
  away.show(chapter(2));
  assert.equal(away.state.phase, "idle");
  assert.ok(away.state.open, "the bar stays for another chapter");
  assert.deepEqual(away.log.spoken, ["1a"]);

  const jumped = playing();
  jumped.show(chapter(3));
  assert.deepEqual([jumped.state.phase, jumped.state.chapter.key], ["idle", "k3"]);

  const closed = playing();
  const late = closed.callbacks();
  closed.controller.observe({ chapter: null, switching: false, busy: false });
  assert.equal(closed.state.open, false);
  late.onEnd();
  assert.deepEqual(closed.log.spoken, ["1a"], "a late end event is ignored");

  const other = playing();
  other.end();
  other.end();
  other.show(chapter(3));
  assert.equal(other.state.phase, "idle", "a chapter other than the requested one is the user's");
});

test("a chapter without text is skipped, unread, or reported when it is the last", () => {
  const t = playing();
  t.end();
  t.end();
  t.show(chapter(2, 3, []), true);
  assert.equal(t.log.opened.length, 1, "waits for the engine");
  t.show(chapter(2, 3, []));
  assert.deepEqual(t.log.opened, [["k2", true], ["k3", false]]);
  t.show(chapter(3, 3, []));
  assert.equal(t.state.phase, "idle");
  assert.equal(t.state.error.message, "This chapter has no readable text");
  assert.deepEqual(t.log.read, []);
});

test("skipping back passes over a chapter without text, with auto-advance off too", () => {
  const t = playing({ autoAdvance: false }, chapter(3));
  t.controller.skipChapter(-1);
  t.load(chapter(3));
  t.show(chapter(2, 3, []));
  assert.deepEqual(t.log.opened, [["k2", false], ["k1", false]]);
  t.load(chapter(2, 3, []));
  t.show(chapter(1));
  assert.equal(t.log.spoken.at(-1), "1a");
});

test("a refused skip leaves the chapter unread", () => {
  const t = playing();
  t.controller.skipChapter(1);
  t.show(chapter(1), true);
  t.show(chapter(1), false);
  assert.deepEqual([t.state.phase, t.log.read], ["idle", []]);
});

test("a chapter without text that loads while paused is neither passed over nor reported", () => {
  const t = playing();
  t.end();
  t.end();
  t.controller.pause();
  t.load(chapter(1));
  t.show(chapter(2, 3, []));
  assert.deepEqual([t.state.phase, t.state.error, t.log.opened], ["idle", null, [["k2", true]]]);
});

test("pause resumes mid-paragraph, or repeats it when nothing is held", () => {
  const t = playing();
  t.controller.toggle();
  assert.deepEqual([t.state.phase, t.log.pauses], ["paused", 1]);
  t.controller.toggle();
  assert.deepEqual([t.state.phase, t.log.spoken], ["playing", ["1a"]]);

  const lost = playing({ canResume: false });
  lost.controller.pause();
  lost.controller.play();
  assert.deepEqual(lost.log.spoken, ["1a", "1a"]);
});

test("a paragraph that ends while paused continues with the next one on resume", () => {
  const t = playing();
  t.controller.pause();
  t.end();
  assert.deepEqual(t.log.spoken, ["1a"]);
  t.controller.play();
  assert.deepEqual(t.log.spoken, ["1a", "1b"]);
});

test("changed settings restart the paragraph now, or on resume", () => {
  const t = playing();
  t.controller.settingsChanged();
  assert.deepEqual(t.log.spoken, ["1a", "1a"]);
  t.controller.pause();
  t.controller.settingsChanged();
  assert.equal(t.log.spoken.length, 2);
  t.controller.play();
  assert.deepEqual([t.log.spoken.length, t.log.resumes], [3, 0]);
  t.controller.stop();
  t.controller.settingsChanged();
  assert.equal(t.log.spoken.length, 3);
});

test("settings changes cancel paused speech and ignore its late completion or failure", () => {
  const t = playing();
  t.controller.pause();
  const cancels = t.log.cancels;
  t.controller.settingsChanged();
  assert.equal(t.log.cancels, cancels + 1);
  t.end();
  t.fail();
  assert.equal(t.state.error, null);
  assert.equal(t.state.phase, "paused");
  t.controller.play();
  assert.deepEqual(t.log.spoken, ["1a", "1a"]);
  assert.equal(t.state.index, 0);
});

test("changing settings stops an active voice preview and ignores its late error", () => {
  const t = setup();
  t.controller.preview("a", "sample", OPTIONS);
  assert.equal(t.state.previewKey, "a");
  t.controller.settingsChanged();
  assert.equal(t.state.previewKey, null);
  assert.equal(t.log.cancels, 1);
  t.fail();
  assert.equal(t.state.error, null);
});

test("a preview pauses the chapter, never advances it, and toggles off", () => {
  const t = playing();
  t.controller.preview("a", "sample", OPTIONS);
  assert.deepEqual([t.state.phase, t.state.previewKey], ["paused", "a"]);
  t.end();
  assert.deepEqual([t.state.phase, t.state.previewKey, t.state.index], ["paused", null, 0]);
  t.controller.play();
  assert.deepEqual(t.log.spoken, ["1a", "sample", "1a"]);

  t.controller.preview("a", "sample", OPTIONS);
  t.controller.preview("a", "sample", OPTIONS);
  assert.equal(t.state.previewKey, null);

  // Settings plays samples with no chapter open; state updates there must not cut them off.
  const settings = setup();
  settings.controller.preview("a", "sample", OPTIONS);
  settings.controller.observe({ chapter: null, switching: false, busy: false });
  assert.equal(settings.state.previewKey, "a");
  settings.fail();
  assert.equal(settings.state.previewKey, null);
  assert.ok(settings.state.error);
});

test("a speech error stops playback and is reported", () => {
  const t = playing();
  t.fail();
  assert.deepEqual([t.state.phase, t.state.error.id], ["idle", 1]);
  t.controller.play();
  t.fail();
  assert.equal(t.state.error.id, 2);
});

test("chapter skips keep playing and leave the skipped chapter unread", () => {
  const next = playing({ autoAdvance: false });
  next.controller.skipChapter(1);
  assert.deepEqual(next.log.opened, [["k2", false]]);
  next.load(chapter(1));
  next.show(chapter(2));
  assert.equal(next.log.spoken.at(-1), "2a");

  const early = playing({}, chapter(2));
  early.controller.skipChapter(-1);
  assert.deepEqual(early.log.opened, [["k1", false]]);

  const late = playing({}, chapter(2, 3, ["a", "b", "c", "d"]));
  for (let i = 0; i < 3; i++) late.controller.step(1);
  late.controller.skipChapter(-1);
  assert.deepEqual([late.log.opened, late.state.index], [[], 0], "well into a chapter, previous restarts it");

  const third = playing({}, chapter(2, 3, ["a", "b", "c", "d"]));
  third.controller.step(1);
  third.controller.step(1);
  third.controller.skipChapter(-1);
  assert.deepEqual(third.log.opened, [["k1", false]], "the third paragraph still goes back");

  const first = playing();
  first.controller.step(1);
  first.controller.skipChapter(-1);
  assert.deepEqual([first.log.opened, first.state.index, first.log.spoken.at(-1)], [[], 0, "1a"]);

  const last = playing({}, chapter(3));
  last.controller.skipChapter(1);
  assert.deepEqual([last.log.opened, last.state.phase], [[], "playing"]);
});

test("paragraph steps stop at both ends", () => {
  const t = playing();
  t.controller.step(-1);
  t.controller.step(1);
  t.controller.step(1);
  assert.deepEqual(t.log.spoken, ["1a", "1b"]);
});

test("state updates for the open chapter refresh its neighbours without restarting speech", () => {
  const t = playing({}, chapter(1, 1));
  t.show(chapter(1, 2));
  assert.deepEqual(t.log.spoken, ["1a"]);
  t.end();
  t.end();
  assert.deepEqual(t.log.opened, [["k2", true]]);
});

test("pitch snaps to Android's range and step", () => {
  assert.deepEqual([0.2, 0.5, 1.049, 1.1, 2, 9].map(clampPitch), [0.5, 0.5, 1.05, 1.1, 2, 2]);
  assert.deepEqual([undefined, "1.5", NaN, Infinity].map(clampPitch), [1, 1, 1, 1]);
  let pitch = 0.5;
  for (let i = 0; i < 30; i++) pitch = clampPitch(pitch + 0.05);
  assert.equal(pitch, 2);
});

const VOICES = [
  { voiceURI: "en1", name: "Zoe", lang: "en-US", default: true },
  { voiceURI: "en2", name: "Amy", lang: "en_GB", default: false },
  { voiceURI: "ja1", name: "Kyoko", lang: "ja-JP", default: false },
];
const PREFS = { ttsRate: 1.25, ttsPitch: 1.1, ttsVoiceUri: "", ttsVoiceByLanguage: {} };

test("voices are keyed by base language", () => {
  assert.deepEqual(["pt-BR", "pt_BR", "EN", "all", "multi", "", null].map(voiceKey), ["pt", "pt", "en", "", "", "", ""]);
  assert.deepEqual(normalizeVoiceMap({ "pt-BR": "x", en: "", fr: 3, all: "y" }), { pt: "x", en: "" });
  assert.deepEqual(normalizeVoiceMap(["x"]), {});
});

test("a novel uses its language's voice, then a fallback that speaks it, then the system voice", () => {
  const picked = { ...PREFS, ttsVoiceUri: "en1", ttsVoiceByLanguage: { en: "en2", ja: "gone" } };
  assert.equal(selectedVoiceUri(VOICES, "en-US", picked), "en2");
  assert.equal(selectedVoiceUri(VOICES, "ja", picked), "", "an uninstalled pick, and the fallback is English");
  assert.equal(selectedVoiceUri(VOICES, "", picked), "en1");
  assert.equal(selectedVoiceUri(VOICES, "en", { ...picked, ttsVoiceByLanguage: {} }), "en1");
  assert.equal(selectedVoiceUri(VOICES, "en", { ...picked, ttsVoiceByLanguage: { en: "" } }), "", "system voice was chosen");
  assert.equal(selectedVoiceUri(VOICES, "constructor", picked), "en1");
});

test("picking a voice stores it under the language, or as the fallback", () => {
  assert.deepEqual(voicePatch("ja-JP", "ja1", { ...PREFS, ttsVoiceByLanguage: { en: "en2" } }), {
    ttsVoiceByLanguage: { en: "en2", ja: "ja1" },
  });
  assert.deepEqual(voicePatch("all", "en1", PREFS), { ttsVoiceUri: "en1" });
});

test("speech options name a language only when the default voice does not speak it", () => {
  assert.deepEqual(speechOptions(VOICES, "en", PREFS), { rate: 1.25, pitch: 1.1, voice: null, lang: null });
  assert.equal(speechOptions(VOICES, "ja", PREFS).lang, "ja-JP");
  assert.equal(speechOptions(VOICES, "fr", PREFS).lang, null);
  const chosen = speechOptions(VOICES, "en", { ...PREFS, ttsVoiceByLanguage: { en: "en2" } });
  assert.deepEqual([chosen.voice, chosen.lang], [VOICES[1], "en_GB"]);
});

test("voice lists put the novel's language first, and samples match the voice", () => {
  const { matching, other } = groupVoices(VOICES, "en");
  assert.deepEqual([matching.map((v) => v.name), other.map((v) => v.name)], [["Amy", "Zoe"], ["Kyoko"]]);
  assert.equal(groupVoices(VOICES, "").other.length, 3);
  assert.match(previewSample("es-MX"), /voz/);
  assert.match(previewSample(null), /preview/);
});

test("utterances follow text pages and long paragraphs split between sentences", () => {
  const pages = [
    { ordinal: 0, kind: "text", text: " One. ", html: null },
    { ordinal: 1, kind: "image", url: "x" },
    { ordinal: 2, kind: "text", text: "  ", html: null },
    { ordinal: 3, kind: "text", text: "First one. Second one! Third", html: null },
    { ordinal: 4, kind: "text", text: "aaaa bbbb cccc dddd eeee", html: null },
    { ordinal: 5, kind: "text", text: "😀".repeat(12), html: null },
  ];
  const out = buildUtterances(pages, 23);
  assert.deepEqual(out.map((u) => [u.ordinal, u.text]), [
    [0, "One."],
    [3, "First one. Second one!"],
    [3, "Third"],
    [4, "aaaa bbbb cccc dddd"],
    [4, "eeee"],
    [5, "😀".repeat(11)],
    [5, "😀"],
  ]);
  const long = "Word, word and word. ".repeat(2000).trim();
  const slices = buildUtterances([{ ordinal: 0, kind: "text", text: long, html: null }]);
  assert.ok(slices.every((u) => u.text.length <= 3500));
  assert.equal(slices.map((u) => u.text).join(" "), long);
});

test("read-aloud keys work only with the bar open and avoid the reader's keys", () => {
  assert.equal(readAloudShortcut("p", false), null);
  assert.deepEqual(["p", "P", ",", "."].map((k) => readAloudShortcut(k, true)), [
    "toggle",
    "toggle",
    "previousParagraph",
    "nextParagraph",
  ]);
  for (const key of ["t", "c", "r", "m", "j", "k", "f", "/", "?", " ", "Escape", "ArrowLeft", "ArrowRight", "F11"]) {
    assert.equal(readAloudShortcut(key, true), null, key);
  }
});

function media() {
  const calls = [];
  const handlers = {};
  const session = {
    metadata: null,
    playbackState: "none",
    setActionHandler(action, handler) {
      if (action === "stop") throw new TypeError("unsupported");
      handlers[action] = handler;
    },
    setPositionState: ({ duration }) => calls.push(`duration ${duration}`),
  };
  const anchor = { play: () => calls.push("play"), pause: () => calls.push("pause"), stop: () => calls.push("stop") };
  return { calls, handlers, session, anchor };
}

test("media controls mirror playback and send commands back", () => {
  const t = setup();
  const { calls, handlers, session, anchor } = media();
  let metadata = 0;
  const bound = new ReadAloudMediaSession(session, anchor, (fields) => (metadata++, fields), t.controller);
  t.controller.subscribe(() => bound.update(t.controller.getSnapshot()));

  t.show(chapter(2));
  t.controller.open();
  assert.deepEqual([session.playbackState, calls], ["none", []], "nothing is claimed before playback");

  t.controller.play();
  assert.equal(session.playbackState, "playing");
  assert.deepEqual(session.metadata, {
    title: "Chapter 2",
    artist: "Book",
    album: "Author",
    artwork: [{ src: "http://127.0.0.1/cover" }],
  });
  t.end();
  assert.equal(metadata, 1, "paragraphs do not rebuild the metadata");
  handlers.pause();
  assert.deepEqual([t.state.phase, session.playbackState], ["paused", "paused"]);
  handlers.play();
  assert.deepEqual([t.state.phase, session.playbackState], ["playing", "playing"]);

  handlers.nexttrack();
  assert.deepEqual(t.log.opened, [["k3", false]]);
  t.load(chapter(2));
  assert.deepEqual([session.playbackState, session.metadata.title], ["playing", "Chapter 2"]);
  t.show(chapter(3));
  assert.equal(session.metadata.title, "Chapter 3");
  assert.equal(handlers.nexttrack, null, "no next chapter");

  t.controller.stop();
  assert.deepEqual([session.playbackState, session.metadata], ["none", null]);
  assert.ok(Object.values(handlers).every((h) => h === null));
  assert.deepEqual(calls, ["play", "duration Infinity", "pause", "play", "duration Infinity", "stop"]);
});

test("the silent clip is a valid WAV, long enough for media controls", () => {
  const wav = silentWav();
  const view = new DataView(wav.buffer);
  const text = (from, to) => String.fromCharCode(...wav.slice(from, to));
  assert.deepEqual([text(0, 4), text(8, 16), text(36, 40)], ["RIFF", "WAVEfmt ", "data"]);
  assert.equal(view.getUint32(4, true), wav.length - 8);
  assert.equal(view.getUint32(40, true), wav.length - 44);
  assert.ok(view.getUint32(40, true) / view.getUint32(28, true) > 5);
  assert.ok(wav.slice(44).every((b) => b === 128));
});

const CLOUD = {
  ...PREFS, ttsVoiceByLanguage: { en: "en2" }, ttsEngine: "elevenLabs", cloudModel: "eleven_multilingual_v2",
  cloudRate: 0.85, cloudVoice: "fallback", cloudVoices: { en: "alice", zh: "removed" },
};
const remote = ["alice", "fallback", "hana"].map((voiceURI, i) => ({ voiceURI, default: i === 0 }));

test("language overrides survive switching providers and missing cloud voices use the account fallback", () => {
  const prefs = { ...CLOUD, ...voicePatch("ja_JP", "hana", CLOUD) };
  assert.equal(selectedVoiceUri(remote, "ja", prefs), "hana");
  assert.equal(selectedVoiceUri(remote, "en-US", prefs), "alice");
  assert.equal(selectedVoiceUri(remote, "zh-Hant", prefs), "fallback");
  assert.equal(selectedVoiceUri(remote, "und", prefs), "fallback");
  assert.equal(selectedVoiceUri(remote, "en", { ...prefs, ...voicePatch("en", "", prefs) }), "fallback");
  const options = speechOptions([], "ja-JP", prefs);
  assert.equal(options.rate, 0.85);
  assert.equal(options.pitch, 1);
  assert.equal(options.cloud.preferred, "hana");
  const local = speechOptions(VOICES, "en", { ...prefs, ttsEngine: "system" });
  assert.equal(local.voice.voiceURI, "en2");
  assert.equal(local.pitch, PREFS.ttsPitch);
  assert.equal(local.cloud, undefined);
});

test("switching engines cancels the old owner and routes media controls to the new one", () => {
  const calls = [];
  const fake = name => ({
    speak: () => calls.push(name), pause: () => calls.push(name + " paused"),
    resume: () => { calls.push(name + " resumed"); return true; },
    cancel: () => calls.push(name + " cancelled"),
  });
  const engine = switchableSpeech(fake("local"), fake("cloud"));
  engine.speak("a", OPTIONS, {});
  engine.speak("b", speechOptions([], "en", CLOUD), {});
  engine.pause();
  assert.ok(engine.resume());
  engine.speak("c", OPTIONS, {});
  assert.deepEqual(calls, ["local", "local cancelled", "cloud", "cloud paused", "cloud resumed", "cloud cancelled", "local"]);
});

test("pause during synthesis holds audio, prefetch is reused once, and stop discards a late clip", async (ctx) => {
  const audios = [];
  const original = globalThis.Audio;
  ctx.after(() => { globalThis.Audio = original; });
  globalThis.Audio = class {
    constructor() { audios.push(this); }
    async play() { this.played = true; this.onplaying?.(); }
    pause() { this.paused = true; }
    load() {}
    removeAttribute() { this.src = ""; }
  };
  const requests = [];
  const engine = cloudSpeech(async () => ({ voices: remote }), (method, params) =>
    new Promise(resolve => requests.push({ method, params, resolve })));
  const ended = mock.fn();
  const failed = mock.fn();
  const callbacks = { onEnd: ended, onError: failed };
  const options = speechOptions([], "zh", CLOUD);
  engine.speak("a", { ...options, nextText: "b" }, callbacks);
  engine.pause();
  await settle();
  assert.equal(requests[0].params.voice, "fallback");
  requests[0].resolve({ audio: "SUQz" });
  await settle();
  assert.ok(!audios[0].played);
  assert.equal(requests.length, 1);
  assert.ok(engine.resume());
  assert.equal(requests[1].params.text, "b");
  audios[0].onended();
  assert.equal(ended.mock.callCount(), 1);
  assert.equal(audios[0].src, "");
  engine.speak("b", options, callbacks);
  await settle();
  assert.equal(requests.length, 2);
  engine.cancel();
  assert.equal(requests[2].method, "elevenLabsCancel");
  requests[1].resolve({ audio: "SUQz" });
  await settle();
  assert.ok(!audios[1].played);
  assert.equal(failed.mock.callCount(), 0);
  assert.equal(engine.resume(), false);
});

test("empty accounts need a new voice, while nonempty accounts can select a non-default voice", async (ctx) => {
  const original = globalThis.Audio;
  ctx.after(() => { globalThis.Audio = original; });
  globalThis.Audio = class { pause() {} removeAttribute() {} load() {} };
  const messages = [];
  for (const voices of [[], [{ voiceURI: "other", default: false }]]) {
    const engine = cloudSpeech(async () => ({ voices }), async method => {
      assert.equal(method, "elevenLabsCancel");
      return {};
    });
    engine.speak("hello", speechOptions([], "ja", CLOUD), { onEnd: assert.fail, onError: m => messages.push(m) });
    await settle();
  }
  assert.match(messages[0], /Add a voice to your ElevenLabs account/);
  assert.match(messages[1], /pick one in/);
});

function mockCloudAudio(ctx) {
  const original = globalThis.Audio;
  const clips = [];
  ctx.after(() => { globalThis.Audio = original; });
  globalThis.Audio = class {
    constructor() { clips.push(this); }
    play() {
      this.paused = true;
      return new Promise((_, reject) => { this.reject = reject; });
    }
    pause() { this.paused = true; }
    removeAttribute() { this.src = ""; }
    load() {}
    dispatchEvent(event) { this["on" + event.type]?.(); }
  };
  return clips;
}

test("catalog, synthesis and transport failures cancel once before reporting localized errors", async ctx => {
  const clips = mockCloudAudio(ctx);
  for (const [stage, error, message] of [
    ["catalog", "auth", "readAloud.auth"],
    ["catalog", "missing", "readAloud.missing"],
    ["catalog", "storage", "readAloud.storage"],
    ["catalog", "offline", "chapterList.offline"],
    ["synthesis", "limit", "readAloud.limit"],
    ["synthesis", "plan", "readAloud.plan"],
    ["synthesis", "unknown", "readAloud.request"],
    ["transport", null, "readAloud.request"],
  ]) {
    const events = [];
    const engine = cloudSpeech(
      async () => stage === "catalog" ? { error } : { voices: remote },
      async method => {
        events.push(method);
        if (method === "elevenLabsSynthesize" && stage === "transport") throw new Error("private detail");
        return { error };
      },
    );
    engine.speak("hello", speechOptions([], "en", CLOUD), {
      onEnd: () => events.push("ended"), onError: message => events.push(message),
    });
    await settle();
    assert.deepEqual(events, [
      ...(stage === "catalog" ? [] : ["elevenLabsSynthesize"]),
      "elevenLabsCancel", translate(message),
    ]);
    assert.equal(clips.at(-1).onerror, null);
    assert.equal(engine.resume(), false);
  }
});

test("play rejection reports an active playback failure but ignores pause, replacement and resumed audio", async ctx => {
  const clips = mockCloudAudio(ctx);
  for (const action of ["active", "pause", "replace", "playing"]) {
    const events = [];
    const engine = cloudSpeech(async () => ({ voices: remote }), async method => {
      events.push(method);
      return { audio: "SUQz" };
    });
    const speak = () => engine.speak("hello", speechOptions([], "en", CLOUD), {
      onEnd: () => events.push("ended"), onError: message => events.push(message),
    });
    speak();
    await settle();
    const audio = clips.at(-1);
    if (action === "pause") engine.pause();
    if (action === "replace") speak();
    if (action === "playing") audio.paused = false;
    audio.reject(new Error("interrupted"));
    await settle();
    if (action === "active") {
      assert.deepEqual(events, ["elevenLabsSynthesize", "elevenLabsCancel", translate("readAloud.playError")]);
      assert.equal(engine.resume(), false);
    } else {
      assert.deepEqual(events, Array(action === "replace" ? 2 : 1).fill("elevenLabsSynthesize"));
    }
    engine.cancel();
    assert.equal(audio.src, "");
  }
});
