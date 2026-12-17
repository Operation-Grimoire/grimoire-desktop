import { clsx, type ClassValue } from "clsx";
import { extendTailwindMerge } from "tailwind-merge";

/**
 * tailwind-merge only knows Tailwind's stock scale, so it must be told about our
 * `@theme` tokens; otherwise `text-caption` and `text-foreground` would be
 * treated as the same group and one would silently drop the other, and
 * `p-page` would not replace `p-4`.
 */
const twMerge = extendTailwindMerge({
  extend: {
    theme: {
      text: ["caption", "meta", "body", "title", "display"],
      radius: ["control", "surface", "dialog"],
      spacing: ["toolbar", "page", "section"],
      shadow: ["control", "popover"],
      animate: ["pop-in", "fade-in", "sheet-in"],
    },
  },
});

/** Joins class names and lets later Tailwind utilities override earlier ones. */
export function cn(...inputs: ClassValue[]): string {
  return twMerge(clsx(inputs));
}
