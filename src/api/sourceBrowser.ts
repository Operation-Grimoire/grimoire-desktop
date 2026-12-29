import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import { clearSourceCookiesRpc } from "./client";
import type { BrowseSource } from "./types";
import { t } from "../i18n/runtime.ts";
import { sourceSites } from "../utils/sourcePage.ts";

/** Sent when the source browser saved its cookies (and closed, unless saved on demand). */
export interface SourceBrowserClosed {
  sites: string[];
  /** Hosts a verify visit followed beyond `sites`, such as the mirror a redirect led to. */
  hosts?: string[];
  /** Cookies the engine stored. */
  imported: number;
  /** Cookies that are new, or have a new value, since the visit started; null when unknown. */
  changed: number | null;
  closed: boolean;
  /** Why the session was not saved. The window stays open for another try; once [closed], the session was discarded. */
  error: string | null;
}

export type SourceBrowserPurpose = "login" | "verify" | "browse";

export interface SourceBrowserSession {
  title: string;
  sites: string[];
  purpose: SourceBrowserPurpose;
  /** Display name of the source or site, for messages. */
  label: string;
  /** Whoever opened it repeats its own request once the window closes. */
  retries?: boolean;
  /** This visit was saved when another page took its place in the same window. */
  onHandoff?: () => void;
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
  sourceId?: string;
  url: string;
  title: string;
  sites: string[];
  purpose: SourceBrowserPurpose;
  label: string;
  successUrl?: string | null;
  /** Also save the cookies of the pages the window reaches (a browser check on a redirected mirror). */
  followNavigation?: boolean;
  retries?: boolean;
  /** This visit was saved when another page took its place in the same window. */
  onHandoff?: () => void;
}): Promise<void> {
  ensureCloseListener();
  // Set first: a window closed before invoke resolves must still clear this session.
  const previous = session;
  const opening = { title: options.title, sites: options.sites, purpose: options.purpose, label: options.label,
    retries: options.retries, onHandoff: options.onHandoff };
  setSession(opening);
  let saved: SourceBrowserClosed | null;
  try {
    saved = await invoke<SourceBrowserClosed | null>("open_source_browser", {
      request: {
        url: options.url,
        sourceId: options.sourceId,
        title: options.title,
        sites: options.sites,
        // The engine sends this user agent with the cookies; Cloudflare ties clearance to it.
        userAgent: navigator.userAgent,
        successUrl: options.successUrl ?? null,
        followNavigation: options.followNavigation ?? false,
        // A login visit also saves the page it ends on when it signed in there (the mirror a sign-in redirected
        // to), never a sign-in provider passed on the way.
        purpose: options.purpose,
      },
    });
  } catch (err) {
    if (session === opening) setSession(previous);
    throw err;
  }
  // Reusing the window saved the previous visit. Its browser check may now be resolved,
  // while actions waiting for the window to close stay pending until the final Done.
  if (saved && previous) {
    previous.onHandoff?.();
    for (const handler of closeHandlers) handler(saved, previous);
  }
}

export function sourceLoginOptions(source: BrowseSource) {
  const web = source.web;
  if (!web) return null;
  const login = Boolean(web.loginUrl);
  return {
    sourceId: source.sourceId,
    url: web.loginUrl ?? web.baseUrl,
    title: login ? t("browse.logInTo", { name: source.name }) : source.name,
    sites: sourceSites(web),
    purpose: (login ? "login" : "browse") as SourceBrowserPurpose,
    label: source.name,
    successUrl: web.loginSuccessUrl,
  };
}

/** Saves the session and closes the window (the app's Done button). */
export async function finishSourceBrowser(): Promise<void> {
  await invoke<void>("capture_source_browser", { close: true });
}

/**
 * Removes a source's cookies from the source browser's profile, then from the engine. The profile
 * goes first: if it kept them, a later browser save would bring them back.
 */
export async function clearSourceCookies(source: BrowseSource): Promise<void> {
  const web = source.web;
  if (!web) return;
  // Its declared mirrors' too, as the engine clears them.
  for (const site of sourceSites(web)) await invoke<number>("clear_source_browser_site", { site });
  await clearSourceCookiesRpc(source.sourceId);
}

/** Clears each site once, for sources that may share one (see `sitesToClear`). */
export async function clearSourcesCookies(sources: readonly BrowseSource[]): Promise<void> {
  for (const source of sources) await clearSourceCookies(source);
}

type CloseHandler = (event: SourceBrowserClosed, session: SourceBrowserSession | null) => void;
const closeHandlers = new Set<CloseHandler>();
let closeListener: Promise<unknown> | null = null;

/** One app-wide subscription, so the session clears even while no panel is mounted. */
function ensureCloseListener() {
  closeListener ??= listen<SourceBrowserClosed>("source-browser://closed", (event) => {
    const current = session;
    if (event.payload.closed) setSession(null);
    for (const handler of closeHandlers) handler(event.payload, current);
  }).catch(() => {
    closeListener = null;
  });
}

/** [listener] also gets the session that was open, so it can say what was saved. */
export function onSourceBrowserClosed(listener: CloseHandler): () => void {
  ensureCloseListener();
  closeHandlers.add(listener);
  return () => {
    closeHandlers.delete(listener);
  };
}
