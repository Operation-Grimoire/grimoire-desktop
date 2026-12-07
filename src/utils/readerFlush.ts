let activeFlush: (() => void) | null = null;

/** Registers a callback that flushes pending reader position immediately before navigation RPCs. */
export function registerReaderFlush(fn: (() => void) | null) {
  activeFlush = fn;
}

export function flushReaderBeforeNavigate() {
  activeFlush?.();
}
