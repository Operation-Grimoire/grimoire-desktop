import type { ComponentProps } from "react";
import * as TabsPrimitive from "@radix-ui/react-tabs";
import { cva, type VariantProps } from "class-variance-authority";
import { cn } from "@/lib/utils";

/**
 * `segmented` for switching views inside a toolbar or popover, `line` for page
 * tabs. With `orientation="vertical"` the list becomes a side nav (Settings).
 */
const tabsListVariants = cva("inline-flex items-center data-[orientation=vertical]:flex-col data-[orientation=vertical]:items-stretch", {
  variants: {
    variant: {
      segmented: "h-8 gap-0.5 rounded-surface bg-surface p-0.5 data-[orientation=vertical]:h-auto",
      line: "h-9 gap-4 border-b border-border data-[orientation=vertical]:h-auto data-[orientation=vertical]:gap-0.5 data-[orientation=vertical]:border-b-0",
    },
  },
  defaultVariants: { variant: "segmented" },
});

const tabsTriggerVariants = cva(
  "inline-flex cursor-default items-center justify-center gap-1.5 whitespace-nowrap text-meta font-medium text-muted-foreground transition-colors outline-none select-none hover:text-foreground disabled:pointer-events-none disabled:opacity-50 data-[orientation=vertical]:justify-start [&_svg]:pointer-events-none [&_svg]:shrink-0 [&_svg:not([class*='size-'])]:size-3.5",
  {
    variants: {
      variant: {
        segmented:
          "h-full rounded-control px-2.5 data-[state=active]:bg-popover data-[state=active]:text-foreground data-[state=active]:shadow-sm data-[orientation=vertical]:h-8",
        line: "relative h-full px-0.5 after:absolute after:inset-x-0 after:-bottom-px after:h-0.5 after:rounded-full data-[state=active]:text-foreground data-[state=active]:after:bg-accent data-[orientation=vertical]:h-8 data-[orientation=vertical]:rounded-control data-[orientation=vertical]:px-2.5 data-[orientation=vertical]:after:hidden data-[orientation=vertical]:data-[state=active]:bg-selected",
      },
    },
    defaultVariants: { variant: "segmented" },
  },
);

type Variant = VariantProps<typeof tabsListVariants>["variant"];

export function Tabs({ className, ...props }: ComponentProps<typeof TabsPrimitive.Root>) {
  return (
    <TabsPrimitive.Root
      data-slot="tabs"
      className={cn("flex flex-col gap-3 data-[orientation=vertical]:flex-row", className)}
      {...props}
    />
  );
}

export function TabsList({
  className,
  variant = "segmented",
  ...props
}: ComponentProps<typeof TabsPrimitive.List> & { variant?: Variant }) {
  return (
    <TabsPrimitive.List
      data-slot="tabs-list"
      data-variant={variant}
      className={cn(tabsListVariants({ variant }), className)}
      {...props}
    />
  );
}

export function TabsTrigger({
  className,
  variant = "segmented",
  ...props
}: ComponentProps<typeof TabsPrimitive.Trigger> & { variant?: Variant }) {
  return (
    <TabsPrimitive.Trigger
      data-slot="tabs-trigger"
      className={cn(tabsTriggerVariants({ variant }), className)}
      {...props}
    />
  );
}

export function TabsContent({ className, ...props }: ComponentProps<typeof TabsPrimitive.Content>) {
  return <TabsPrimitive.Content data-slot="tabs-content" className={cn("min-w-0 flex-1 outline-none", className)} {...props} />;
}
