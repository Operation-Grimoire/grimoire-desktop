import { useEffect, useRef, useState, useSyncExternalStore } from "react";
import { X } from "lucide-react";
import type { ReaderState } from "../api/types";
import { rpc } from "../api/client";
import {
  finishSourceBrowser,
  getSourceBrowserSession,
  onSourceBrowserClosed,
  openSourceBrowser,
  subscribeSourceBrowser,
} from "../api/sourceBrowser";
import { toastCard, useToast } from "./Toast";
import { verifyBrowserOptions, verifyOutcome } from "../utils/browserCheck";
import { Button } from "@/components/ui/button";
import { IconButton } from "@/components/ui/icon-button";
import { t as translate, useI18n } from "../i18n";

const CARD = `${toastCard} flex w-[380px] flex-col gap-3 p-4`;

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
      const t = translate;
      if (event.error) {
        // Discarded: whoever asks again itself says so where it asks.
        if (!event.closed) showToast(event.error, "error", 6000);
        else if (!closed?.retries) showToast(t("sourceBrowser.notSaved"), "error");
        return;
      }
      const label = closed?.label ?? event.sites[0] ?? t("sourceBrowser.theSource");
      const pending = challengeRef.current;
      // Whoever opened it asks again and shows the answer itself. The notice here still counts: the window may have verified its site first.
      const quiet = closed?.retries === true;
      if ((quiet || closed?.purpose === "verify") && pending && event.sites.includes(pending.site)) {
        const outcome = verifyOutcome(event, pending.retryable);
        // Nothing new (closed before the check was solved, or the session was discarded): keep the card.
        if (outcome === "unchanged") {
          if (!quiet) showToast(t("sourceBrowser.noNewCookies", { source: label }), "info");
          return;
        }
        if (outcome === "retry") {
          void rpc("retryBrowserChallenge").catch(() => {});
        } else {
          void rpc("dismissBrowserChallenge").catch(() => {});
          if (errorRef.current && errorRef.current === pending.error) void rpc("clearError").catch(() => {});
          if (!quiet) showToast(t("sourceBrowser.checkSaved", { source: label }), "success");
        }
        return;
      }
      if (quiet) return;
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
      <div role="status" className={CARD}>
        <div>
            <div className="truncate font-semibold">{session.title}</div>
            <div className="text-meta text-muted-foreground">
              {session.purpose === "verify"
                ? session.retries || challenge?.retryable
                  ? t("sourceBrowser.verifyRetry")
                  : t("sourceBrowser.verifyManual")
                : session.purpose === "login"
                  ? t("sourceBrowser.loginHint")
                  : t("sourceBrowser.browseHint")}
            </div>
        </div>
        <div className="flex justify-end">
          <Button
            variant="primary"
            disabled={finishing}
            onClick={() => {
              setFinishing(true);
              finishSourceBrowser().catch((err) => {
                setFinishing(false);
                showToast(String(err), "error");
              });
            }}
          >
            {finishing ? t("sourceBrowser.saving") : t("common.done")}
          </Button>
        </div>
      </div>
    );
  }

  if (!challenge || state.offline) return null;
  const label = challengeLabel(state, challenge.site);
  return (
    <div role="alert" className={CARD}>
      <div className="flex items-start gap-3">
        <div className="min-w-0 flex-1">
          <div className="font-semibold">{t("sourceBrowser.checkTitle")}</div>
          <div className="text-meta text-muted-foreground">
            {t("sourceBrowser.checkDescription", { source: label })}{" "}
            {challenge.retryable
              ? t("sourceBrowser.checkRetry")
              : t("sourceBrowser.checkManual")}
          </div>
        </div>
        <IconButton
          size="sm"
          label={t("sourceBrowser.dismissCheck")}
          onClick={() => {
            void rpc("dismissBrowserChallenge").catch(() => {});
            // Only the error this check replaced; an unrelated one stays.
            if (state.error && state.error === challenge.error) void rpc("clearError").catch(() => {});
          }}
        >
          <X />
        </IconButton>
      </div>
      <div className="flex justify-end gap-2">
        {challenge.retryable && (
          <Button onClick={() => void rpc("retryBrowserChallenge").catch(() => {})}>
            {t("common.retry")}
          </Button>
        )}
        <Button
          variant="primary"
          disabled={opening}
          onClick={() => {
            setOpening(true);
            openSourceBrowser(verifyBrowserOptions(challenge, label, t("sourceBrowser.verifyTitle", { source: label })))
              .catch((err) => showToast(String(err), "error"))
              .finally(() => setOpening(false));
          }}
        >
          {t("sourceBrowser.verifyInBrowser")}

        </Button>
      </div>
    </div>
  );
}
