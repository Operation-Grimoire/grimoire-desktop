import { useEffect, useSyncExternalStore } from "react";
import { rpc } from "../api/client";

let shown: string | null = null;
const listeners = new Set<() => void>();

function set(error: string | null) {
  if (shown === error) return;
  shown = error;
  for (const listener of listeners) listener();
}

/** Takes the engine's error for the place on screen that explains it, so it is not a toast as well. */
export function takeError(error: string): void {
  set(error);
  void rpc("clearError").catch(() => {});
}

/** The engine's [error], or null while a place on screen already shows it. */
export function useUntakenError(error: string | null): string | null {
  const taken = useSyncExternalStore(
    (listener) => {
      listeners.add(listener);
      return () => listeners.delete(listener);
    },
    () => shown,
  );
  // The same message can come back later from something else.
  useEffect(() => {
    if (!error) set(null);
  }, [error]);
  return error === taken ? null : error;
}
