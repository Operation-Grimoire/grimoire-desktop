/** The content column every list screen shares, so titles, rows and controls line up between them. */
export const pageColumn = "mx-auto w-full max-w-[960px] px-6 pt-4 pb-10";

/**
 * Vertical scrolling. In right-to-left languages WebKitGTK keeps the scrollbar on the right but leaves no room for it,
 * so the page also scrolled sideways. The scroller itself stays left-to-right and its content turns back.
 */
export const scrollY = "overflow-y-auto rtl:[direction:ltr] rtl:*:[direction:rtl]";

/** [scrollY] that always keeps room for the scrollbar, so nothing shifts when the list grows. */
export const scrollYAlways = "overflow-y-scroll rtl:[direction:ltr] rtl:*:[direction:rtl]";

/** The scrolling body of a dialog. The 7px scrollbar, always on the right, is part of its 20px side space. */
export const dialogScroll = `min-h-0 flex-1 pr-[13px] pb-5 pl-5 ${scrollYAlways}`;

/**
 * The scrolling area below a screen's header. Below a `PageToolbar`, which has its own space at the bottom,
 * the content starts closer.
 */
export const pageScroll = `min-h-0 flex-1 ${scrollYAlways} animate-view-enter [[data-page-toolbar]+&>*]:pt-2`;

/** A quiet inline action inside text, such as "Read more". */
export const textAction = "text-meta font-medium text-accent hover:underline disabled:opacity-50";

/** A labelled text field in a form or dialog. */
export const textField = "h-8 rounded-control border border-border-strong bg-surface px-3 text-body text-foreground";

/**
 * The row of controls above a full-width grid or list. The right side leaves room for the scrollbar below it,
 * which `scrollYAlways` keeps on the right in every language.
 */
export const wideToolbar = "flex shrink-0 items-center gap-2 pt-3 pr-[31px] pb-2 pl-6";
