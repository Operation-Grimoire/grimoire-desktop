import type { BrowserChallenge } from "../api/types";

/** What the source browser reported when a verify visit saved its cookies. */
export interface VerifyResult {
  /** Cookies the engine stored. */
  imported: number;
  /** Cookies new or changed since the visit started; null when the start could not be read. */
  changed: number | null;
}

/** Reusing a session saves cookies to the engine without establishing a fresh sign-in. */
export function loginNotice({ imported, changed }: VerifyResult) {
  if (!imported) return "sourceBrowser.nothingSaved";
  return changed ? "sourceBrowser.signInSaved" : "sourceBrowser.sessionSaved";
}

/**
 * What to do with a browser check once its verify visit closed: run the failed action again when there is one, else drop
 * the card, or keep it because the visit saved nothing new. An action runs again whatever the cookies say. A page can
 * open without showing a check, for one because the browser still holds an earlier clearance that the engine never
 * got: the visit then changes nothing in the browser, but the request can work now. A check that is still there
 * comes back. Without an action, a start that could not be read (WKWebView can time out) counts any saved cookie as new.
 */
export function verifyOutcome(result: VerifyResult, retryable: boolean): "retry" | "solved" | "unchanged" {
  if (retryable) return "retry";
  const saved = result.changed === null ? result.imported > 0 : result.changed > 0;
  return saved ? "solved" : "unchanged";
}

/** How a source's visit ended: it was asked again, or its browser session could not be saved, so asking again is pointless. */
export type VisitEnd = "asked" | "unsaved";

/** Once a source is asked for anything again, its answer says what is wrong, not the session lost before. All sources without [sourceIds]. */
export function forgetUnsaved(visited: Record<string, VisitEnd>, sourceIds = Object.keys(visited)): Record<string, VisitEnd> {
  const lost = sourceIds.filter((id) => visited[id] === "unsaved");
  return lost.length === 0 ? visited : { ...visited, ...Object.fromEntries(lost.map((id) => [id, "asked" as const])) };
}

/**
 * What waits for the source browser to close, by source. Two sources can be verified in one window, one after the other,
 * and both are asked again when it closes.
 */
export class BrowserVisits {
  private readonly waiting = new Map<string, { retry: () => void; saved: boolean }>();

  get open(): string[] {
    return [...this.waiting.keys()];
  }

  add(id: string, retry: () => void) {
    const visit = { retry, saved: false };
    this.waiting.set(id, visit);
    // Bind the confirmation to this visit, even if a later visit uses the same source ID.
    return () => { visit.saved = true; };
  }

  drop(id: string) {
    this.waiting.delete(id);
  }

  /**
   * Runs what waited once the window [closed] (a save on demand, or one that failed, keeps it open), unless the session
   * was discarded with an [error]. Earlier saves survive a later discard. Returns whose it was.
   */
  finish(event: { closed: boolean; error?: string | null }, record?: (id: string, end: VisitEnd) => void): string[] {
    if (!event.closed) return [];
    const finished = [...this.waiting];
    this.waiting.clear();
    for (const [id, visit] of finished) {
      const lost = event.error && !visit.saved;
      record?.(id, lost ? "unsaved" : "asked");
      if (!lost) visit.retry();
    }
    return finished.map(([id]) => id);
  }
}

/**
 * The source browser for a browser check: the page that showed it, which after a redirect is often another mirror
 * than the source's site, and a visit that follows where that page goes, so the clearance is saved for the host that
 * set it.
 */
export function verifyBrowserOptions(challenge: BrowserChallenge, label: string, title: string) {
  return {
    url: challenge.url,
    title,
    sites: [challenge.site],
    purpose: "verify" as const,
    label,
    followNavigation: true,
  };
}
