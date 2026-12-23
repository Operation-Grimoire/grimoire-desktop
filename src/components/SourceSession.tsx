import { createPortal } from "react-dom";
import type { BrowseSource } from "../api/types";
import { clearSourcesCookies } from "../api/sourceBrowser";
import { ConfirmDialog } from "./ConfirmDialog";
import { useToast } from "./Toast";
import { useI18n } from "../i18n";
import { sessionSitesLabel, sitesToClear } from "../utils/sourceSession";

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
