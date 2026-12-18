import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import { clearSourceCookiesRpc, rememberSourceSitesRpc } from "./client";
import type { BrowseSource } from "./types";
import { t } from "../i18n/runtime.ts";
import { sourceSites } from "../utils/sourcePage.ts";
import { mirrorToRemember } from "../utils/browserCheck.ts";

/** Sent when the source browser saved its cookies (and closed, unless saved on demand). */
export interface SourceBrowserClosed {
  sites: string[];
  /** Hosts a verify visit followed beyond `sites`, such as the mirror a redirect led to. */
  hosts?: string[];
  /** The page a login visit ended on, when the visit set a cookie there and it was saved (the account's own mirror). */
  finalHost?: string | null;
  /** Cookies handed to the engine. */
  imported: number;
  /** Cookies that are new, or have a new value, since the visit started; null when unknown. */
  changed: number | null;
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
  /** The source the visit is for, so the mirror it ends on is remembered as that source's. */
  sourceId?: string;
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
  sourceId?: string;
  /** Also save the cookies of the pages the window reaches (a browser check on a redirected mirror). */
  followNavigation?: boolean;
}): Promise<void> {
  ensureCloseListener();
  // Set first: a window closed before invoke resolves must still clear this session.
  const previous = session;
  setSession({ title: options.title, sites: options.sites, purpose: options.purpose, label: options.label, sourceId: options.sourceId });
  try {
    await invoke<void>("open_source_browser", {
      request: {
        url: options.url,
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
    setSession(previous);
    throw err;
  }
}

export function sourceLoginOptions(source: BrowseSource) {
  const web = source.web;
  if (!web) return null;
  const login = Boolean(web.loginUrl);
  return {
    url: web.loginUrl ?? web.baseUrl,
    title: login ? t("browse.logInTo", { name: source.name }) : source.name,
    sites: sourceSites(web),
    purpose: (login ? "login" : "browse") as SourceBrowserPurpose,
    label: source.name,
    sourceId: source.sourceId,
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
  // Its mirrors' too, as the engine clears them (a sign-in may have ended on another mirror).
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
    const remember = mirrorToRemember(event.payload, current);
    if (remember) void rememberSourceSitesRpc(remember.sourceId, [remember.host]).catch(() => {});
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
