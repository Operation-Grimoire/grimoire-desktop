import { useState } from "react";

/** What had the focus when a layer opened, and what had it when the layer around that one opened. */
export interface Opener {
  element: HTMLElement;
  outer: Opener | null;
}

const LAYER = '[role="dialog"], [role="alertdialog"], [role="menu"]';
const openers = new WeakMap<Element, Opener | null>();

/**
 * The control to go back to. A menu item or a button in a popover is gone once its layer closes,
 * so the control that opened that layer is kept with it.
 */
export function findOpener(active: Element | null, doc: Document = document): Opener | null {
  if (!active || active === doc.body || !("focus" in active)) return null;
  const layer = active.closest(LAYER);
  const outer = !layer
    ? null
    : openers.has(layer)
      ? openers.get(layer)!
      : layer.id
        ? findOpener(doc.querySelector(`[aria-controls="${layer.id}"]`), doc)
        : null;
  return { element: active as HTMLElement, outer };
}

/** The nearest opener still on the page. */
export function liveOpener(opener: Opener | null): HTMLElement | null {
  let current = opener;
  while (current && !current.element.isConnected) current = current.outer;
  return current?.element ?? null;
}

/** The focus already moved on to another layer, opened in place of the one closing, that [target] is not part of. */
export function movedOn(active: Element | null, target: HTMLElement | null): boolean {
  const layer = active?.closest(LAYER);
  return Boolean(layer && !layer.contains(target));
}

/**
 * Gives the focus back to whatever opened a dialog. Radix only returns it to a `Trigger`, and the
 * app's dialogs are mounted already open without one. Call it in a component that mounts with the dialog.
 */
export function useReturnFocus() {
  // Read while the dialog first renders, before it takes the focus itself.
  const [opener] = useState(() => findOpener(document.activeElement));
  return {
    layerRef: (layer: Element | null) => {
      if (layer) openers.set(layer, opener);
    },
    onCloseAutoFocus: (event: Event) => {
      event.preventDefault();
      const target = liveOpener(opener);
      if (!movedOn(document.activeElement, target)) target?.focus({ preventScroll: true });
    },
  };
}

/** Messages float above dialogs; using one is not a click outside the dialog. */
export function keepOpenForToast(event: Event) {
  if (event.target instanceof Element && event.target.closest("[data-toast-area]")) event.preventDefault();
}
