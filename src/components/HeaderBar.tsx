import type { ReactNode } from "react";
import { platform } from "../utils/platform";
import { windowDragProps } from "../utils/windowDrag";
import { WindowControls } from "./WindowControls";

interface HeaderBarProps {
  /** Title slot: the screen name, or back button and title. */
  title?: ReactNode;
  /** Search field, placed before the actions. */
  search?: ReactNode;
  /** Primary actions: the few controls that stay visible. */
  actions?: ReactNode;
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
  search,
  actions,
  overflow,
  tone = "default",
  transparent = false,
}: HeaderBarProps) {
  return (
    <header
      {...windowDragProps}
      style={{ paddingRight: platform === "windows" ? 0 : undefined }}
      className={`sticky top-0 z-20 flex h-[52px] shrink-0 items-center gap-3 px-5 ${
        transparent ? "bg-transparent" : "border-b border-border bg-[var(--header-glass)] backdrop-blur-xl"
      }`}
    >
      {/* Beside a search field the title keeps its full width and the field gives way. */}
      <div className={`flex min-w-0 grow items-center gap-2.5 ${search ? "shrink-0" : ""}`}>
        {title}
      </div>
      {search && <div className="flex w-[220px] min-w-[96px] items-center">{search}</div>}
      {(actions || overflow) && (
        <div className="flex shrink-0 items-center gap-1.5">
          {actions}
          {overflow}
        </div>
      )}
      <WindowControls tone={tone} />
    </header>
  );
}
