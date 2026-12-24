import {
  AlertDialog,
  AlertDialogAction,
  AlertDialogCancel,
  AlertDialogContent,
  AlertDialogDescription,
  AlertDialogFooter,
  AlertDialogTitle,
} from "@/components/ui/alert-dialog";
import { Button } from "@/components/ui/button";
import { useI18n } from "../i18n";

/**
 * Modal confirmation on Radix AlertDialog: focus starts on Cancel, Tab stays inside, Escape
 * cancels, and focus returns to whatever opened it. Render it only while open.
 */
export function ConfirmDialog({
  title,
  message,
  confirmLabel,
  cancelLabel,
  onConfirm,
  onCancel,
  tone = "danger",
  extraAction,
}: {
  title: string;
  message: string;
  confirmLabel: string;
  /** For an action that is itself a cancellation, where "Cancel" would name both choices. */
  cancelLabel?: string;
  onConfirm: () => void;
  onCancel: () => void;
  /** Destructive actions use the danger colour; safe confirmations use the accent. */
  tone?: "danger" | "accent";
  /** A third, quieter choice shown on the start side, e.g. "Skip this version". */
  extraAction?: { label: string; onClick: () => void };
}) {
  const { t } = useI18n();
  return (
    <AlertDialog open onOpenChange={(open) => !open && onCancel()}>
      <AlertDialogContent className="w-[380px] gap-0" onEscapeKeyDown={(e) => e.stopPropagation()}>
        <AlertDialogTitle>{title}</AlertDialogTitle>
        <AlertDialogDescription className="mt-1.5 whitespace-pre-line text-body">{message}</AlertDialogDescription>
        <AlertDialogFooter className="mt-5 flex-row items-center justify-end">
          {extraAction && (
            <Button variant="ghost" className="me-auto" onClick={extraAction.onClick}>
              {extraAction.label}
            </Button>
          )}
          {/* AlertDialog closes itself on Cancel; onOpenChange reports it as a cancel. */}
          <AlertDialogCancel>{cancelLabel ?? t("common.cancel")}</AlertDialogCancel>
          <AlertDialogAction
            destructive={tone === "danger"}
            onClick={(e) => {
              // The caller decides when to unmount; keep Radix from reporting this as a cancel too.
              e.preventDefault();
              onConfirm();
            }}
          >
            {confirmLabel}
          </AlertDialogAction>
        </AlertDialogFooter>
      </AlertDialogContent>
    </AlertDialog>
  );
}
