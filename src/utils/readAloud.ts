import type { SpeechOptions, Utterance } from "./readAloudVoices";
import { t } from "../i18n/runtime.ts";

export interface ChapterTarget {
  chapterSession?: string;
  key: string;
  url: string;
}

/** The chapter on screen, as read-aloud needs it. */
export interface ReadAloudChapter {
  chapterSession?: string;
  /** Identifies the chapter across sources and novels. */
  key: string;
  sourceId: string;
  novelUrl: string;
  url: string;
  name: string;
  bookTitle: string;
  author: string | null;
  coverUrl: string | null;
  lang: string;
  utterances: Utterance[];
  /** The neighbouring chapters that can be opened now; null at either end. */
  previous: ChapterTarget | null;
  next: ChapterTarget | null;
}

/** What the engine shows: a chapter, the gap while one loads, or something other than the reader. */
export interface ReaderObservation {
  chapter: ReadAloudChapter | null;
  /** The reader is closed only until the requested chapter loads. */
  switching: boolean;
  /** The engine runs an operation and drops navigation requests. */
  busy: boolean;
}

export type ReadAloudPhase = "idle" | "playing" | "paused" | "loading";

export interface ReadAloudSnapshot {
  open: boolean;
  phase: ReadAloudPhase;
  chapter: ReadAloudChapter | null;
  /** Position in the chapter's utterances. */
  index: number;
  /** Identifies the voice sample being spoken. */
  previewKey: string | null;
  /** The last failure; `id` tells a repeat of the same message apart. */
  error: { id: number; message: string } | null;
}

export interface SpeechEngine {
  /** Replaces whatever is being spoken. Only one of the callbacks fires, at most once. */
  speak(text: string, options: SpeechOptions, callbacks: { onEnd: () => void; onError: (message?: string) => void }): void;
  pause(): void;
  /** False when nothing is held paused, so the text must be spoken again. */
  resume(): boolean;
  cancel(): void;
}

export interface ReadAloudDeps {
  engine: SpeechEngine;
  /** Reads the saved voice, rate and pitch for novels in [lang]. */
  options: (lang: string) => SpeechOptions;
  autoAdvance: () => boolean;
  /**
   * Opens [target]. [finished] marks the current chapter read, as the reader's Next button does.
   * Resolves once the engine accepted the request, not when the chapter is loaded.
   */
  openChapter: (target: ChapterTarget, finished: boolean) => Promise<void>;
  /** Saves the reading position as an utterance starts. */
  savePosition: (chapter: ReadAloudChapter, ordinal: number, progress: number, letter?: number) => void;
  /** Marks a chapter read when it was heard to the end and no other chapter follows. */
  markRead: (chapter: ReadAloudChapter) => void;
  /** Picks the utterance index to begin at when starting from idle (e.g. from the reader's current place). */
  startIndex?: (chapter: ReadAloudChapter) => number;
}

/** A chapter change that read-aloud asked for and continues after. */
interface PendingChapter {
  target: ChapterTarget;
  /** Which way to go on if the chapter has nothing to speak. */
  direction: 1 | -1;
  /** The current chapter was heard to its end. */
  finished: boolean;
  requested: boolean;
  /** The engine was seen working on the request. */
  sawBusy: boolean;
  /** Start speaking on arrival; false when paused meanwhile. */
  play: boolean;
}

/** Later than the engine publishes that it took a request, so silence means it was dropped. */
export const REQUEST_TIMEOUT_MS = 3000;
/** Previous-track restarts the chapter once this many utterances are behind, as on Android. */
const RESTART_AFTER = 2;

/**
 * Owns read-aloud playback. It lives outside the reader view, which unmounts while the next chapter
 * loads, and follows the engine through [observe].
 */
export class ReadAloudController {
  private readonly deps: ReadAloudDeps;
  private readonly listeners = new Set<() => void>();
  private snapshot: ReadAloudSnapshot = {
    open: false,
    phase: "idle",
    chapter: null,
    index: 0,
    previewKey: null,
    error: null,
  };
  /** Bumped whenever speech is replaced or stopped, so late engine callbacks are ignored. */
  private session = 0;
  private pending: PendingChapter | null = null;
  private timer: ReturnType<typeof setTimeout> | null = null;
  private busy = false;
  /** The paused utterance must be spoken again: its settings changed or a preview replaced it. */
  private stale = false;
  /** The utterance ended although playback was paused; continue after it. */
  private endedWhilePaused = false;

  constructor(deps: ReadAloudDeps) {
    this.deps = deps;
  }

  readonly subscribe = (listener: () => void): (() => void) => {
    this.listeners.add(listener);
    return () => {
      this.listeners.delete(listener);
    };
  };

  readonly getSnapshot = (): ReadAloudSnapshot => this.snapshot;

  private set(patch: Partial<ReadAloudSnapshot>) {
    this.snapshot = { ...this.snapshot, ...patch };
    for (const listener of this.listeners) listener();
  }

  open(): void {
    if (!this.snapshot.open) this.set({ open: true });
  }

  close(): void {
    this.silence();
    this.set({ open: false, phase: "idle", index: 0, previewKey: null });
  }

  /** Ends playback and returns to the start of the chapter; the bar stays open. */
  stop(): void {
    this.silence();
    this.set({ phase: "idle", index: 0, previewKey: null });
  }

  play(): void {
    const { phase, index, chapter } = this.snapshot;
    if (this.pending) {
      this.pending.play = true;
      this.set({ phase: "loading" });
      return;
    }
    if (!chapter || phase === "playing" || chapter.utterances.length === 0) return;
    if (phase === "paused" && this.endedWhilePaused) {
      this.endedWhilePaused = false;
      this.set({ phase: "playing" });
      this.advance();
      return;
    }
    if (phase === "paused" && !this.stale && this.deps.engine.resume()) {
      this.set({ phase: "playing" });
      return;
    }
    const startAt = phase === "idle" && this.deps.startIndex ? this.deps.startIndex(chapter) : index;
    const bounded = Math.max(0, Math.min(chapter.utterances.length - 1, startAt));
    this.speakAt(bounded);
  }

  pause(): void {
    if (this.pending) {
      this.pending.play = false;
      this.set({ phase: "paused" });
      return;
    }
    if (this.snapshot.phase !== "playing") return;
    this.deps.engine.pause();
    this.set({ phase: "paused" });
  }

  toggle(): void {
    if (this.snapshot.phase === "playing" || this.snapshot.phase === "loading") this.pause();
    else this.play();
  }

  /** Speaks the next (1) or previous (-1) paragraph; does nothing past either end. */
  step(delta: 1 | -1): void {
    const { chapter, index } = this.snapshot;
    if (this.pending || !chapter?.utterances[index + delta]) return;
    this.speakAt(index + delta);
  }

  /** Continues in the next (1) or previous (-1) chapter. Skipping does not mark a chapter read. */
  skipChapter(delta: 1 | -1): void {
    const { chapter, index } = this.snapshot;
    if (this.pending || !chapter) return;
    if (delta < 0 && (index > RESTART_AFTER || !chapter.previous)) {
      if (chapter.utterances.length > 0) this.speakAt(0);
      return;
    }
    this.moveTo(chapter, delta, false);
  }

  /** Applies a changed voice, rate or pitch to the current paragraph. */
  settingsChanged(): void {
    this.stopPreview();
    if (this.snapshot.phase === "playing") this.speakAt(this.snapshot.index);
    else if (this.snapshot.phase === "paused") {
      this.stale = true;
      this.session++;
      this.deps.engine.cancel();
    }
  }

  /** Speaks a voice sample, pausing the chapter; the same [key] again stops it. */
  preview(key: string, text: string, options: SpeechOptions): void {
    if (this.snapshot.previewKey === key) {
      this.stopPreview();
      return;
    }
    this.pause();
    this.stale = true;
    this.set({ previewKey: key });
    const ended = () => this.set({ previewKey: null });
    this.speak(text, options, ended, ended);
  }

  stopPreview(): void {
    if (this.snapshot.previewKey === null) return;
    this.session += 1;
    this.deps.engine.cancel();
    this.set({ previewKey: null });
  }

  /** Follows the engine's state. Any change read-aloud did not ask for ends playback. */
  observe({ chapter, switching, busy }: ReaderObservation): void {
    this.busy = busy;
    if (!chapter) {
      if (!switching) {
        // The load failed, or the user left the reader.
        if (this.snapshot.open || this.pending) this.close();
        if (this.snapshot.chapter) this.set({ chapter: null });
        return;
      }
      if (this.pending?.requested) {
        this.pending.sawBusy = true;
        if (this.snapshot.chapter) this.set({ chapter: null, index: 0 });
      } else if (this.snapshot.chapter || this.pending) {
        this.stop();
        this.set({ chapter: null });
      }
      return;
    }
    if (chapter.key === this.snapshot.chapter?.key) {
      this.observeSameChapter(chapter);
      return;
    }
    const pending = this.pending;
    if (pending?.requested && pending.target.key === chapter.key) {
      this.arrive(chapter, pending);
      return;
    }
    if (this.snapshot.phase !== "idle" || pending) this.stop();
    this.set({ chapter, index: 0 });
  }

  private observeSameChapter(chapter: ReadAloudChapter) {
    const { utterances } = this.snapshot.chapter!;
    this.set({ chapter: { ...chapter, utterances } });
    const pending = this.pending;
    if (!pending) return;
    if (!pending.requested) this.requestPending();
    else if (this.busy) pending.sawBusy = true;
    // The engine finished without leaving the chapter, so it refused the request.
    else if (pending.sawBusy) this.abandonPending();
  }

  private arrive(chapter: ReadAloudChapter, pending: PendingChapter) {
    this.clearPending();
    this.set({ chapter, index: 0 });
    if (chapter.utterances.length > 0) {
      if (pending.play) {
        this.speakAt(0);
      } else {
        this.stale = true;
        this.set({ phase: "paused" });
      }
    } else if (pending.play && this.moveTo(chapter, pending.direction, false)) {
      // An illustrations-only chapter has nothing to hear; it is passed over and stays unread.
    } else {
      this.set({ phase: "idle" });
      if (pending.play) this.report(t("readAloud.noReadableText"));
    }
  }

  private speakAt(index: number) {
    const { chapter } = this.snapshot;
    const utterance = chapter?.utterances[index];
    if (!chapter || !utterance) return;
    this.stale = false;
    this.endedWhilePaused = false;
    this.set({ index, phase: "playing", previewKey: null });
    this.deps.savePosition(chapter, utterance.ordinal, index / chapter.utterances.length, utterance.letter);
    const ended = () => {
      if (this.snapshot.phase === "paused") this.endedWhilePaused = true;
      else this.advance();
    };
    const options = this.deps.options(chapter.lang);
    this.speak(utterance.text, { ...options, nextText: chapter.utterances[index + 1]?.text }, ended, () => this.stop());
  }

  private speak(text: string, options: SpeechOptions, onEnd: () => void, onError: () => void) {
    const session = ++this.session;
    const current = (action: () => void) => () => {
      if (session === this.session) action();
    };
    const failed = (message?: string) => {
      if (session !== this.session) return;
      onError();
      this.report(message ?? t("readAloud.systemVoiceFailed"));
    };
    try {
      this.deps.engine.speak(text, options, { onEnd: current(onEnd), onError: failed });
    } catch {
      failed();
    }
  }

  /** Moves past a finished utterance: the next one, the next chapter, or the end. */
  private advance() {
    const { chapter, index } = this.snapshot;
    if (!chapter) return;
    if (index + 1 < chapter.utterances.length) {
      this.speakAt(index + 1);
    } else if (!this.deps.autoAdvance() || !this.moveTo(chapter, 1, true)) {
      this.deps.markRead(chapter);
      this.stop();
    }
  }

  /** Continues in the chapter next to [from]; false when there is none to open. */
  private moveTo(from: ReadAloudChapter, direction: 1 | -1, finished: boolean): boolean {
    const target = direction > 0 ? from.next : from.previous;
    if (!target) return false;
    this.silence();
    this.pending = { target, direction, finished, requested: false, sawBusy: false, play: true };
    this.set({ phase: "loading", previewKey: null });
    this.requestPending();
    return true;
  }

  /** Asks for the pending chapter, or waits for [observe] to report the engine free. */
  private requestPending() {
    const pending = this.pending;
    if (!pending || pending.requested || this.busy) return;
    pending.requested = true;
    this.deps.openChapter(pending.target, pending.finished).then(
      () => {
        if (this.pending !== pending || this.snapshot.chapter === null) return;
        this.timer = setTimeout(() => {
          if (this.pending === pending && !pending.sawBusy) this.abandonPending();
        }, REQUEST_TIMEOUT_MS);
      },
      () => {
        if (this.pending === pending) this.abandonPending();
      },
    );
  }

  /** The next chapter did not open. A chapter heard to its end still counts as read. */
  private abandonPending() {
    const finished = this.pending?.finished;
    const { chapter } = this.snapshot;
    this.stop();
    if (finished && chapter) this.deps.markRead(chapter);
  }

  private clearPending() {
    this.pending = null;
    if (this.timer !== null) clearTimeout(this.timer);
    this.timer = null;
  }

  private silence() {
    this.session += 1;
    this.stale = false;
    this.endedWhilePaused = false;
    this.clearPending();
    this.deps.engine.cancel();
  }

  private report(message: string) {
    this.set({ error: { id: (this.snapshot.error?.id ?? 0) + 1, message } });
  }
}
