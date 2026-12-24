import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, type ReactNode } from "react";
import { createPortal } from "react-dom";
import { AlertCircle, CheckCircle2, Info, X } from "lucide-react";
import { Button } from "@/components/ui/button";
import { t } from "../i18n";

export type ToastTone = "success" | "info" | "error";

interface ToastItem {
  id: number;
  message: string;
  tone: ToastTone;
  action?: ToastAction;
}

/** A button in the message, such as Undo. Using it closes the message. */
export interface ToastAction {
  label: string;
  onClick: () => void;
}

interface ToastContextValue {
  showToast: (message: string, tone?: ToastTone, durationMs?: number, action?: ToastAction) => void;
  /** Where every message sits. */
  area: HTMLElement | null;
}

/** One message card. A dialog above the page turns the page's pointer events off; a card takes them back. */
export const toastCard =
  "pointer-events-auto max-w-full rounded-surface border border-border-strong bg-popover text-body text-foreground shadow-popover animate-modal-enter";

const ToastContext = createContext<ToastContextValue>({
  showToast: () => {},
  area: null,
});

export function useToast() {
  return useContext(ToastContext);
}

/** A message that stays until it is dealt with, in the same place as the ones that go away by themselves. */
export function ToastSlot({ children }: { children: ReactNode }) {
  const { area } = useContext(ToastContext);
  return area && createPortal(children, area);
}

export function ToastProvider({ children }: { children: ReactNode }) {
  const [toasts, setToasts] = useState<ToastItem[]>([]);
  const [area, setArea] = useState<HTMLElement | null>(null);
  const nextId = useRef(1);
  const timers = useRef(new Map<number, number>());

  const dismiss = useCallback((id: number) => {
    const timer = timers.current.get(id);
    if (timer != null) {
      window.clearTimeout(timer);
      timers.current.delete(id);
    }
    setToasts((prev) => prev.filter((item) => item.id !== id));
  }, []);

  const showToast = useCallback(
    (message: string, tone: ToastTone = "info", durationMs = 3400, action?: ToastAction) => {
      const trimmed = message.trim();
      if (!trimmed) return;
      const id = nextId.current++;
      setToasts((prev) => [...prev.slice(-2), { id, message: trimmed, tone, action }]);
      const timer = window.setTimeout(() => {
        timers.current.delete(id);
        setToasts((prev) => prev.filter((item) => item.id !== id));
      }, durationMs);
      timers.current.set(id, timer);
    },
    [],
  );

  useEffect(() => {
    return () => {
      for (const timer of timers.current.values()) {
        window.clearTimeout(timer);
      }
      timers.current.clear();
    };
  }, []);

  const contextValue = useMemo(() => ({ showToast, area }), [showToast, area]);

  return (
    <ToastContext.Provider value={contextValue}>
      {children}
      {/* Above every dialog, so an error is never hidden behind the one it happened in. */}
      <div
        ref={setArea}
        data-toast-area
        aria-live="polite"
        aria-atomic="false"
        className="pointer-events-none fixed end-5 bottom-4 z-[55] flex w-[420px] max-w-[calc(100vw-40px)] flex-col items-end gap-2"
      >
        {toasts.map((toast) => {
          const Icon =
            toast.tone === "success"
              ? CheckCircle2
              : toast.tone === "error"
                ? AlertCircle
                : Info;
          return (
            <div
              key={toast.id}
              role={toast.tone === "error" ? "alert" : "status"}
              className={`${toastCard} flex items-center gap-2.5 py-2 ps-3 pe-1.5`}
            >
              <Icon
                className={`size-4 shrink-0 ${
                  toast.tone === "success" ? "text-accent" : toast.tone === "error" ? "text-destructive" : "text-muted-foreground"
                }`}
              />
              <span className="min-w-0 flex-1 wrap-anywhere select-text">{toast.message}</span>
              {toast.action && (
                <Button
                  variant="ghost"
                  size="sm"
                  className="text-accent"
                  onClick={() => {
                    dismiss(toast.id);
                    toast.action?.onClick();
                  }}
                >
                  {toast.action.label}
                </Button>
              )}
              <Button
                variant="ghost"
                size="icon-sm"
                aria-label={t("controls.dismissNotification")}
                onClick={() => dismiss(toast.id)}
              >
                <X />
              </Button>
            </div>
          );
        })}
      </div>
    </ToastContext.Provider>
  );
}
