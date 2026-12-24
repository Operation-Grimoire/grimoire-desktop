/** The shell takes the window off the screen, to quit or to stay in the tray, and waits a moment for the page. */
export const FLUSH_EVENT = "app://flush";

export interface FlushRequest {
  id: number;
  /** The app is about to stop. */
  quitting: boolean;
}

/** Hands over the reading place not saved yet, then tells the shell, also when saving it failed. */
export async function answerFlush(
  { id, quitting }: FlushRequest,
  { stopAudio, flush, answer }: { stopAudio: () => void; flush: () => Promise<void>; answer: (id: number) => Promise<unknown> },
): Promise<void> {
  // The window is gone at once, and a voice that reads on without it for a few seconds would sound broken.
  if (quitting) stopAudio();
  await flush().catch(() => {});
  await answer(id).catch(() => {});
}
