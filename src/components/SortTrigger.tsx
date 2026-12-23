import { ArrowDownWideNarrow, ArrowUpNarrowWide, ChevronDown } from "lucide-react";
import { Button, type ButtonProps } from "@/components/ui/button";
import { controlIndicator } from "@/components/ui/control";

/**
 * The closed sort menu of every list (Library, novel page, NovelUpdates): direction icon, sort
 * field, chevron. Use inside `<DropdownMenuTrigger asChild>`. The direction is never spelled out
 * as an arrow in the text, so name it in `aria-label`.
 */
export function SortTrigger({
  label,
  ascending,
  ...props
}: Omit<ButtonProps, "variant" | "size" | "children" | "asChild"> & {
  /** The field the list is sorted by. */
  label: string;
  ascending: boolean;
  "aria-label": string;
}) {
  const Direction = ascending ? ArrowUpNarrowWide : ArrowDownWideNarrow;
  return (
    <Button variant="control" {...props}>
      <Direction className="text-muted-foreground" />
      <span className="max-w-[140px] truncate max-[1000px]:hidden">{label}</span>
      <ChevronDown className={controlIndicator} />
    </Button>
  );
}
