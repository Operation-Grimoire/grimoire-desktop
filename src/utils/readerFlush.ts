type ReaderFlush = () => Promise<void> | void;

let activeFlush: ReaderFlush | null = null;
const activeWrites = new Set<Promise<PromiseSettledResult<void>>>();

/** Registers a callback that flushes pending reader position immediately before navigation RPCs. */
export function registerReaderFlush(fn: ReaderFlush | null) {
  activeFlush = fn;
}

function enqueuePendingWrite(): Promise<PromiseSettledResult<void>> | null {
  const started = activeFlush?.();
  if (!started) return null;
  const settled: Promise<PromiseSettledResult<void>> = Promise.resolve(started).then(
    (value) => ({ status: "fulfilled", value }),
    (reason) => ({ status: "rejected", reason }),
  );
  const tracked = settled.finally(() => {
    activeWrites.delete(tracked);
  });
  activeWrites.add(tracked);
  return tracked;
}

/**
 * Flushes any pending reader position immediately and resolves once all in-flight and newly queued
 * position writes have settled.
 *
 * Calling `activeFlush` synchronously ensures non-awaiting shortcut callers (such as Escape)
 * immediately submit a pending position before issuing their navigation RPC, while all awaiting
 * callers drain the shared set of active writes (including writes started by concurrent callers
 * or trailing scrolls) before proceeding with navigation.
 */
export function flushReaderBeforeNavigate(): Promise<void> {
  const ownWrite = enqueuePendingWrite();
  if (!ownWrite && activeWrites.size === 0) {
    return Promise.resolve();
  }

  return (async () => {
    let firstError: unknown;
    let hasError = false;
    const record = (result: PromiseSettledResult<void>) => {
      if (!hasError && result.status === "rejected") {
        firstError = result.reason;
        hasError = true;
      }
    };
    if (ownWrite) {
      record(await ownWrite);
    }
    for (;;) {
      if (activeWrites.size > 0) {
        const results = await Promise.all([...activeWrites]);
        for (const result of results) record(result);
        continue;
      }
      const trailing = enqueuePendingWrite();
      if (!trailing) break;
      record(await trailing);
    }
    if (hasError) throw firstError;
  })();
}
