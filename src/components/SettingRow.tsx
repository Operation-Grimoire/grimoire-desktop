import type { ReactNode } from "react";

/** A settings row: title and hint on the start side, its control aligned on the end side. */
export function SettingRow({
  title,
  subtitle,
  children,
}: {
  title: ReactNode;
  subtitle: ReactNode;
  children: ReactNode;
}) {
  return (
    <div className="grid grid-cols-[minmax(0,1fr)_auto] items-center gap-x-6 px-4 py-3">
      <div className="min-w-0">
        <div className="text-body font-medium text-foreground">{title}</div>
        <div className="mt-0.5 text-meta text-muted-foreground">{subtitle}</div>
      </div>
      <div className="flex shrink-0 items-center justify-end">{children}</div>
    </div>
  );
}
