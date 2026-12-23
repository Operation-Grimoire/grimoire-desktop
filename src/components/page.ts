/** The content column every list screen shares, so titles, rows and controls line up between them. */
export const pageColumn = "mx-auto w-full max-w-[960px] px-6 pt-4 pb-10";

/** The scrolling area below a screen's header. It always keeps room for the scrollbar, so nothing shifts when the list grows. */
export const pageScroll = "min-h-0 flex-1 overflow-y-scroll animate-view-enter";

/** A quiet inline action inside text, such as "Read more". */
export const textAction = "text-meta font-medium text-accent hover:underline disabled:opacity-50";

/** A labelled text field in a form or dialog. */
export const textField = "h-8 rounded-control border border-border-strong bg-surface px-3 text-body text-foreground";
