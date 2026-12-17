import type { ComponentProps } from "react";
import { Slot } from "@radix-ui/react-slot";
import { cva, type VariantProps } from "class-variance-authority";
import { cn } from "@/lib/utils";
import { controlSurface } from "./control";

/**
 * Hierarchy: one `primary` per region, `secondary` for the next one or two
 * actions, `ghost` for toolbars and tertiary actions, `destructive` for actions
 * that delete, `control` for a closed drop-down that shows its current choice. Heights: sm 28, md 32, lg 36.
 */
export const buttonVariants = cva(
  "inline-flex shrink-0 cursor-default items-center justify-center gap-1.5 whitespace-nowrap rounded-control font-medium transition-[background-color,color,border-color,opacity] select-none disabled:pointer-events-none disabled:opacity-50 [&_svg]:pointer-events-none [&_svg]:shrink-0 [&_svg:not([class*='size-'])]:size-3.5",
  {
    variants: {
      variant: {
        primary: "bg-primary text-primary-foreground hover:bg-accent-strong active:opacity-90",
        secondary:
          "border border-border bg-secondary text-secondary-foreground hover:border-border-strong hover:bg-surface-hover",
        ghost:
          "text-muted-foreground hover:bg-highlight hover:text-foreground data-[state=open]:bg-highlight data-[state=open]:text-foreground",
        destructive: "bg-destructive text-destructive-foreground hover:opacity-90 active:opacity-80",
        control: `group ${controlSurface}`,
      },
      size: {
        sm: "h-7 px-2.5 text-meta",
        md: "h-8 px-3 text-meta",
        lg: "h-9 px-4 text-body",
        "icon-sm": "size-7",
        icon: "size-8",
        "icon-lg": "size-9 [&_svg:not([class*='size-'])]:size-4",
      },
    },
    defaultVariants: {
      variant: "secondary",
      size: "md",
    },
  },
);

export type ButtonProps = ComponentProps<"button"> &
  VariantProps<typeof buttonVariants> & {
    /** Render the child element (e.g. a link) with button styling instead of a `<button>`. */
    asChild?: boolean;
  };

export function Button({ className, variant, size, asChild = false, type, ...props }: ButtonProps) {
  const Comp = asChild ? Slot : "button";
  return (
    <Comp
      data-slot="button"
      // A desktop app has no forms to submit by accident.
      type={asChild ? type : (type ?? "button")}
      className={cn(buttonVariants({ variant, size, className }))}
      {...props}
    />
  );
}
