import type { ReactNode } from "react";
import { cn } from "@/lib/utils";
import {
  Select,
  SelectContent,
  SelectGroup,
  SelectItem,
  SelectLabel,
  SelectSeparator,
  SelectTrigger,
  SelectValue,
} from "@/components/ui/select";

export interface SelectOption {
  value: string;
  label: ReactNode;
  /** Language of the label, for options written in their own language. */
  lang?: string;
}

export interface SelectOptionGroup {
  /** Heading shown above the group; omit for an unlabelled group. */
  label?: string;
  options: SelectOption[];
}

/** Radix Select refuses "" as an item value; this stands in for it inside the popup. */
const EMPTY = "\u0000none";
const toItem = (value: string) => (value === "" ? EMPTY : value);
const fromItem = (value: string) => (value === EMPTY ? "" : value);

/**
 * A themed drop-down for a fixed list of values: the drop-in replacement for a native
 * `<select>`, which renders as an unthemed OS popup in WebView2 and WebKitGTK. Values are
 * strings; "" is allowed.
 */
export function OptionSelect({
  label,
  value,
  onChange,
  options,
  groups,
  size = "md",
  disabled,
  className,
  contentClassName,
}: {
  /** Accessible name of the control. */
  label: string;
  value: string;
  onChange: (value: string) => void;
  options?: SelectOption[];
  groups?: SelectOptionGroup[];
  size?: "sm" | "md";
  disabled?: boolean;
  className?: string;
  contentClassName?: string;
}) {
  const sections: SelectOptionGroup[] = groups ?? [{ options: options ?? [] }];
  return (
    <Select value={toItem(value)} onValueChange={(next) => onChange(fromItem(next))} disabled={disabled}>
      <SelectTrigger aria-label={label} size={size} className={cn("max-w-[240px] min-w-0", className)}>
        <SelectValue />
      </SelectTrigger>
      <SelectContent className={cn("max-w-[320px]", contentClassName)}>
        {sections.map((group, i) => (
          <SelectGroup key={group.label ?? i}>
            {i > 0 && <SelectSeparator />}
            {group.label && <SelectLabel>{group.label}</SelectLabel>}
            {group.options.map((option) => (
              <SelectItem key={option.value} value={toItem(option.value)} lang={option.lang}>
                {option.label}
              </SelectItem>
            ))}
          </SelectGroup>
        ))}
      </SelectContent>
    </Select>
  );
}
