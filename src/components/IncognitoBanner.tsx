import { VenetianMask } from "lucide-react";
import { useI18n } from "../i18n";
import { windowDragProps } from "../utils/windowDrag";

/**
 * Strip across the top of the window while history recording is off, after Android's IncognitoBanner.
 * It sits above the view's own header, so it also moves the window like that header does.
 */
export function IncognitoBanner({ onTurnOff }: { onTurnOff: () => void }) {
  const { t } = useI18n();
  return (
    <div
      role="status"
      {...windowDragProps}
      className="relative z-30 flex h-8 shrink-0 items-center justify-center gap-2 border-b border-[var(--accent)]/30 bg-[var(--bg-sidebar)] bg-[linear-gradient(var(--accent-soft),var(--accent-soft))] px-4 text-[12px] text-[var(--text-primary)]"
    >
      <VenetianMask aria-hidden="true" className="pointer-events-none h-3.5 w-3.5 shrink-0 text-[var(--accent)]" />
      <span className="pointer-events-none truncate font-medium">{t("incognito.banner")}</span>
      <button
        type="button"
        onClick={onTurnOff}
        className="ml-1 shrink-0 rounded-full px-2 py-0.5 font-medium text-[var(--accent)] transition-colors hover:bg-[var(--accent-soft)]"
      >
        {t("incognito.turnOff")}

      </button>
    </div>
  );
}
