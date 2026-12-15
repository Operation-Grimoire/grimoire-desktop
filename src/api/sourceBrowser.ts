import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import { rpc } from "./client";
import type { BrowseSource } from "./types";

/** Sent when the source browser saved its cookies (and closed, unless saved on demand). */
export interface SourceBrowserClosed {
  sites: string[];
  /** Cookies handed to the engine. */
  imported: number;
  closed: boolean;
  error: string | null;
}

export type SourceBrowserPurpose = "login" | "verify" | "browse";

export interface SourceBrowserSession {
  title: string;
  sites: string[];
  purpose: SourceBrowserPurpose;
  /** Display name of the source or site, for messages. */
  label: string;
}

let session: SourceBrowserSession | null = null;
const listeners = new Set<() => void>();

function setSession(next: SourceBrowserSession | null) {
  session = next;
  for (const listener of listeners) listener();
}

/** For useSyncExternalStore: the open source browser, or null. */
export function getSourceBrowserSession(): SourceBrowserSession | null {
  return session;
}

export function subscribeSourceBrowser(listener: () => void): () => void {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

export async function openSourceBrowser(options: {
  url: string;
  title: string;
  sites: string[];
  purpose: SourceBrowserPurpose;
  label: string;
  successUrl?: string | null;
}): Promise<void> {
  await invoke<void>("open_source_browser", {
    request: {
      url: options.url,
      title: options.title,
      sites: options.sites,
      // The engine sends this user agent with the cookies; Cloudflare ties clearance to it.
      userAgent: navigator.userAgent,
      successUrl: options.successUrl ?? null,
    },
  });
  setSession({ title: options.title, sites: options.sites, purpose: options.purpose, label: options.label });
}

export function sourceLoginOptions(source: BrowseSource) {
  const web = source.web;
  if (!web) return null;
  const login = Boolean(web.loginUrl);
  return {
    url: web.loginUrl ?? web.baseUrl,
    title: login ? `Log in to ${source.name}` : source.name,
    sites: [web.site],
    purpose: (login ? "login" : "browse") as SourceBrowserPurpose,
    label: source.name,
    successUrl: web.loginSuccessUrl,
  };
}

/** Saves the session and closes the window (the app's Done button). */
export async function finishSourceBrowser(): Promise<void> {
  await invoke<void>("capture_source_browser", { close: true });
}

/** Removes a source's cookies from the engine and from the source browser's profile. */
export async function clearSourceCookies(source: BrowseSource): Promise<void> {
  const site = source.web?.site;
  if (!site) return;
  await rpc("clearSourceCookies", { sourceId: source.sourceId });
  await invoke<number>("clear_source_browser_site", { site });
}

/** [listener] also gets the session that was open, so it can say what was saved. */
export function onSourceBrowserClosed(
  listener: (event: SourceBrowserClosed, session: SourceBrowserSession | null) => void,
): Promise<() => void> {
  return listen<SourceBrowserClosed>("source-browser://closed", (event) => {
    const current = session;
    if (event.payload.closed) setSession(null);
    listener(event.payload, current);
  });
}
