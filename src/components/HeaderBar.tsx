import type { ReactNode } from "react";
import { getCurrentWindow } from "@tauri-apps/api/window";
import { platform } from "../utils/platform";
import { WindowControls, useTrafficLights } from "./WindowControls";

interface HeaderBarProps {
  /** Title slot: the screen name, or back button and title. Alias: `left`. */
  title?: ReactNode;
  /** @deprecated Use `title`. */
  left?: ReactNode;
  /** Search field, placed before the actions. */
  search?: ReactNode;
  /** Primary actions: the few controls that stay visible. Alias: `right`. */
  actions?: ReactNode;
  /** @deprecated Use `actions`. */
  right?: ReactNode;
  /** The `⋯` menu holding rare actions; always last before the window controls. */
  overflow?: ReactNode;
  tone?: "default" | "light" | "dark";
  transparent?: boolean;
}

/**
 * The 52px window header every screen shares, in fixed slots:
 * `title | search | primary actions | overflow | window controls`.
 * Empty space is a window drag region; controls are not.
 */
export function HeaderBar({
  title,
  left,
  search,
  actions,
  right,
  overflow,
  tone = "default",
  transparent = false,
}: HeaderBarProps) {
  const lights = useTrafficLights();
  const primary = actions ?? right;
  // App sets --header-start when the compact sidebar leaves the traffic lights over this bar.
  return (
    <header
      data-tauri-drag-region
      style={{ paddingInlineStart: "var(--header-start, 20px)", paddingRight: platform === "windows" ? 0 : undefined }}
      onDoubleClick={(e) => {
        if ((e.target as HTMLElement).closest("button, input, select, a, [role=combobox]")) return;
        getCurrentWindow().toggleMaximize().catch(() => {});
      }}
      className={`sticky top-0 z-20 flex h-[52px] shrink-0 items-center gap-3 px-5 ${lights ? "rtl:pe-[84px]" : ""} ${
        transparent ? "bg-transparent" : "border-b border-border bg-[var(--header-glass)] backdrop-blur-xl"
      }`}
    >
      <div data-tauri-drag-region className="flex min-w-0 flex-1 items-center gap-2.5">
        {title ?? left}
      </div>
      {search && <div className="flex shrink-0 items-center">{search}</div>}
      {(primary || overflow) && (
        <div className="flex shrink-0 items-center gap-1.5">
          {primary}
          {overflow}
        </div>
      )}
      <WindowControls tone={tone} />
    </header>
  );
}
