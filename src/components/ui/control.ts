/**
 * The closed state of every drop-down trigger (Select, source picker, sort and filter menus): a
 * softly lifted 8px surface with a quiet hairline edge and normal-weight text, so it sits calmly
 * beside segmented filters and the search field. Colors come from the --control-* tokens, themed
 * for all palettes x light / dark / AMOLED in index.css. Pair it with `h-8`.
 */
export const controlSurface =
  "rounded-lg border border-control-border bg-control font-normal text-foreground shadow-control transition-[background-color,border-color,box-shadow] hover:border-control-border-hover hover:bg-control-hover data-[state=open]:border-control-border-hover data-[state=open]:bg-control-hover";

/** The single trailing chevron of a closed drop-down: secondary text, never the faint tone. */
export const controlIndicator = "size-3.5 shrink-0 text-muted-foreground transition-colors group-hover:text-foreground group-data-[state=open]:text-foreground";
