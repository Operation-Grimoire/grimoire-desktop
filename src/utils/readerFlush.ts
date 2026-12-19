type ReaderFlush = () => Promise<void> | void;

let activeFlush: ReaderFlush | null = null;
let inFlightFlush: Promise<void> | null = null;

/** Registers a callback that flushes pending reader position immediately before navigation RPCs. */
export function registerReaderFlush(fn: ReaderFlush | null) {
  activeFlush = fn;
}

/**
 * Flushes any pending reader position immediately and resolves once all in-flight and newly queued
 * position writes have settled.
 *
 * Calling `activeFlush` synchronously ensures non-awaiting shortcut callers (such as Escape)
 * immediately submit a pending position before issuing their navigation RPC, while awaiting callers
 * wait for earlier writes and drain any newer position queued while those writes were in flight.
 */
export function flushReaderBeforeNavigate(): Promise<void> {
  const started = activeFlush?.();
  const previous = inFlightFlush;
  if (!started && !previous) {
    return Promise.resolve();
  }

  const startWrite = (initial?: Promise<void> | void): Promise<void> => {
    const first = initial ? Promise.resolve(initial) : Promise.resolve();
    const waitPrior = previous ? previous.catch(() => {}).then(() => first) : first;
    return waitPrior.then(async () => {
      for (;;) {
        const trailing = activeFlush?.();
        if (!trailing) return;
        await Promise.resolve(trailing);
      }
    });
  };

  const combined = startWrite(started).finally(() => {
    if (inFlightFlush === combined) inFlightFlush = null;
  });
  inFlightFlush = combined;
  return combined;
}
