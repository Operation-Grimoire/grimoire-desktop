/**
 * Tells the engine when the reader has stood still a while, so that the reading saved meanwhile goes to
 * other devices soon instead of up to a minute later. The engine still decides when sync runs, and never
 * sooner than its own gap after the last sync.
 *
 * Saving the position itself is not done here: the reader keeps saving it a moment after each scroll.
 */

/** How long the reader stands still before reading counts as paused. */
export const READING_IDLE_MS = 6_000;

export interface ReadingIdleSyncOptions {
  /** Asks the engine to send what was read. */
  send: () => void;
  idleMs?: number;
  setTimer?: (run: () => void, ms: number) => unknown;
  clearTimer?: (timer: unknown) => void;
}

export interface ReadingIdleSync {
  /**
   * The position was saved. [where] names it (chapter and place): the same place as the last one sent
   * sends nothing. In incognito ([recording] false) nothing is sent, and what waits is dropped.
   */
  saved(where: string, recording: boolean): void;
  /** The reader moved: what waits waits for the reader to stand still again. */
  touch(): void;
  /** The chapter closes or changes: what waits is sent now instead of after the pause. */
  flush(): void;
}

export function createReadingIdleSync({
  send,
  idleMs = READING_IDLE_MS,
  setTimer = (run, ms) => setTimeout(run, ms),
  clearTimer = (timer) => clearTimeout(timer as ReturnType<typeof setTimeout>),
}: ReadingIdleSyncOptions): ReadingIdleSync {
  let timer: unknown = null;
  /** The place saved since the last send, or null when nothing new waits. */
  let waiting: string | null = null;
  let sent: string | null = null;

  const stop = () => {
    if (timer != null) clearTimer(timer);
    timer = null;
  };

  const fire = () => {
    stop();
    const where = waiting;
    waiting = null;
    if (where == null || where === sent) return;
    sent = where;
    send();
  };

  return {
    saved(where, recording) {
      stop();
      if (!recording) {
        waiting = null;
        return;
      }
      if (where === sent) {
        // Back where the last send left it: nothing new to send.
        waiting = null;
        return;
      }
      waiting = where;
      timer = setTimer(fire, idleMs);
    },
    touch() {
      if (timer == null) return;
      stop();
      timer = setTimer(fire, idleMs);
    },
    flush: fire,
  };
}
