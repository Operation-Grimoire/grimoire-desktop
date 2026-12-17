import type { BrowseSource } from "../api/types";
import type { openSourceBrowser } from "../api/sourceBrowser";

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
  source: Pick<BrowseSource, "name" | "web"> | null | undefined,
  title: string,
): SourcePage | null {
  if (!webUrl || !/^https?:\/\//i.test(webUrl)) return null;
  const site = source?.web?.site;
  return {
    url: webUrl,
    browser: source && site ? { url: webUrl, title, sites: [site], purpose: "browse", label: source.name } : null,
  };
}
