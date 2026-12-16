import { createPortal } from "react-dom";
import { KeyRound } from "lucide-react";
import type { BrowseSource } from "../api/types";
import { clearSourcesCookies } from "../api/sourceBrowser";
import { ConfirmDialog } from "./ConfirmDialog";
import { useToast } from "./Toast";
import { useI18n } from "../i18n";
import { hasSourceSession, sessionSitesLabel, sitesToClear } from "../utils/sourceSession";

/** A quiet "Session active" pill for a source whose site holds live cookies (a sign-in or a passed browser check); nothing otherwise. */
export function SourceSessionBadge({
  sources,
  compact = false,
}: {
  /** One source, or every source of an extension; the badge shows when any is signed in. */
  sources: readonly BrowseSource[];
  /** Icon only, for tight rows; the label stays available to screen readers and as a tooltip. */
  compact?: boolean;
}) {
  const { t } = useI18n();
  if (!sources.some(hasSourceSession)) return null;
  const hint = t("sourceSession.signedInHint", { site: sessionSitesLabel(sources) });
  return (
    <span
      title={hint}
      className="inline-flex h-5 shrink-0 items-center gap-1 rounded-full border border-[var(--accent)]/35 bg-[var(--accent-soft)] px-1.5 text-[10.5px] font-semibold text-[var(--accent)]"
    >
      <KeyRound className="h-3 w-3" aria-hidden="true" />
      {compact ? <span className="sr-only">{t("sourceSession.active")}</span> : t("sourceSession.active")}
    </span>
  );
}

/**
 * Asks before clearing the cookies of [sources]' sites, then clears each site once. The sidecar
 * republishes `hasSessionCookies`, which takes the badge away.
 */
export function ClearSourceCookiesDialog({
  name,
  sources,
  onClose,
}: {
  /** The source or extension name the dialog speaks of. */
  name: string;
  sources: readonly BrowseSource[];
  onClose: () => void;
}) {
  const { t } = useI18n();
  const { showToast } = useToast();
  const targets = sitesToClear(sources);
  // A source with a website but no live session can still have cookies in the source browser's profile.
  const toClear = targets.length > 0 ? targets : sources.filter((s) => s.web).slice(0, 1);
  const sites = targets.length > 0 ? sessionSitesLabel(sources) : (toClear[0]?.web?.site ?? "");
  // Portalled: a header's backdrop blur would trap a fixed dialog inside it.
  return createPortal(
    <ConfirmDialog
      title={t("webMenu.clearTitle", { source: name })}
      message={t("webMenu.clearMessage", { site: sites })}
      confirmLabel={t("webMenu.clearCookies")}
      tone="danger"
      onCancel={onClose}
      onConfirm={() => {
        onClose();
        clearSourcesCookies(toClear)
          .then(() => showToast(t("webMenu.cleared", { source: name }), "success"))
          .catch((err) => showToast(String(err), "error"));
      }}
    />,
    document.body,
  );
}
