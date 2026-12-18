import type { BrowserChallenge } from "../api/types";
import type { SourceBrowserClosed, SourceBrowserSession } from "../api/sourceBrowser";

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

/**
 * The mirror a sign-in ended on, to remember as the source's site: only after a login visit for a known source that
 * saved without an error and set or changed a cookie, and only the page it ended on (never a host an earlier visit in
 * the same window followed, nor a browse visit's, which may be any site the user followed a link to).
 */
export function mirrorToRemember(
  event: Pick<SourceBrowserClosed, "finalHost" | "changed" | "imported" | "error">,
  session: Pick<SourceBrowserSession, "sourceId" | "purpose"> | null,
): { sourceId: string; host: string } | null {
  if (!session?.sourceId || session.purpose !== "login" || !event.finalHost || event.error) return null;
  const saved = event.changed === null ? event.imported > 0 : event.changed > 0;
  return saved ? { sourceId: session.sourceId, host: event.finalHost } : null;
}
