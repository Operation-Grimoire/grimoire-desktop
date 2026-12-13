type ReaderFlush = () => Promise<void> | void;

let activeFlush: ReaderFlush | null = null;

/** Registers a callback that flushes pending reader position immediately before navigation RPCs. */
export function registerReaderFlush(fn: ReaderFlush | null) {
  activeFlush = fn;
}

/** Resolves once the engine has the position. Navigation need not wait: RPCs are handled in order. */
export function flushReaderBeforeNavigate(): Promise<void> | void {
  return activeFlush?.();
}
