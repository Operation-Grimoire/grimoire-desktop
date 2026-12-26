import { Button } from "@/components/ui/button";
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
      className="relative z-30 flex min-h-8 shrink-0 items-center justify-center gap-2 bg-accent-soft px-4 text-meta text-foreground"
    >
      <span className="pointer-events-none flex flex-wrap justify-center gap-x-2.5 py-1 text-center">
        <span className="font-medium">{t("history.incognitoActive")}</span>
        <span className="text-muted-foreground">{t("privacy.incognitoHint")}</span>
      </span>
      <Button variant="ghost" size="sm" className="text-accent hover:text-accent" onClick={onTurnOff}>
        {t("incognito.turnOff")}
      </Button>
    </div>
  );
}
