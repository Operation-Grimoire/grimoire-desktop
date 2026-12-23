import { useId, type ReactNode } from "react";
import { cn } from "@/lib/utils";
import { InfoTip } from "./InfoTip";
import { ToggleSwitch } from "./ToggleSwitch";

const row = "-mx-3 flex min-h-11 items-center justify-between gap-6 rounded-control px-3 py-1.5";

/** One Settings page: its title, then its rows or groups. */
export function SettingsPage({ title, hint, children }: { title: string; hint?: string; children: ReactNode }) {
  return (
    <section>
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

function RowText({ title, subtitle, hint }: { title: ReactNode; subtitle?: ReactNode; hint?: string }) {
  return (
    <div className="min-w-0">
      <div className="flex items-center gap-1 text-body font-medium text-foreground">
        {title}
        {hint && <InfoTip text={hint} />}
      </div>
      {subtitle && <div className="text-meta text-muted-foreground">{subtitle}</div>}
    </div>
  );
}

/** A settings row: title on the start side, its control on the end side. */
export function SettingRow({
  title,
  subtitle,
  hint,
  children,
}: {
  title: ReactNode;
  /** Current state only, e.g. a folder path. Explanations go in [hint]. */
  subtitle?: ReactNode;
  /** A longer explanation, shown in a tooltip beside the title. */
  hint?: string;
  children: ReactNode;
}) {
  return (
    <div className={row}>
      <RowText title={title} subtitle={subtitle} hint={hint} />
      <div className="flex shrink-0 items-center justify-end">{children}</div>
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
