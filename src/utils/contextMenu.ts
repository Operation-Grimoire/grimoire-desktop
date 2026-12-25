/**
 * Decides whether a right-click should open the webview's native context menu.
 *
 * WebKitGTK and other desktop webviews show browser navigation items ("Back", "Reload")
 * whenever `contextmenu` is left unhandled on non-text surfaces or dialog backdrops.
 * Native menus stay enabled for text editing fields and active text selections, while
 * custom app context menus handle their own elements before this document listener runs.
 */

const EDITABLE_INPUT_TYPES = new Set([
  "",
  "text",
  "search",
  "url",
  "email",
  "tel",
  "password",
  "number",
]);

const DIALOG_OVERLAY_SELECTOR =
  '[data-slot="dialog-overlay"], [data-slot="alert-dialog-overlay"], [data-slot="sheet-overlay"]';

interface ContextElementLike {
  nodeType?: number;
  parentElement?: ContextElementLike | null;
  tagName?: string;
  type?: string;
  isContentEditable?: boolean;
  getAttribute?: (name: string) => string | null;
  closest?: (selector: string) => unknown;
}

function asElement(target: EventTarget | null | undefined): ContextElementLike | null {
  if (!target || typeof target !== "object") return null;
  const node = target as ContextElementLike;
  if (node.nodeType === 3) return node.parentElement ?? null;
  return node;
}

/** True when right-clicking a text-editable field where native Cut/Copy/Paste belongs. */
export function isEditableContextTarget(target: EventTarget | null | undefined): boolean {
  const el = asElement(target);
  if (!el) return false;
  const tag = el.tagName?.toUpperCase();
  if (tag === "TEXTAREA") return true;
  if (tag === "INPUT") {
    const rawType = el.getAttribute?.("type") ?? el.type ?? "";
    return EDITABLE_INPUT_TYPES.has(rawType.trim().toLowerCase());
  }
  if (el.isContentEditable) return true;
  if (typeof el.closest === "function") {
    return Boolean(
      el.closest('textarea, [contenteditable=""], [contenteditable="true"], [contenteditable="plaintext-only"]'),
    );
  }
  return false;
}

/** True when right-clicking the dimmed backdrop of a modal dialog or sheet. */
export function isDialogOverlayTarget(target: EventTarget | null | undefined): boolean {
  const el = asElement(target);
  if (!el) return false;
  const slot = el.getAttribute?.("data-slot");
  if (slot === "dialog-overlay" || slot === "alert-dialog-overlay" || slot === "sheet-overlay") return true;
  if (typeof el.closest === "function") {
    return Boolean(el.closest(DIALOG_OVERLAY_SELECTOR));
  }
  return false;
}

/**
 * Returns true when the native browser context menu should be allowed (editable inputs or an
 * active non-empty text selection outside dialog backdrops).
 */
export function shouldAllowNativeContextMenu(
  target: EventTarget | null | undefined,
  selection: Pick<Selection, "toString"> | null | undefined,
): boolean {
  if (isEditableContextTarget(target)) return true;
  if (isDialogOverlayTarget(target)) return false;
  return Boolean(selection?.toString().trim());
}

/** Document-level `contextmenu` handler that suppresses browser chrome menus elsewhere. */
export function handleGlobalContextMenu(
  event: Pick<MouseEvent, "defaultPrevented" | "target" | "preventDefault">,
  getSelection: () => Pick<Selection, "toString"> | null | undefined = () =>
    typeof window !== "undefined" ? window.getSelection() : null,
): void {
  if (event.defaultPrevented) return;
  if (shouldAllowNativeContextMenu(event.target, getSelection())) return;
  event.preventDefault();
}
