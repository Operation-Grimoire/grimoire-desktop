import { useId, type ReactNode } from "react";
import { cn } from "@/lib/utils";
import { InfoTip } from "./InfoTip";
import { ToggleSwitch } from "./ToggleSwitch";

const row = "-mx-3 flex min-h-11 items-center justify-between gap-6 rounded-control px-3 py-1.5";

/** Lets a segmented control wider than the whole pane, as in longer languages, wrap its options. */
const wrapSegments =
  "[&_[data-slot=toggle-group]]:h-auto [&_[data-slot=toggle-group]]:flex-wrap [&_[data-slot=toggle-group-item]]:h-7";

/** One Settings page: its title, then its rows or groups. */
export function SettingsPage({ title, hint, children }: { title: string; hint?: string; children: ReactNode }) {
  return (
    <section className="@container/settings">
      <h2 className="flex items-center gap-1.5 text-display font-semibold tracking-[-0.02em] text-foreground">
        {title}
        {hint && <InfoTip text={hint} />}
      </h2>
      {children}
    </section>
  );
}

/** The rows of one settings topic, with a heading when the page has more than one. */
export function SettingGroup({
  title,
  action,
  children,
}: {
  title?: ReactNode;
  /** A control for the whole group, on the heading line. */
  action?: ReactNode;
  children: ReactNode;
}) {
  return (
    <div className="mt-8 first-of-type:mt-4">
      {(title || action) && (
        <div className="mb-1 flex min-h-8 items-center justify-between gap-3">
          <h3 className="text-title font-semibold text-foreground">{title}</h3>
          {action}
        </div>
      )}
      {children}
    </div>
  );
}

function RowText({
  title,
  subtitle,
  hint,
  leading,
  className,
}: {
  title: ReactNode;
  subtitle?: ReactNode;
  hint?: string;
  leading?: ReactNode;
  className?: string;
}) {
  return (
    <div className={cn("min-w-0", className, "flex items-center gap-3")}>
      {leading}
      <div className="min-w-0 flex-1">
        <div className="flex items-center gap-1 text-body font-medium text-foreground">
          {title}
          {hint && <InfoTip text={hint} />}
        </div>
        {subtitle && <div className="text-meta text-muted-foreground">{subtitle}</div>}
      </div>
    </div>
  );
}

/**
 * A settings row: title on the start side, its control on the end side. On a page too narrow for both,
 * every row puts its control below the title, so they still line up with each other.
 */
export function SettingRow({
  title,
  subtitle,
  hint,
  leading,
  children,
}: {
  title: ReactNode;
  /** Current state only, e.g. a folder path. Explanations go in [hint]. */
  subtitle?: ReactNode;
  /** A longer explanation, shown in a tooltip beside the title. */
  hint?: string;
  /** Shown before the title. */
  leading?: ReactNode;
  children: ReactNode;
}) {
  return (
    <div className={cn(row, "@max-[400px]/settings:flex-col @max-[400px]/settings:items-start @max-[400px]/settings:gap-1.5")}>
      <RowText title={title} subtitle={subtitle} hint={hint} leading={leading} className="min-w-32 grow basis-32 @max-[400px]/settings:basis-auto" />
      <div className={cn("flex max-w-full min-w-0 items-center", wrapSegments)}>{children}</div>
    </div>
  );
}

/** An on/off settings row: a click anywhere on it flips the switch. */
export function SwitchRow({
  title,
  subtitle,
  hint,
  checked,
  onChange,
  disabled,
}: {
  title: string;
  subtitle?: ReactNode;
  hint?: string;
  checked: boolean;
  onChange: (checked: boolean) => void;
  disabled?: boolean;
}) {
  const id = useId();
  return (
    // Named by id: the first control inside the label is the info button when there is a hint.
    <label htmlFor={id} className={cn(row, "transition-colors", !disabled && "hover:bg-highlight")}>
      <RowText title={title} subtitle={subtitle} hint={hint} />
      <ToggleSwitch id={id} label={title} checked={checked} onChange={onChange} disabled={disabled} />
    </label>
  );
}
