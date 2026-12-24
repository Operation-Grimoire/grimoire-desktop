import type { ReactNode } from "react";

/**
 * The row of tabs, filters and search above a `pageColumn`. The padding on the right is the scrollbar's
 * width, which `pageScroll` always keeps on that side, so the two line up exactly. The space below keeps
 * scrolled content off the controls.
 */
export function PageToolbar({ children }: { children: ReactNode }) {
  return (
    <div data-page-toolbar className="shrink-0 pr-[7px]">
      <div className="mx-auto flex w-full max-w-[960px] flex-wrap items-center gap-2 px-6 pt-3 pb-2">{children}</div>
    </div>
  );
}
