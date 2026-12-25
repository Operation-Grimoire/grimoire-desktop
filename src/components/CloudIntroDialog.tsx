import { useEffect, useRef } from "react";
import * as DialogPrimitive from "@radix-ui/react-dialog";
import { BookOpen, CloudUpload, Library, type LucideIcon } from "lucide-react";
import { Button } from "@/components/ui/button";
import { DialogPanel, overlayClass } from "@/components/ui/dialog";
import { useI18n, type MessageKey } from "../i18n";
import { CloudIntroIllustration } from "./CloudIntroIllustration";

const BENEFITS: readonly { icon: LucideIcon; key: MessageKey }[] = [
  { icon: BookOpen, key: "cloud.introBenefitPlace" },
  { icon: Library, key: "cloud.introBenefitLibrary" },
  { icon: CloudUpload, key: "cloud.introBenefitLocker" },
];

export interface CloudIntroDialogProps {
  onSignIn: () => void;
  onDismiss: () => void;
  /** Called once when the dialog actually renders on screen to persist the one-time device mark. */
  onShown?: () => void;
  reducedMotion?: boolean;
}

/** Inner content of the Cloud Intro dialog, exported for direct SSR/layout testing. */
export function CloudIntroContent({
  onSignIn,
  onDismiss,
  reducedMotion = false,
}: Pick<CloudIntroDialogProps, "onSignIn" | "onDismiss" | "reducedMotion">) {
  const { t } = useI18n();
  return (
    <>
      <CloudIntroIllustration reducedMotion={reducedMotion} />

      <div className="flex flex-col gap-1 text-start">
        <DialogPrimitive.Title className="text-display font-semibold tracking-[-0.02em] text-foreground">
          {t("cloud.introTitle")}
        </DialogPrimitive.Title>
        <DialogPrimitive.Description className="text-body text-muted-foreground">
          {t("cloud.introSubtitle")}
        </DialogPrimitive.Description>
      </div>

      <ul className="flex flex-col gap-3">
        {BENEFITS.map(({ icon: Icon, key }) => (
          <li key={key} className="flex items-center gap-3.5">
            <span
              aria-hidden="true"
              className="flex size-9 shrink-0 items-center justify-center rounded-surface bg-accent-soft text-accent"
            >
              <Icon className="size-[18px]" />
            </span>
            <span className="min-w-0 flex-1 text-body text-foreground">
              {t(key)}
            </span>
          </li>
        ))}
      </ul>

      <div className="mt-1 flex flex-col gap-2">
        <Button variant="primary" size="lg" className="w-full" onClick={onSignIn}>
          {t("cloud.signIn")}
        </Button>
        <Button variant="secondary" size="lg" className="w-full" onClick={onDismiss}>
          {t("cloud.introNotNow")}
        </Button>
      </div>

      <p className="text-center text-meta text-muted-foreground">
        {t("cloud.introFindLater", {
          settings: t("settings.title"),
          account: t("cloud.title"),
        })}
      </p>
    </>
  );
}

/**
 * One-time centered desktop dialog introducing Grimoire Cloud on a quiet start.
 * Dismissing by Not now, Escape, outside click, or clicking Sign in ends the prompt for good.
 */
export function CloudIntroDialog({
  onSignIn,
  onDismiss,
  onShown,
  reducedMotion = false,
}: CloudIntroDialogProps) {
  const shownRef = useRef(false);

  useEffect(() => {
    if (shownRef.current) return;
    shownRef.current = true;
    onShown?.();
  }, [onShown]);

  return (
    <DialogPrimitive.Root open onOpenChange={(open) => !open && onDismiss()}>
      <DialogPrimitive.Portal>
        <DialogPrimitive.Overlay className={overlayClass} />
        <DialogPanel
          data-cloud-intro="true"
          // Focus the panel so an accidental Enter right as the dialog opens never triggers sign-in.
          onOpenAutoFocus={(e) => {
            e.preventDefault();
            (e.currentTarget as HTMLElement).focus();
          }}
          className="fixed top-1/2 left-1/2 z-50 flex max-h-[calc(100vh-32px)] w-[452px] max-w-[calc(100vw-32px)] -translate-x-1/2 -translate-y-1/2 flex-col gap-4 overflow-y-auto rounded-dialog border border-border-strong bg-popover p-6 text-body text-popover-foreground shadow-popover outline-none data-[state=open]:animate-pop-in"
        >
          <CloudIntroContent
            onSignIn={onSignIn}
            onDismiss={onDismiss}
            reducedMotion={reducedMotion}
          />
        </DialogPanel>
      </DialogPrimitive.Portal>
    </DialogPrimitive.Root>
  );
}
