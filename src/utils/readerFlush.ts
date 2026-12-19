type ReaderFlush = () => Promise<void> | void;

let activeFlush: ReaderFlush | null = null;
let inFlightFlush: Promise<void> | null = null;

/** Registers a callback that flushes pending reader position immediately before navigation RPCs. */
export function registerReaderFlush(fn: ReaderFlush | null) {
  activeFlush = fn;
}

/**
 * Resolves once the engine has the latest reader position.
 * Concurrent callers await the same in-flight position write so a second navigation action cannot
 * race ahead of an already-started flush.
 */
export function flushReaderBeforeNavigate(): Promise<void> {
  if (inFlightFlush) return inFlightFlush;
  const started = activeFlush?.();
  if (!started) return Promise.resolve();
  const pending = Promise.resolve(started).finally(() => {
    if (inFlightFlush === pending) inFlightFlush = null;
  });
  inFlightFlush = pending;
  return pending;
}
