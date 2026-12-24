import logo from "../assets/logo.svg";
import logoSmall from "../assets/logo-small.svg";
import { cn } from "@/lib/utils";

/** `sm` is cropped closer than the app icon, so the ghost and book still read at 28px. */
const SIZES = {
  sm: { src: logoSmall, className: "size-7" },
  md: { src: logo, className: "size-12" },
  lg: { src: logo, className: "size-16" },
};

/**
 * Grimoire's own icon. It always sits beside the app's name, so it has no name of its own.
 * The files come from src-tauri/icons/icon.svg: `npm run icons`.
 */
export function AppLogo({ size, className }: { size: keyof typeof SIZES; className?: string }) {
  const { src, className: sizeClass } = SIZES[size];
  return (
    <span
      className={cn(
        "relative block shrink-0 after:absolute after:inset-0 after:rounded-[22.5%] after:border after:border-logo-edge",
        sizeClass,
        className,
      )}
    >
      {/* An image, not inline SVG: the gradient ids would clash when two logos are on screen. */}
      <img src={src} alt="" draggable={false} className="size-full" />
    </span>
  );
}
