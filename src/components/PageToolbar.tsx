import type { ReactNode } from "react";

/**
 * The row of tabs, filters and search above a `pageColumn`. The end padding is the scrollbar's
 * width, which `pageScroll` always reserves, so the two line up exactly.
 */
export function PageToolbar({ children }: { children: ReactNode }) {
  return (
    <div className="shrink-0 pe-[7px]">
      <div className="mx-auto flex w-full max-w-[960px] flex-wrap items-center gap-2 px-6 pt-3">{children}</div>
    </div>
  );
}
