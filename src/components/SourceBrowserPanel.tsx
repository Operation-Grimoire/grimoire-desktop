import { useEffect, useRef, useState, useSyncExternalStore } from "react";
import { Check, Globe, RotateCw, ShieldAlert, X } from "lucide-react";
import type { ReaderState } from "../api/types";
import { rpc } from "../api/client";
import {
  finishSourceBrowser,
  getSourceBrowserSession,
  onSourceBrowserClosed,
  openSourceBrowser,
  subscribeSourceBrowser,
} from "../api/sourceBrowser";
import { useToast } from "./Toast";

const CARD =
  "fixed bottom-4 right-4 z-40 flex w-[380px] max-w-[calc(100vw-2rem)] flex-col gap-2.5 rounded-xl border bg-[var(--bg-elevated)] px-4 py-3 text-[13px] text-[var(--text-primary)] shadow-2xl animate-modal-enter";
const PRIMARY =
  "inline-flex h-8 items-center gap-1.5 rounded-full bg-[var(--accent)] px-3.5 text-[12px] font-medium text-[var(--accent-fg)] transition-opacity hover:opacity-90 disabled:opacity-50";
const SECONDARY =
  "inline-flex h-8 items-center gap-1.5 rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-3.5 text-[12px] font-medium text-[var(--text-secondary)] transition-colors hover:border-[var(--border-strong)] hover:text-[var(--text-primary)] disabled:opacity-50";

/** Display name for a challenged site: the installed source that uses it, else the site. */
export function challengeLabel(state: ReaderState, site: string): string {
  return state.sources.find((s) => s.web?.site === site)?.name ?? site;
}

/**
 * Android's CloudflareBlocked card plus the open source browser's Done bar. Closing the browser
 * saves its cookies to the engine; a failed action behind a browser check then runs again.
 */
export function SourceBrowserPanel({ state }: { state: ReaderState }) {
  const { showToast } = useToast();
  const session = useSyncExternalStore(subscribeSourceBrowser, getSourceBrowserSession);
  const challenge = state.browserChallenge ?? null;
  const challengeRef = useRef(challenge);
  challengeRef.current = challenge;
  const errorRef = useRef(state.error);
  errorRef.current = state.error;
  const [opening, setOpening] = useState(false);
  const [finishing, setFinishing] = useState(false);

  useEffect(() => {
    return onSourceBrowserClosed((event, closed) => {
      setFinishing(false);
      if (event.error) {
        showToast(event.error, "error", 6000);
        return;
      }
      const label = closed?.label ?? event.sites[0] ?? "the source";
      const pending = challengeRef.current;
      if (closed?.purpose === "verify" && pending && event.sites.includes(pending.site)) {
        // Nothing changed (closed before the check was solved, or the session was discarded): keep the card.
        if (event.changed === 0) {
          showToast(`No new cookies from ${label}, so the browser check is still needed.`, "info");
          return;
        }
        // The starting cookies could not be read, so a solved check cannot be told apart: keep the card.
        if (event.changed === null) {
          const next = pending.retryable ? "choose Retry" : "close the card and try again";
          showToast(`Saved the ${label} session. If you passed the check, ${next}.`, "info", 6000);
          return;
        }
        if (pending.retryable) {
          void rpc("retryBrowserChallenge").catch(() => {});
        } else {
          void rpc("dismissBrowserChallenge").catch(() => {});
          if (errorRef.current && errorRef.current === pending.error) void rpc("clearError").catch(() => {});
          showToast(`Browser check saved for ${label}. Try again.`, "success");
        }
        return;
      }
      if (closed?.purpose === "login") {
        const saved = event.changed === null ? event.imported > 0 : event.changed > 0;
        showToast(saved ? `Saved your sign-in for ${label}` : `Nothing new was saved for ${label}`, saved ? "success" : "info");
      } else if (event.imported > 0) {
        showToast(`Saved the ${label} session`, "success");
      }
    });
  }, [showToast]);

  if (session) {
    return (
      <div role="status" className={`${CARD} border-[var(--border-strong)]`}>
        <div className="flex items-start gap-3">
          <Globe className="mt-0.5 h-4 w-4 shrink-0 text-[var(--accent)]" />
          <div className="min-w-0 flex-1">
            <div className="truncate font-medium">{session.title}</div>
            <div className="text-[12px] text-[var(--text-secondary)]">
              {session.purpose === "verify"
                ? challenge?.retryable
                  ? "Complete the check in the browser window. Grimoire tries again when you close it."
                  : "Complete the check in the browser window, then close it and try again."
                : session.purpose === "login"
                  ? "Sign in using the browser window. Grimoire saves your sign-in when you close it."
                  : "Grimoire saves this site's cookies when you close the browser window."}
            </div>
          </div>
        </div>
        <div className="flex justify-end">
          <button
            type="button"
            disabled={finishing}
            className={PRIMARY}
            onClick={() => {
              setFinishing(true);
              finishSourceBrowser().catch((err) => {
                setFinishing(false);
                showToast(String(err), "error");
              });
            }}
          >
            <Check className="h-3.5 w-3.5" />
            {finishing ? "Saving…" : "Done"}
          </button>
        </div>
      </div>
    );
  }

  if (!challenge || state.offline) return null;
  const label = challengeLabel(state, challenge.site);
  return (
    <div role="alert" className={`${CARD} border-[var(--danger)]/35`}>
      <div className="flex items-start gap-3">
        <ShieldAlert className="mt-0.5 h-4 w-4 shrink-0 text-[var(--danger)]" />
        <div className="min-w-0 flex-1">
          <div className="font-medium">Browser check</div>
          <div className="text-[12px] text-[var(--text-secondary)]">
            {label} is protected by a Cloudflare check that Grimoire couldn't pass on its own.{" "}
            {challenge.retryable
              ? "Verify in the browser window, and Grimoire tries again when you close it."
              : "Verify in the browser window, then try again."}
          </div>
        </div>
        <button
          type="button"
          aria-label="Dismiss browser check"
          onClick={() => {
            void rpc("dismissBrowserChallenge").catch(() => {});
            // Only the error this check replaced; an unrelated one stays.
            if (state.error && state.error === challenge.error) void rpc("clearError").catch(() => {});
          }}
          className="flex h-6 w-6 shrink-0 items-center justify-center rounded-full text-[var(--text-muted)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)]"
        >
          <X className="h-3.5 w-3.5" />
        </button>
      </div>
      <div className="flex justify-end gap-2">
        {challenge.retryable && (
          <button type="button" className={SECONDARY} onClick={() => void rpc("retryBrowserChallenge").catch(() => {})}>
            <RotateCw className="h-3.5 w-3.5" />
            Retry
          </button>
        )}
        <button
          type="button"
          disabled={opening}
          className={PRIMARY}
          onClick={() => {
            setOpening(true);
            openSourceBrowser({
              url: challenge.url,
              title: `Verify ${label}`,
              sites: [challenge.site],
              purpose: "verify",
              label,
            })
              .catch((err) => showToast(String(err), "error"))
              .finally(() => setOpening(false));
          }}
        >
          <Globe className="h-3.5 w-3.5" />
          Verify in browser
        </button>
      </div>
    </div>
  );
}
