import type { ReactNode } from "react";
import type { LucideIcon } from "lucide-react";
import { Button } from "@/components/ui/button";

interface EmptyStateProps {
  icon: LucideIcon;
  title: string;
  /** Only when the title and the button do not already say what to do. */
  subtitle?: ReactNode;
  actionLabel?: string;
  onAction?: () => void;
  /** A second way out, quieter than the first. */
  secondary?: { label: string; onAction: () => void };
}

export function EmptyState({ icon: Icon, title, subtitle, actionLabel, onAction, secondary }: EmptyStateProps) {
  return (
    <div className="flex h-full min-h-[360px] flex-col items-center justify-center px-6 text-center">
      <Icon className="size-6 stroke-[1.6] text-faint" />
      <h2 className="mt-3 text-title font-semibold text-foreground">{title}</h2>
      {subtitle && <p className="mt-1 max-w-[380px] text-body wrap-anywhere text-muted-foreground">{subtitle}</p>}
      {actionLabel && onAction && (
        <div className="mt-4 flex flex-wrap justify-center gap-2">
          <Button variant="primary" onClick={onAction}>
            {actionLabel}
          </Button>
          {secondary && <Button onClick={secondary.onAction}>{secondary.label}</Button>}
        </div>
      )}
    </div>
  );
}
