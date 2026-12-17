import type { ReactNode } from "react";
import { DirectionProvider } from "@radix-ui/react-direction";
import { TooltipProvider } from "@/components/ui/tooltip";
import { useI18n } from "@/i18n";

/** Delay before a tooltip opens; long enough not to flash while the pointer passes over a toolbar. */
export const TOOLTIP_DELAY_MS = 350;

/**
 * Context every Radix primitive needs: text direction from the app language, so
 * menus, sliders and tabs mirror in RTL locales, and one shared tooltip timer.
 */
export function UiProviders({ children }: { children: ReactNode }) {
  const { dir } = useI18n();
  return (
    <DirectionProvider dir={dir}>
      <TooltipProvider delayDuration={TOOLTIP_DELAY_MS} skipDelayDuration={200}>
        {children}
      </TooltipProvider>
    </DirectionProvider>
  );
}
