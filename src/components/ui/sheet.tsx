import type { ComponentProps } from "react";
import * as DialogPrimitive from "@radix-ui/react-dialog";
import { cva } from "class-variance-authority";
import { X } from "lucide-react";
import { overlayClass } from "@/components/ui/dialog";
import { useI18n } from "@/i18n";
import { cn } from "@/lib/utils";

/**
 * A side panel. `start` / `end` follow the reading direction, so an `end` sheet
 * opens from the right in English and from the left in Arabic.
 */
const sheetVariants = cva(
  "fixed z-50 flex flex-col gap-4 bg-popover text-body text-popover-foreground shadow-popover outline-none data-[state=open]:animate-sheet-in",
  {
    variants: {
      side: {
        start:
          "inset-y-0 start-0 h-full w-[380px] max-w-[calc(100vw-48px)] border-e border-border-strong [--sheet-from-x:-100%] rtl:[--sheet-from-x:100%]",
        end: "inset-y-0 end-0 h-full w-[380px] max-w-[calc(100vw-48px)] border-s border-border-strong [--sheet-from-x:100%] rtl:[--sheet-from-x:-100%]",
        top: "inset-x-0 top-0 h-auto max-h-[80vh] border-b border-border-strong [--sheet-from-y:-100%]",
        bottom: "inset-x-0 bottom-0 h-auto max-h-[80vh] border-t border-border-strong [--sheet-from-y:100%]",
      },
    },
    defaultVariants: { side: "end" },
  },
);

export function Sheet(props: ComponentProps<typeof DialogPrimitive.Root>) {
  return <DialogPrimitive.Root data-slot="sheet" {...props} />;
}

export function SheetTrigger(props: ComponentProps<typeof DialogPrimitive.Trigger>) {
  return <DialogPrimitive.Trigger data-slot="sheet-trigger" {...props} />;
}

export function SheetClose(props: ComponentProps<typeof DialogPrimitive.Close>) {
  return <DialogPrimitive.Close data-slot="sheet-close" {...props} />;
}

export function SheetContent({
  className,
  children,
  side = "end",
  showCloseButton = true,
  ...props
}: ComponentProps<typeof DialogPrimitive.Content> & {
  side?: "start" | "end" | "top" | "bottom";
  showCloseButton?: boolean;
}) {
  const { t } = useI18n();
  return (
    <DialogPrimitive.Portal>
      <DialogPrimitive.Overlay data-slot="sheet-overlay" className={overlayClass} />
      <DialogPrimitive.Content data-slot="sheet-content" className={cn(sheetVariants({ side }), className)} {...props}>
        {children}
        {showCloseButton && (
          <DialogPrimitive.Close
            data-slot="sheet-close"
            aria-label={t("common.close")}
            className="absolute end-3 top-3 flex size-7 cursor-default items-center justify-center rounded-control text-faint transition-colors hover:bg-highlight hover:text-foreground"
          >
            <X className="size-4" />
          </DialogPrimitive.Close>
        )}
      </DialogPrimitive.Content>
    </DialogPrimitive.Portal>
  );
}

export function SheetHeader({ className, ...props }: ComponentProps<"div">) {
  return (
    <div
      data-slot="sheet-header"
      className={cn("flex flex-col gap-1 border-b border-border p-4 pe-12 text-start", className)}
      {...props}
    />
  );
}

export function SheetFooter({ className, ...props }: ComponentProps<"div">) {
  return (
    <div
      data-slot="sheet-footer"
      className={cn("mt-auto flex justify-end gap-2 border-t border-border p-4", className)}
      {...props}
    />
  );
}

export function SheetTitle({ className, ...props }: ComponentProps<typeof DialogPrimitive.Title>) {
  return (
    <DialogPrimitive.Title
      data-slot="sheet-title"
      className={cn("text-title font-semibold text-foreground", className)}
      {...props}
    />
  );
}

export function SheetDescription({ className, ...props }: ComponentProps<typeof DialogPrimitive.Description>) {
  return (
    <DialogPrimitive.Description
      data-slot="sheet-description"
      className={cn("text-meta text-muted-foreground", className)}
      {...props}
    />
  );
}
