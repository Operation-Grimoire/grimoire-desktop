import { CoverImage } from "./CoverImage";

/** The small cover beside a novel's title in a list. */
export function CoverThumb({ src }: { src: string | null }) {
  return (
    <span className="block h-12 w-9 shrink-0 overflow-hidden rounded-control bg-surface">
      <CoverImage src={src} alt="" iconClassName="size-3.5 opacity-45" />
    </span>
  );
}
