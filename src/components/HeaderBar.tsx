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
 *
 * Only the first four slots give way when the window is narrow. They share one box that shrinks and
 * clips, so nothing in it can push minimize, maximize and close out of the window. Screens fold
 * their own actions with `@max-[…]/header:` before anything has to be clipped.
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
      style={{ paddingInlineEnd: platform === "windows" ? 0 : undefined }}
      className={`sticky top-0 z-20 flex h-[52px] shrink-0 items-center gap-3 px-5 ${
        transparent ? "bg-transparent" : "border-b border-border bg-[var(--header-glass)] backdrop-blur-xl"
      }`}
    >
      {/* The 4px inset keeps focus rings at either end inside the clip. */}
      <div className="@container/header -mx-1 flex min-w-0 flex-1 items-center gap-3 self-stretch overflow-x-clip px-1">
        {/* The search field grows from 96px into the free space, so the title only truncates once the
            field is at its smallest. A shrinking field would take a fraction of a pixel from the title
            too, which is enough to cut it off. */}
        <div className="flex min-w-0 grow items-center gap-2.5 [&>h1]:truncate">{title}</div>
        {search && <div className="flex max-w-[220px] shrink-0 grow-[999] basis-[96px] items-center">{search}</div>}
        {(actions || overflow) && (
          <div className="flex shrink-0 items-center gap-1.5">
            {actions}
            {overflow}
          </div>
        )}
      </div>
      <WindowControls tone={tone} />
    </header>
  );
}
