import { Info } from "lucide-react";
import { Tooltip, TooltipContent, TooltipTrigger } from "@/components/ui/tooltip";

/** A small info button that shows [text] on hover or keyboard focus. */
export function InfoTip({ text }: { text: string }) {
  return (
    <Tooltip>
      <TooltipTrigger asChild>
        <button
          type="button"
          aria-label={text}
          // Radix closes the tooltip on press; people click an info button to read it, so it stays open.
          onPointerDown={(e) => e.preventDefault()}
          onClick={(e) => e.preventDefault()}
          className="inline-flex size-5 shrink-0 cursor-default items-center justify-center rounded-full text-faint transition-colors hover:text-foreground"
        >
          <Info className="size-3.5" />
        </button>
      </TooltipTrigger>
      <TooltipContent side="top">{text}</TooltipContent>
    </Tooltip>
  );
}
