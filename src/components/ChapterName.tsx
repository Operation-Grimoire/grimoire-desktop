import { missingNumber } from "../utils/chapterRows";
import { formatChapterNumber } from "../utils/format";
import { cn } from "@/lib/utils";

/** A chapter named outside its own list: its number comes first when the name does not say it. */
export function ChapterName({ name, number, className }: { name: string; number: number | null | undefined; className?: string }) {
  const missing = missingNumber(name, number);
  return (
    <span className={cn("flex min-w-0 items-baseline gap-2", className)}>
      {missing != null && <span className="shrink-0 text-meta text-faint tabular-nums">{formatChapterNumber(missing)}</span>}
      <span dir="auto" className="min-w-0 truncate">{name}</span>
    </span>
  );
}
