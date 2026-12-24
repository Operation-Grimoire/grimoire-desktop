import { reportCrash } from "./api/system";
import React from "react";
import ReactDOM from "react-dom/client";
import "@fontsource-variable/inter";
import "@fontsource-variable/newsreader";
import "@fontsource-variable/jetbrains-mono";
import App from "./App";
import { ErrorBoundary } from "./components/ErrorBoundary";
import { ToastProvider } from "./components/Toast";
import { I18nProvider, initI18n } from "./i18n";
import { readDesktopPrefs } from "./utils/desktopPrefs";
import { applyTheme, isDark, readStartupTheme } from "./utils/startupTheme";
import "./index.css";

window.addEventListener("error", (event) => reportCrash(event.error));
window.addEventListener("unhandledrejection", (event) => reportCrash(event.reason));

// The first frame, and any error screen, already has the theme the window closed with.
const theme = readStartupTheme();
applyTheme(
  isDark(theme.themeMode, window.matchMedia("(prefers-color-scheme: dark)").matches),
  theme.colorTheme,
  readDesktopPrefs().amoledBlack,
);

// The saved language loads first so the first frame is already translated.
void initI18n().finally(() => {
  ReactDOM.createRoot(document.getElementById("root")!).render(
    <React.StrictMode>
      <I18nProvider>
        <ErrorBoundary>
          <ToastProvider>
            <App />
          </ToastProvider>
        </ErrorBoundary>
      </I18nProvider>
    </React.StrictMode>,
  );
});
