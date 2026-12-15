import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState, type ReactNode } from "react";
import { AlertCircle, CheckCircle2, Info, X } from "lucide-react";
import { t } from "../i18n";

export type ToastTone = "success" | "info" | "error";

interface ToastItem {
  id: number;
  message: string;
  tone: ToastTone;
}

interface ToastContextValue {
  showToast: (message: string, tone?: ToastTone, durationMs?: number) => void;
}

const ToastContext = createContext<ToastContextValue>({
  showToast: () => {},
});

export function useToast() {
  return useContext(ToastContext);
}

export function ToastProvider({ children }: { children: ReactNode }) {
  const [toasts, setToasts] = useState<ToastItem[]>([]);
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
    (message: string, tone: ToastTone = "info", durationMs = 3400) => {
      const trimmed = message.trim();
      if (!trimmed) return;
      const id = nextId.current++;
      setToasts((prev) => [...prev.slice(-2), { id, message: trimmed, tone }]);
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

  const contextValue = useMemo(() => ({ showToast }), [showToast]);

  return (
    <ToastContext.Provider value={contextValue}>
      {children}
      <div
        aria-live="polite"
        aria-atomic="false"
        className="pointer-events-none fixed bottom-4 right-5 z-50 flex flex-col items-end gap-2"
      >
        {toasts.map((toast) => {
          const Icon =
            toast.tone === "success"
              ? CheckCircle2
              : toast.tone === "error"
                ? AlertCircle
                : Info;
          const toneClass =
            toast.tone === "success"
              ? "text-[var(--accent)]"
              : toast.tone === "error"
                ? "text-[var(--danger)]"
                : "text-[var(--text-secondary)]";
          const borderClass =
            toast.tone === "error"
              ? "border-[var(--danger)]/40"
              : "border-[var(--border-strong)]";
          return (
            <div
              key={toast.id}
              role={toast.tone === "error" ? "alert" : "status"}
              className={`pointer-events-auto flex max-w-[380px] items-center gap-2.5 rounded-xl border ${borderClass} bg-[var(--bg-elevated)] px-3.5 py-2.5 text-[12.5px] text-[var(--text-primary)] shadow-2xl animate-modal-enter`}
            >
              <Icon className={`h-4 w-4 shrink-0 ${toneClass}`} />
              <span className="min-w-0 flex-1 select-text break-words leading-snug">{toast.message}</span>
              <button
                type="button"
                aria-label={t("controls.dismissNotification")}
                onClick={() => dismiss(toast.id)}
                className="flex h-5 w-5 shrink-0 items-center justify-center rounded-full text-[var(--text-muted)] transition-colors hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)]"
              >
                <X className="h-3 w-3" />
              </button>
            </div>
          );
        })}
      </div>
    </ToastContext.Provider>
  );
}
