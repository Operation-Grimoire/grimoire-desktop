import type { ReadAloudSnapshot } from "./readAloud";

export interface MediaMetadataFields {
  title: string;
  artist: string;
  album: string;
  artwork: { src: string }[];
}

/** The parts of navigator.mediaSession in use. */
export interface MediaSessionTarget {
  metadata: unknown;
  playbackState: "none" | "paused" | "playing";
  setActionHandler: (action: MediaSessionAction, handler: (() => void) | null) => void;
  setPositionState?: (state?: { duration: number }) => void;
}

/**
 * A silent media element. Speech synthesis is not media playback to a web view, and the system only
 * shows media controls, and sends media keys, for a page that plays media.
 */
export interface MediaAnchor {
  play: () => void;
  pause: () => void;
  stop: () => void;
}

export interface MediaCommands {
  play: () => void;
  pause: () => void;
  stop: () => void;
  skipChapter: (delta: 1 | -1) => void;
}

const ACTIONS: MediaSessionAction[] = ["play", "pause", "stop", "previoustrack", "nexttrack"];

/** Mirrors read-aloud into the system's media controls, and their commands back. */
export class ReadAloudMediaSession {
  private readonly session: MediaSessionTarget;
  private readonly anchor: MediaAnchor;
  private readonly createMetadata: (fields: MediaMetadataFields) => unknown;
  private readonly commands: MediaCommands;
  private shown: string | null = null;
  private handled = new Set<MediaSessionAction>();

  constructor(
    session: MediaSessionTarget,
    anchor: MediaAnchor,
    createMetadata: (fields: MediaMetadataFields) => unknown,
    commands: MediaCommands,
  ) {
    this.session = session;
    this.anchor = anchor;
    this.createMetadata = createMetadata;
    this.commands = commands;
  }

  update({ phase, chapter }: ReadAloudSnapshot): void {
    if (phase === "idle") {
      if (this.session.playbackState === "none") return;
      this.anchor.stop();
      this.session.playbackState = "none";
      this.session.metadata = null;
      this.shown = null;
      this.handle(new Set());
      return;
    }
    const playing = phase !== "paused";
    if ((this.session.playbackState === "playing") !== playing || this.session.playbackState === "none") {
      if (playing) this.anchor.play();
      else this.anchor.pause();
      this.session.playbackState = playing ? "playing" : "paused";
    }
    // The last chapter stays on show while the next one loads.
    if (!chapter) return;
    this.showMetadata({
      title: chapter.name,
      artist: chapter.bookTitle,
      album: chapter.author ?? chapter.bookTitle,
      artwork: chapter.coverUrl ? [{ src: chapter.coverUrl }] : [],
    });
    this.handle(new Set(ACTIONS.filter((action) => action !== "nexttrack" || chapter.next)));
  }

  private showMetadata(fields: MediaMetadataFields) {
    const key = JSON.stringify(fields);
    if (key === this.shown) return;
    this.shown = key;
    this.session.metadata = this.createMetadata(fields);
    try {
      // Otherwise the controls show the silent clip's length; speech has no known duration.
      this.session.setPositionState?.({ duration: Infinity });
    } catch {
      // Not supported here.
    }
  }

  private handle(actions: Set<MediaSessionAction>) {
    for (const action of ACTIONS) {
      if (actions.has(action) === this.handled.has(action)) continue;
      try {
        this.session.setActionHandler(action, actions.has(action) ? () => this.run(action) : null);
      } catch {
        // The web view does not know this action.
      }
    }
    this.handled = actions;
  }

  private run(action: MediaSessionAction) {
    if (action === "play") this.commands.play();
    else if (action === "pause") this.commands.pause();
    else if (action === "stop") this.commands.stop();
    else if (action === "nexttrack") this.commands.skipChapter(1);
    else if (action === "previoustrack") this.commands.skipChapter(-1);
  }
}

/** A mono 8-bit WAV of silence. Chromium ignores media shorter than five seconds for media controls. */
export function silentWav(seconds = 10, sampleRate = 8000): Uint8Array<ArrayBuffer> {
  const samples = seconds * sampleRate;
  const bytes = new Uint8Array(44 + samples).fill(128, 44);
  const view = new DataView(bytes.buffer);
  const tag = (offset: number, text: string) => {
    for (let i = 0; i < text.length; i++) view.setUint8(offset + i, text.charCodeAt(i));
  };
  tag(0, "RIFF");
  view.setUint32(4, 36 + samples, true);
  tag(8, "WAVEfmt ");
  view.setUint32(16, 16, true);
  view.setUint16(20, 1, true);
  view.setUint16(22, 1, true);
  view.setUint32(24, sampleRate, true);
  view.setUint32(28, sampleRate, true);
  view.setUint16(32, 1, true);
  view.setUint16(34, 8, true);
  tag(36, "data");
  view.setUint32(40, samples, true);
  return bytes;
}
