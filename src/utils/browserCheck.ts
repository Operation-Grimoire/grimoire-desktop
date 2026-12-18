import type { BrowserChallenge } from "../api/types";

/** What the source browser reported when a verify visit saved its cookies. */
export interface VerifyResult {
  /** Cookies handed to the engine. */
  imported: number;
  /** Cookies new or changed since the visit started; null when the start could not be read. */
  changed: number | null;
}

/**
 * What to do with a browser check once its verify visit saved: run the failed action again, drop the card (nothing to
 * repeat), or keep it because the visit saved nothing new. A visit whose start could not be read (WKWebView can time
 * out) counts as solved when it saved any cookie: repeating the action is harmless, as a check that is still there
 * comes back, whereas keeping the card made the user verify again and again.
 */
export function verifyOutcome(result: VerifyResult, retryable: boolean): "retry" | "solved" | "unchanged" {
  const saved = result.changed === null ? result.imported > 0 : result.changed > 0;
  if (!saved) return "unchanged";
  return retryable ? "retry" : "solved";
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
