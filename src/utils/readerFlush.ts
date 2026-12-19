type ReaderFlush = () => Promise<void> | void;

let activeFlush: ReaderFlush | null = null;
let inFlightFlush: Promise<void> | null = null;

/** Registers a callback that flushes pending reader position immediately before navigation RPCs. */
export function registerReaderFlush(fn: ReaderFlush | null) {
  activeFlush = fn;
}

/**
 * Resolves once the engine has the latest reader position.
 * Concurrent callers await the same in-flight write, and after it settles any newer position
 * queued during that write is drained before navigation proceeds.
 */
export async function flushReaderBeforeNavigate(): Promise<void> {
  while (inFlightFlush) {
    await inFlightFlush;
  }
  for (;;) {
    const started = activeFlush?.();
    if (!started) return;
    const pending = Promise.resolve(started).finally(() => {
      if (inFlightFlush === pending) inFlightFlush = null;
    });
    inFlightFlush = pending;
    await pending;
  }
}
