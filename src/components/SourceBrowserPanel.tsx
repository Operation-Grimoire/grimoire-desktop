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
import { t as translate, useI18n } from "../i18n";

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
  const { t } = useI18n();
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
      const t = translate;
      const label = closed?.label ?? event.sites[0] ?? t("sourceBrowser.theSource");
      const pending = challengeRef.current;
      if (closed?.purpose === "verify" && pending && event.sites.includes(pending.site)) {
        // Nothing changed (closed before the check was solved, or the session was discarded): keep the card.
        if (event.changed === 0) {
          showToast(t("sourceBrowser.noNewCookies", { source: label }), "info");
          return;
        }
        // The starting cookies could not be read, so a solved check cannot be told apart: keep the card.
        if (event.changed === null) {
          showToast(t(pending.retryable ? "sourceBrowser.savedRetry" : "sourceBrowser.savedTryAgain", { source: label }), "info", 6000);
          return;
        }
        if (pending.retryable) {
          void rpc("retryBrowserChallenge").catch(() => {});
        } else {
          void rpc("dismissBrowserChallenge").catch(() => {});
          if (errorRef.current && errorRef.current === pending.error) void rpc("clearError").catch(() => {});
          showToast(t("sourceBrowser.checkSaved", { source: label }), "success");
        }
        return;
      }
      if (closed?.purpose === "login") {
        const saved = event.changed === null ? event.imported > 0 : event.changed > 0;
        showToast(t(saved ? "sourceBrowser.signInSaved" : "sourceBrowser.nothingSaved", { source: label }), saved ? "success" : "info");
      } else if (event.imported > 0) {
        showToast(t("sourceBrowser.sessionSaved", { source: label }), "success");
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
                  ? t("sourceBrowser.verifyRetry")
                  : t("sourceBrowser.verifyManual")
                : session.purpose === "login"
                  ? t("sourceBrowser.loginHint")
                  : t("sourceBrowser.browseHint")}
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
            {finishing ? t("sourceBrowser.saving") : t("common.done")}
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
          <div className="font-medium">{t("sourceBrowser.checkTitle")}</div>
          <div className="text-[12px] text-[var(--text-secondary)]">
            {t("sourceBrowser.checkDescription", { source: label })}{" "}
            {challenge.retryable
              ? t("sourceBrowser.checkRetry")
              : t("sourceBrowser.checkManual")}
          </div>
        </div>
        <button
          type="button"
          aria-label={t("sourceBrowser.dismissCheck")}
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
            {t("common.retry")}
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
              title: t("sourceBrowser.verifyTitle", { source: label }),
              sites: [challenge.site],
              purpose: "verify",
              label,
            })
              .catch((err) => showToast(String(err), "error"))
              .finally(() => setOpening(false));
          }}
        >
          <Globe className="h-3.5 w-3.5" />
          {t("sourceBrowser.verifyInBrowser")}

        </button>
      </div>
    </div>
  );
}
