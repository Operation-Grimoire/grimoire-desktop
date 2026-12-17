/**
 * The closed state of every drop-down trigger (Select, source picker, sort menus): a lifted,
 * top-lit control surface with a crisper border than the card behind it, so an unopened
 * drop-down reads as a control rather than an outline. Colors come from the --control-* tokens,
 * themed for all palettes x light / dark / AMOLED in index.css.
 */
export const controlSurface =
  "border border-control-border bg-control text-foreground shadow-control transition-[background-color,border-color,box-shadow] hover:border-control-border-hover hover:bg-control-hover data-[state=open]:border-control-border-hover data-[state=open]:bg-control-hover";

/** The trailing up/down chevrons of a closed drop-down: secondary text, never the faint tone. */
export const controlIndicator = "size-3.5 shrink-0 text-muted-foreground transition-colors group-hover:text-foreground group-data-[state=open]:text-foreground";
