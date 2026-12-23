import { Switch } from "@/components/ui/switch";

/** An on/off switch with no visible text; kept as the app-wide API over the Radix Switch. */
export function ToggleSwitch({
  id,
  checked,
  onChange,
  label,
  disabled,
}: {
  id?: string;
  checked: boolean;
  onChange: (checked: boolean) => void;
  /** Accessible name; the switch itself has no visible text. */
  label: string;
  disabled?: boolean;
}) {
  return <Switch aria-label={label} checked={checked} onCheckedChange={onChange} disabled={disabled} id={id} />;
}
