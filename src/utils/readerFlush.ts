type ReaderFlush = () => Promise<void> | void;

let activeFlush: ReaderFlush | null = null;
let inFlightFlush: Promise<void> | null = null;

/** Registers a callback that flushes pending reader position immediately before navigation RPCs. */
export function registerReaderFlush(fn: ReaderFlush | null) {
  activeFlush = fn;
}

/**
 * Flushes any pending reader position immediately and resolves once all in-flight position writes
 * have settled.
 *
 * Invoking `activeFlush` synchronously ensures non-awaiting shortcut callers (such as Escape)
 * still submit a newly queued position before issuing their navigation RPC, while awaiting callers
 * wait for both earlier and newly started position writes to complete.
 */
export function flushReaderBeforeNavigate(): Promise<void> {
  const started = activeFlush?.();
  const previous = inFlightFlush;
  if (!started) {
    return previous ?? Promise.resolve();
  }
  const currentWrite = Promise.resolve(started);
  const combined = (previous ? previous.catch(() => {}).then(() => currentWrite) : currentWrite).finally(() => {
    if (inFlightFlush === combined) inFlightFlush = null;
  });
  inFlightFlush = combined;
  return combined;
}
