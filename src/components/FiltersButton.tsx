import { SlidersHorizontal } from "lucide-react";
import { Button, type ButtonProps } from "@/components/ui/button";
import { cn } from "@/lib/utils";
import { formatCount } from "../utils/format";

/**
 * Opens a screen's filters. How many are on takes the icon's place, so turning one on never moves
 * the controls beside it.
 */
export function FiltersButton({
  label,
  count,
  labelClassName,
  className,
  ...props
}: Omit<ButtonProps, "variant" | "size" | "children"> & {
  label: string;
  /** Filters that are on. */
  count: number;
  /** Hides the label where the header is narrow. */
  labelClassName?: string;
}) {
  return (
    <Button
      variant="control"
      aria-label={count > 0 ? `${label}: ${formatCount(count)}` : label}
      className={cn(count > 0 && "border-accent/50 bg-accent-soft text-accent hover:border-accent/50 hover:bg-accent-soft", className)}
      {...props}
    >
      <span aria-hidden className="flex size-4 items-center justify-center">
        {count > 0 ? (
          <span className="flex size-4 shrink-0 items-center justify-center rounded-full bg-accent text-caption font-semibold text-accent-foreground tabular-nums">
            {formatCount(count)}
          </span>
        ) : (
          <SlidersHorizontal />
        )}
      </span>
      <span className={labelClassName}>{label}</span>
    </Button>
  );
}
