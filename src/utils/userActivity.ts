/**
 * Tells the engine that someone is using the window, so that it holds the sync nudge socket only while
 * someone is here: after half an hour without focus or use, the engine closes it, and the next use opens
 * it again with a catch-up sync. The engine decides all of that; this only reports, at most once a minute.
 */

/** The longest wait between two reports while the window is in use. Far below the engine's half hour. */
export const USER_ACTIVITY_EVERY_MS = 60_000;

/** What counts as use: input, not the pointer passing over the window. */
export const USER_ACTIVITY_EVENTS = ["pointerdown", "keydown", "wheel", "touchstart"] as const;

export interface UserActivityOptions {
  /** Tells the engine. */
  send: () => void;
  everyMs?: number;
  now?: () => number;
}

export interface UserActivity {
  /** Someone used the window. Reported now unless the last report was less than [everyMs] ago. */
  touch(): void;
}

export function createUserActivity({
  send,
  everyMs = USER_ACTIVITY_EVERY_MS,
  now = () => Date.now(),
}: UserActivityOptions): UserActivity {
  let last: number | null = null;
  return {
    touch() {
      const at = now();
      if (last != null && at - last < everyMs && at >= last) return;
      last = at;
      send();
    },
  };
}

/** Listens for use of [target]. Returns what stops listening. */
export function watchUserActivity(target: Pick<EventTarget, "addEventListener" | "removeEventListener">, activity: UserActivity): () => void {
  const onUse = () => activity.touch();
  for (const name of USER_ACTIVITY_EVENTS) target.addEventListener(name, onUse, { capture: true, passive: true });
  return () => {
    for (const name of USER_ACTIVITY_EVENTS) target.removeEventListener(name, onUse, { capture: true });
  };
}
