import { useLayoutEffect, useRef, useState, type ReactNode } from "react";
import { createPortal } from "react-dom";
import { DropdownMenu, DropdownMenuContent, DropdownMenuTrigger } from "@/components/ui/dropdown-menu";

/** A right-click menu at a point of the window; open while [at] is set. */
export function PointerMenu({
  at,
  onClose,
  children,
}: {
  at: { x: number; y: number } | null;
  onClose: () => void;
  children: ReactNode;
}) {
  const returnTo = useRef<HTMLElement | null>(null);
  const open = at != null;
  // A row that was never right-clicked adds nothing to the page.
  const [used, setUsed] = useState(false);
  if (open && !used) setUsed(true);
  // The keyboard can open this menu too, from the row that has the focus.
  useLayoutEffect(() => {
    if (open) returnTo.current = document.activeElement instanceof HTMLElement ? document.activeElement : null;
  }, [open]);
  if (!used) return null;
  return (
    <DropdownMenu open={open} onOpenChange={(open) => !open && onClose()}>
      {/* At the end of the page: inside an animated screen, `fixed` counts from that screen and not from the window. */}
      {createPortal(
        <DropdownMenuTrigger asChild>
          <span
            aria-hidden
            tabIndex={-1}
            // Closing the menu, or a dialog it opened, focuses this anchor: pass it on.
            onFocus={(e) => {
              e.currentTarget.blur();
              returnTo.current?.focus({ preventScroll: true });
            }}
            className="pointer-events-none fixed size-0"
            style={{ left: at?.x ?? 0, top: at?.y ?? 0 }}
          />
        </DropdownMenuTrigger>,
        document.body,
      )}
      {at && (
        <DropdownMenuContent align="start" className="w-52">
          {children}
        </DropdownMenuContent>
      )}
    </DropdownMenu>
  );
}
