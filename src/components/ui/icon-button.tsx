import type { ReactNode } from "react";
import { Button, type ButtonProps } from "@/components/ui/button";
import { Tooltip, TooltipContent, TooltipTrigger } from "@/components/ui/tooltip";

export type IconButtonProps = Omit<ButtonProps, "size" | "aria-label" | "title"> & {
  /** Accessible name, also shown as the tooltip unless [tooltip] is given. */
  label: string;
  /** Tooltip body when it should say more than [label], e.g. with a shortcut. */
  tooltip?: ReactNode;
  /** Keyboard shortcut shown after the label in the tooltip, e.g. "Ctrl+F". */
  shortcut?: string;
  size?: "sm" | "md" | "lg";
  side?: "top" | "right" | "bottom" | "left";
};

const ICON_SIZE = { sm: "icon-sm", md: "icon", lg: "icon-lg" } as const;

/** An icon-only button with an accessible name and a themed tooltip (no native `title`). */
export function IconButton({
  label,
  tooltip,
  shortcut,
  size = "md",
  variant = "ghost",
  side = "bottom",
  children,
  ...props
}: IconButtonProps) {
  return (
    <Tooltip>
      <TooltipTrigger asChild>
        <Button aria-label={label} variant={variant} size={ICON_SIZE[size]} {...props}>
          {children}
        </Button>
      </TooltipTrigger>
      {/* An open menu already explains its button; the tooltip would cover it. */}
      {!props["aria-expanded"] && (
        <TooltipContent side={side}>
          {tooltip ?? label}
          {shortcut && <kbd className="ms-2 font-sans text-faint">{shortcut}</kbd>}
        </TooltipContent>
      )}
    </Tooltip>
  );
}
