import type { ComponentProps } from "react";
import * as DialogPrimitive from "@radix-ui/react-dialog";
import { X } from "lucide-react";
import { keepOpenForToast, useReturnFocus } from "@/components/ui/return-focus";
import { useI18n } from "@/i18n";
import { cn } from "@/lib/utils";

/**
 * Shared overlay for dialogs, alert dialogs and sheets. It covers the custom title
 * bar too, so no `data-tauri-drag-region` underneath can start a window drag
 * while a modal is open.
 */
export const overlayClass = "fixed inset-0 z-50 bg-overlay data-[state=open]:animate-fade-in";

export const dialogSurfaceClass =
  "fixed top-1/2 left-1/2 z-50 flex max-h-[calc(100vh-48px)] w-[460px] max-w-[calc(100vw-32px)] -translate-x-1/2 -translate-y-1/2 flex-col gap-4 overflow-y-auto rounded-dialog border border-border-strong bg-popover p-5 text-body text-popover-foreground shadow-popover outline-none data-[state=open]:animate-pop-in";

export function Dialog(props: ComponentProps<typeof DialogPrimitive.Root>) {
  return <DialogPrimitive.Root data-slot="dialog" {...props} />;
}

export function DialogTrigger(props: ComponentProps<typeof DialogPrimitive.Trigger>) {
  return <DialogPrimitive.Trigger data-slot="dialog-trigger" {...props} />;
}

export function DialogPortal(props: ComponentProps<typeof DialogPrimitive.Portal>) {
  return <DialogPrimitive.Portal data-slot="dialog-portal" {...props} />;
}

export function DialogClose(props: ComponentProps<typeof DialogPrimitive.Close>) {
  return <DialogPrimitive.Close data-slot="dialog-close" {...props} />;
}

export function DialogOverlay({ className, ...props }: ComponentProps<typeof DialogPrimitive.Overlay>) {
  return <DialogPrimitive.Overlay data-slot="dialog-overlay" className={cn(overlayClass, className)} {...props} />;
}

/** The dialog element of every modal. It mounts with the dialog, so it knows what to give the focus back to. */
export function DialogPanel(props: Omit<ComponentProps<typeof DialogPrimitive.Content>, "ref">) {
  const { layerRef, onCloseAutoFocus } = useReturnFocus();
  return (
    <DialogPrimitive.Content
      ref={layerRef}
      onCloseAutoFocus={onCloseAutoFocus}
      onInteractOutside={keepOpenForToast}
      {...props}
    />
  );
}

export function DialogContent({
  className,
  children,
  showCloseButton = true,
  ...props
}: Omit<ComponentProps<typeof DialogPrimitive.Content>, "ref"> & { showCloseButton?: boolean }) {
  const { t } = useI18n();
  return (
    <DialogPortal>
      <DialogOverlay />
      <DialogPanel data-slot="dialog-content" className={cn(dialogSurfaceClass, className)} {...props}>
        {children}
        {showCloseButton && (
          <DialogPrimitive.Close
            data-slot="dialog-close"
            aria-label={t("common.close")}
            className="absolute end-3 top-3 flex size-7 cursor-default items-center justify-center rounded-control text-faint transition-colors hover:bg-highlight hover:text-foreground"
          >
            <X className="size-4" />
          </DialogPrimitive.Close>
        )}
      </DialogPanel>
    </DialogPortal>
  );
}

export function DialogHeader({ className, ...props }: ComponentProps<"div">) {
  return <div data-slot="dialog-header" className={cn("flex flex-col gap-1 pe-8 text-start", className)} {...props} />;
}

export function DialogFooter({ className, ...props }: ComponentProps<"div">) {
  return (
    <div
      data-slot="dialog-footer"
      className={cn("flex flex-col-reverse gap-2 sm:flex-row sm:justify-end", className)}
      {...props}
    />
  );
}

export function DialogTitle({ className, ...props }: ComponentProps<typeof DialogPrimitive.Title>) {
  return (
    <DialogPrimitive.Title
      data-slot="dialog-title"
      className={cn("text-title font-semibold text-foreground", className)}
      {...props}
    />
  );
}

export function DialogDescription({ className, ...props }: ComponentProps<typeof DialogPrimitive.Description>) {
  return (
    <DialogPrimitive.Description
      data-slot="dialog-description"
      className={cn("text-meta text-muted-foreground", className)}
      {...props}
    />
  );
}
