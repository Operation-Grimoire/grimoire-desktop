import { Component, type ErrorInfo, type ReactNode } from "react";
import { AlertCircle, RotateCw } from "lucide-react";
import { t } from "../i18n";
import { WindowControls } from "./WindowControls";

interface State {
  error: Error | null;
}

export class ErrorBoundary extends Component<{ children: ReactNode }, State> {
  state: State = { error: null };

  static getDerivedStateFromError(error: unknown): State {
    return { error: error instanceof Error ? error : new Error(String(error ?? "Unknown interface error")) };
  }

  componentDidCatch(error: Error, info: ErrorInfo) {
    console.error("Grimoire UI error:", error, info.componentStack);
  }

  render() {
    if (!this.state.error) return this.props.children;
    return (
      <div className="flex h-full flex-col bg-[var(--bg-canvas)] text-[var(--text-primary)]">
        <div
          data-tauri-drag-region
          className="flex h-[48px] shrink-0 items-center justify-end px-3"
        >
          <WindowControls />
        </div>
        <div className="flex flex-1 flex-col items-center justify-center p-8 text-center">
          <AlertCircle className="h-8 w-8 text-[var(--danger)]" />
          <h1 className="mt-3 text-[16px] font-semibold">{t("error.title")}</h1>
          <p className="mt-1.5 max-w-[480px] select-text text-[13px] text-[var(--text-secondary)]">
            {this.state.error.message || t("error.unexpected")}
          </p>
          <button
            type="button"
            onClick={() => window.location.reload()}
            className="mt-5 inline-flex h-9 items-center gap-2 rounded-full bg-[var(--accent)] px-4 text-[13px] font-medium text-[var(--accent-fg)] transition-opacity hover:opacity-90"
          >
            <RotateCw className="h-3.5 w-3.5" />
            {t("error.reload")}

          </button>
        </div>
      </div>
    );
  }
}
