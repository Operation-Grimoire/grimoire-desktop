import type { BrowseSource } from "../api/types";
import { t } from "../i18n/runtime.ts";

type SessionSource = Pick<BrowseSource, "sourceId" | "name" | "web" | "hasSessionCookies">;

/** The source's website holds live cookies (a sign-in or a passed browser check). */
export function hasSourceSession(source: Pick<BrowseSource, "web" | "hasSessionCookies"> | null | undefined): boolean {
  return Boolean(source?.web && source.hasSessionCookies === true);
}

/** A source picker entry's text, marked when the source is signed in; a `<select>` option holds only text. */
export function sourceOptionLabel(source: Pick<BrowseSource, "web" | "hasSessionCookies">, label: string): string {
  return hasSourceSession(source) ? t("sourceSession.optionLabel", { source: label }) : label;
}

/** The loaded sources of one extension package. */
export function sourcesOfPackage<S extends Pick<BrowseSource, "pkg">>(sources: readonly S[], pkg: string): S[] {
  return sources.filter((source) => source.pkg === pkg);
}

/**
 * The signed-in sources to clear, one per site: clearing a site signs out every source on it, so a
 * second source sharing the site would only repeat the work.
 */
export function sitesToClear<S extends SessionSource>(sources: readonly S[]): S[] {
  const seen = new Set<string>();
  const out: S[] = [];
  for (const source of sources) {
    if (!hasSourceSession(source)) continue;
    const site = source.web!.site.trim().toLowerCase().replace(/^\.+/, "");
    if (!site || seen.has(site)) continue;
    seen.add(site);
    out.push(source);
  }
  return out;
}

/** The sites [sources] are signed in to, for the confirmation message. */
export function sessionSitesLabel(sources: readonly SessionSource[]): string {
  return sitesToClear(sources)
    .map((source) => source.web!.site)
    .join(", ");
}
