import type { ReactNode } from "react";
import { ChevronRight } from "lucide-react";
import { cn } from "@/lib/utils";

/** A line that shows or hides what is under it. The chevron stands in for the native marker, which Linux draws as an emoji. */
export function Disclosure({
  summary,
  open,
  className,
  children,
}: {
  summary: ReactNode;
  /** Open at first. */
  open?: boolean;
  className?: string;
  children: ReactNode;
}) {
  return (
    <details open={open} className={cn("group/details", className)}>
      <summary className="flex cursor-default list-none items-center gap-1.5 rounded-control font-medium hover:text-foreground [&::-webkit-details-marker]:hidden">
        <ChevronRight
          aria-hidden
          className="size-3.5 shrink-0 text-faint transition-transform group-open/details:rotate-90 rtl:not-group-open/details:-scale-x-100"
        />
        <span className="min-w-0 truncate">{summary}</span>
      </summary>
      {children}
    </details>
  );
}
