import type { LucideIcon } from "lucide-react";
import { Button } from "@/components/ui/button";

interface EmptyStateProps {
  icon: LucideIcon;
  title: string;
  /** Only when the title and the button do not already say what to do. */
  subtitle?: string;
  actionLabel?: string;
  onAction?: () => void;
}

export function EmptyState({ icon: Icon, title, subtitle, actionLabel, onAction }: EmptyStateProps) {
  return (
    <div className="flex h-full min-h-[360px] flex-col items-center justify-center px-6 text-center">
      <Icon className="size-6 stroke-[1.6] text-faint" />
      <h2 className="mt-3 text-title font-semibold text-foreground">{title}</h2>
      {subtitle && <p className="mt-1 max-w-[380px] text-body text-muted-foreground">{subtitle}</p>}
      {actionLabel && onAction && (
        <Button variant="primary" className="mt-4" onClick={onAction}>
          {actionLabel}
        </Button>
      )}
    </div>
  );
}
