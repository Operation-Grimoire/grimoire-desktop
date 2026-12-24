import type { ReactNode, Ref } from "react";
import * as DialogPrimitive from "@radix-ui/react-dialog";
import { X } from "lucide-react";
import { DialogPanel, overlayClass } from "@/components/ui/dialog";
import { cn } from "@/lib/utils";
import { useI18n } from "../i18n";
import { dialogScroll } from "./page";

interface ModalDialogProps {
  title: string;
  onClose: () => void;
  children: ReactNode;
  footer?: ReactNode;
  widthClass?: string;
  /** Shown before the title. */
  leading?: ReactNode;
  footerClass?: string;
  /** Stays above [children] while they scroll. */
  header?: ReactNode;
  scrollRef?: Ref<HTMLDivElement>;
  /** Extra attributes for the dialog element, e.g. a data hook to find it. */
  dataAttributes?: Record<`data-${string}`, string>;
}

/**
 * A titled modal on Radix Dialog: Escape and an outside click close it, focus stays inside
 * and returns to the opener. Render it only while open; closing calls [onClose].
 */
export function ModalDialog({
  title,
  onClose,
  children,
  footer,
  footerClass,
  header,
  scrollRef,
  widthClass = "w-[460px] max-w-[calc(100vw-32px)]",
  leading,
  dataAttributes,
}: ModalDialogProps) {
  const { t } = useI18n();

  return (
    <DialogPrimitive.Root open onOpenChange={(open) => !open && onClose()}>
      <DialogPrimitive.Portal>
        <DialogPrimitive.Overlay className={overlayClass} />
        <DialogPanel
          {...dataAttributes}
          aria-describedby={undefined}
          // Start on the panel, not its first button, so nothing is triggered by a stray Enter.
          onOpenAutoFocus={(e) => {
            e.preventDefault();
            (e.currentTarget as HTMLElement).focus();
          }}
          // Radix would close on Escape before any field inside sees the key. Leave Escape to the
          // panel's own handler below, so a field can claim the first press (e.g. to drop an edit).
          onEscapeKeyDown={(e) => e.preventDefault()}
          onKeyDown={(e) => {
            if (e.key !== "Escape" || e.isPropagationStopped()) return;
            // Keys from a select or menu portalled out of this panel belong to that layer.
            if (!(e.target instanceof Node) || !e.currentTarget.contains(e.target)) return;
            e.preventDefault();
            // Escape closes this dialog only, never the screen behind it.
            e.stopPropagation();
            onClose();
          }}
          className={cn(
            "fixed top-1/2 left-1/2 z-50 flex max-h-[85vh] -translate-x-1/2 -translate-y-1/2 flex-col rounded-dialog border border-border-strong bg-popover text-popover-foreground shadow-popover outline-none data-[state=open]:animate-pop-in",
            widthClass,
          )}
        >
          <div className="flex items-center gap-3 px-5 pt-4 pb-3">
            {leading}
            <DialogPrimitive.Title className="min-w-0 flex-1 text-title font-semibold wrap-anywhere text-foreground">{title}</DialogPrimitive.Title>
            <DialogPrimitive.Close
              aria-label={t("common.closeNamed", { name: title })}
              className="flex size-7 shrink-0 items-center justify-center rounded-full text-faint transition-colors hover:bg-highlight hover:text-foreground"
            >
              <X className="size-4" />
            </DialogPrimitive.Close>
          </div>

          {header && <div className="px-5 pb-3">{header}</div>}
          <div ref={scrollRef} className={dialogScroll}>{children}</div>

          {footer && (
            <div className={cn("flex items-center justify-between px-5 pb-4", footerClass)}>{footer}</div>
          )}
        </DialogPanel>
      </DialogPrimitive.Portal>
    </DialogPrimitive.Root>
  );
}
