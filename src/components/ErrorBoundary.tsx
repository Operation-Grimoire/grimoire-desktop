import { reportCrash } from "../api/system";
import { Component, type ReactNode } from "react";
import { Button } from "@/components/ui/button";
import { t } from "../i18n";
import { AppLogo } from "./AppLogo";
import { WindowDragBar } from "./WindowControls";

interface State {
  error: Error | null;
}

export class ErrorBoundary extends Component<{ children: ReactNode }, State> {
  state: State = { error: null };

  static getDerivedStateFromError(error: unknown): State {
    return { error: error instanceof Error ? error : new Error(String(error ?? "Unknown interface error")) };
  }

  componentDidCatch(error: Error) {
    reportCrash(error);
  }

  render() {
    if (!this.state.error) return this.props.children;
    return (
      <div className="flex h-full flex-col bg-background text-foreground">
        <WindowDragBar />
        <div className="flex flex-1 flex-col items-center justify-center p-8 text-center">
          <AppLogo size="lg" className="mb-4" />
          <h1 className="text-title font-semibold">{t("error.title")}</h1>
          <p className="mt-1 max-w-[480px] text-body text-muted-foreground select-text">
            {this.state.error.message || t("error.unexpected")}
          </p>
          <Button variant="primary" className="mt-4" onClick={() => window.location.reload()}>
            {t("error.reload")}
          </Button>
        </div>
      </div>
    );
  }
}
