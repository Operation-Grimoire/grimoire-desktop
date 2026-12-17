import { createContext, useContext, type ComponentProps } from "react";
import * as ToggleGroupPrimitive from "@radix-ui/react-toggle-group";
import { cn } from "@/lib/utils";

type Size = "sm" | "md";

const SizeContext = createContext<Size>("md");

/** A segmented control: chapter filters, text alignment, grid/list view. */
export function ToggleGroup({
  className,
  size = "md",
  children,
  ...props
}: ComponentProps<typeof ToggleGroupPrimitive.Root> & { size?: Size }) {
  return (
    <ToggleGroupPrimitive.Root
      data-slot="toggle-group"
      data-size={size}
      className={cn(
        "inline-flex w-fit items-center gap-0.5 rounded-surface bg-surface p-0.5 data-[size=md]:h-8 data-[size=sm]:h-7",
        className,
      )}
      {...props}
    >
      <SizeContext.Provider value={size}>{children}</SizeContext.Provider>
    </ToggleGroupPrimitive.Root>
  );
}

export function ToggleGroupItem({ className, ...props }: ComponentProps<typeof ToggleGroupPrimitive.Item>) {
  const size = useContext(SizeContext);
  return (
    <ToggleGroupPrimitive.Item
      data-slot="toggle-group-item"
      data-size={size}
      className={cn(
        "inline-flex h-full min-w-7 cursor-default items-center justify-center gap-1.5 rounded-control px-2.5 font-medium whitespace-nowrap text-muted-foreground transition-colors outline-none select-none hover:text-foreground disabled:pointer-events-none disabled:opacity-50 data-[size=md]:text-meta data-[size=sm]:px-2 data-[size=sm]:text-caption data-[state=on]:bg-popover data-[state=on]:text-foreground data-[state=on]:shadow-sm [&_svg]:pointer-events-none [&_svg]:shrink-0 [&_svg:not([class*='size-'])]:size-3.5",
        className,
      )}
      {...props}
    />
  );
}
