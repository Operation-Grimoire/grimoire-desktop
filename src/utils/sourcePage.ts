import type { BrowseSource, SourceWeb } from "../api/types";
import type { openSourceBrowser } from "../api/sourceBrowser";

/** The source browser's cap on sites per visit (`MAX_SITES` in `source_browser.rs`). */
const MAX_SITES = 8;

/** Every site whose cookies belong to the source: the mirror it is on now first, then its other mirrors. */
export function sourceSites(web: Pick<SourceWeb, "site" | "mirrorSites">): string[] {
  return [...new Set([web.site, ...(web.mirrorSites ?? [])])].slice(0, MAX_SITES);
}

export interface SourcePage {
  /** Absolute http(s) address, safe to open or copy. */
  url: string;
  /** What the source browser window needs; null when the source is not installed or has no website. */
  browser: Parameters<typeof openSourceBrowser>[0] | null;
}

/**
 * The web page of the open novel or chapter, from the `webUrl` the sidecar resolved. Null when there is no page: an
 * imported book, an address that is not http(s), or a path whose source is not installed.
 */
export function sourcePage(
  webUrl: string | null | undefined,
  source: Pick<BrowseSource, "name" | "web"> & Partial<Pick<BrowseSource, "sourceId">> | null | undefined,
  title: string,
): SourcePage | null {
  if (!webUrl || !/^https?:\/\//i.test(webUrl)) return null;
  const site = source?.web?.site;
  return {
    url: webUrl,
    browser:
      source?.web && site
        ? { url: webUrl, title, sites: sourceSites(source.web), purpose: "browse", label: source.name, ...(source.sourceId ? { sourceId: source.sourceId } : {}) }
        : null,
  };
}
