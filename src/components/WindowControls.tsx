import { createContext, useContext, useEffect, useState, type ReactNode } from "react";
import { getCurrentWindow } from "@tauri-apps/api/window";
import { t } from "../i18n";
import { platform, type Platform } from "../utils/platform";
import { toggleWindowMaximize, windowDragProps } from "../utils/windowDrag";

function useWindowFlag(query: "isFullscreen" | "isMaximized", enabled = true) {
  const [value, setValue] = useState(false);
  useEffect(() => {
    if (!enabled) return;
    const win = getCurrentWindow();
    let active = true;
    let revision = 0;
    const refresh = () => {
      const current = ++revision;
      win[query]().then((next) => {
        if (active && current === revision) setValue(next);
      }).catch(() => {});
    };
    const unlisten = win.onResized(refresh);
    refresh();
    return () => {
      active = false;
      unlisten.then((fn) => fn()).catch(() => {});
    };
  }, [query, enabled]);
  return value;
}

/**
 * Height of the dedicated macOS top titlebar strip (Slack / VS Code style).
 * Matches `traffic_light_position = (12, 18)` in `src-tauri/src/lib.rs`, which centers the
 * 14pt native traffic lights at 15.75pt inside this 32px strip.
 */
export const MAC_TITLEBAR_HEIGHT = 32;

const TrafficLights = createContext(platform === "macos");

export function WindowFrame({ children }: { children: ReactNode }) {
  const fullscreen = useWindowFlag("isFullscreen", platform === "macos");
  return <TrafficLights.Provider value={platform === "macos" && !fullscreen}>{children}</TrafficLights.Provider>;
}

export function useTrafficLights() {
  return useContext(TrafficLights);
}

/**
 * Slim full-width macOS top bar rendered above both the Sidebar and main content / Reader.
 * Collapses to 0px automatically in macOS fullscreen and renders nothing on Windows / Linux.
 */
export function MacTitleBar({
  surface,
  borderColor,
}: {
  /** Override surface background (e.g. Reader theme bg); defaults to the shell sidebar surface. */
  surface?: string;
  /** Override bottom hairline color; defaults to `--border-hairline`. */
  borderColor?: string;
}) {
  const lights = useTrafficLights();
  if (!lights) return null;
  return (
    <div
      data-mac-titlebar="true"
      {...windowDragProps}
      className="h-[32px] w-full shrink-0 select-none transition-colors duration-150"
      style={{
        backgroundColor: surface ?? "var(--bg-sidebar)",
        borderBottom: `1px solid ${borderColor ?? "var(--border-hairline)"}`,
      }}
    />
  );
}

export function WindowDragBar() {
  if (platform === "macos") {
    return <MacTitleBar />;
  }
  return (
    <div
      {...windowDragProps}
      className="flex h-[52px] shrink-0 items-center justify-end"
      style={{ paddingInlineEnd: platform === "linux" ? 12 : 0 }}
    >
      <WindowControls />
    </div>
  );
}

const icons = {
  minimize: "M1 6.5h10",
  maximize: "M1.5 1.5h9v9h-9z",
  restore: "M1.5 3.5h7v7h-7z M3.5 3.5v-2h7v7h-2",
  close: "M1.5 1.5l9 9m0-9-9 9",
};

export function WindowControls({ tone }: { tone?: "default" | "light" | "dark" }) {
  const maximized = useWindowFlag("isMaximized", platform !== "macos");
  return <CaptionButtons system={platform} maximized={maximized} tone={tone} />;
}

export function CaptionButtons({ system, maximized, tone }: {
  system: Platform;
  maximized: boolean;
  tone?: "default" | "light" | "dark";
}) {
  if (system === "macos") return null;

  const windows = system === "windows";
  const color = tone === "light" ? "text-white/85" : tone === "dark" ? "text-black/75" : "text-foreground";
  const hover = tone === "light" ? "hover:bg-white/10" : tone === "dark" ? "hover:bg-black/10" : "hover:bg-[var(--row-hover)]";
  const buttons = [
    ["minimize", t("controls.minimize"), () => getCurrentWindow().minimize()],
    [
      maximized ? "restore" : "maximize",
      t(maximized ? "controls.restore" : "controls.maximize"),
      () => void toggleWindowMaximize().catch(() => {}),
    ],
    ["close", t("common.close"), () => getCurrentWindow().close()],
  ] as const;

  return (
    // At the end of the header, so the window's far corner: the right one, or the left one in Arabic, with close outermost.
    <div className={`flex shrink-0 ${windows ? "self-start" : "gap-2"} ${color}`}>
      {buttons.map(([icon, label, action]) => (
        <button
          key={icon === "restore" ? "maximize" : icon}
          type="button"
          aria-label={label}
          title={label}
          onClick={action}
          className={`flex items-center justify-center transition-colors duration-75 ${
            windows ? "h-8 w-11" : "size-7 rounded-full bg-current/5"
          } ${icon !== "close" ? hover : windows ? "hover:bg-[#c42b1c] hover:text-white" : "hover:bg-red-500/20"}`}
        >
          <svg aria-hidden="true" width="12" height="12" viewBox="0 0 12 12" fill="none" stroke="currentColor" strokeWidth={windows ? 1 : 1.5}>
            <path d={icons[icon]} />
          </svg>
        </button>
      ))}
    </div>
  );
}
