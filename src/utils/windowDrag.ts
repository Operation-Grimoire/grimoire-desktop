import type { MouseEvent as ReactMouseEvent } from "react";
import { invoke } from "@tauri-apps/api/core";
import { getCurrentWindow } from "@tauri-apps/api/window";
import { platform, type Platform } from "./platform";

export const INTERACTIVE_DRAG_SELECTOR = [
  "button",
  "a",
  "input",
  "select",
  "textarea",
  "label",
  "summary",
  '[role="button"]',
  '[role="link"]',
  '[role="menuitem"]',
  '[role="menuitemradio"]',
  '[role="menuitemcheckbox"]',
  '[role="menu"]',
  '[role="listbox"]',
  '[role="option"]',
  '[role="tab"]',
  '[role="combobox"]',
  '[role="switch"]',
  '[role="checkbox"]',
  '[role="radio"]',
  '[contenteditable]:not([contenteditable="false"])',
  '[data-no-drag="true"]',
].join(", ");

const MAC_DOUBLE_CLICK_MOVE_TOLERANCE_PX = 4;

export interface DragMouseEventLike {
  button: number;
  detail: number;
  clientX: number;
  clientY: number;
  defaultPrevented: boolean;
  target: EventTarget | null;
  currentTarget?: EventTarget | null;
  preventDefault: () => void;
}

export interface WindowDragController {
  onMouseDown: (e: DragMouseEventLike) => void;
  onMouseUp: (e: DragMouseEventLike) => void;
}

function isTargetOutsideSurface(
  currentTarget: EventTarget | null | undefined,
  target: EventTarget | null,
): boolean {
  if (!currentTarget || !target) return false;
  const container = currentTarget as unknown as { contains?: (node: unknown) => boolean };
  if (typeof container.contains !== "function") return false;
  return !container.contains(target);
}

function isInteractiveTarget(target: EventTarget | null): boolean {
  if (!target || typeof (target as Element).closest !== "function") return false;
  return Boolean((target as Element).closest(INTERACTIVE_DRAG_SELECTOR));
}

/**
 * Single-source-of-truth window drag and double-click maximize handlers.
 *
 * Replaces `data-tauri-drag-region` + ad-hoc `onDoubleClick` handlers so a double-click on any
 * titlebar or header surface invokes `toggleMaximize` exactly once, without racing Tauri's
 * built-in `drag.js` script or firing twice while an IPC toggle is already in flight.
 */
export function createWindowDragHandlers({
  system,
  startDragging,
  toggleMaximize,
}: {
  system: Platform;
  startDragging: () => Promise<unknown> | void;
  toggleMaximize: () => Promise<unknown> | void;
}): WindowDragController {
  let pendingMacDoubleClick: { x: number; y: number } | null = null;
  let toggleInFlight = false;

  const runToggle = () => {
    if (toggleInFlight) return;
    toggleInFlight = true;
    let result: Promise<unknown> | void;
    try {
      result = toggleMaximize();
    } catch {
      toggleInFlight = false;
      return;
    }
    Promise.resolve(result)
      .catch(() => {})
      .finally(() => {
        toggleInFlight = false;
      });
  };

  const clearPendingOnWindowMouseUp = () => {
    pendingMacDoubleClick = null;
  };

  return {
    onMouseDown(e) {
      // React bubbles portal events (e.g. Radix menus) through component ancestors even when the
      // DOM target lives outside the drag surface. Ignore any event outside this DOM subtree.
      if (
        e.defaultPrevented ||
        e.button !== 0 ||
        isTargetOutsideSurface(e.currentTarget, e.target) ||
        isInteractiveTarget(e.target)
      ) {
        pendingMacDoubleClick = null;
        return;
      }

      if (e.detail === 1) {
        pendingMacDoubleClick = null;
        e.preventDefault();
        try {
          Promise.resolve(startDragging()).catch(() => {});
        } catch {
          // Ignore platform drag errors in unsupported environments.
        }
        return;
      }

      if (e.detail === 2) {
        e.preventDefault();
        if (system === "macos") {
          pendingMacDoubleClick = { x: e.clientX, y: e.clientY };
          if (typeof window !== "undefined") {
            window.addEventListener("mouseup", clearPendingOnWindowMouseUp, { once: true });
          }
        } else {
          runToggle();
        }
      }
    },

    onMouseUp(e) {
      if (system !== "macos" || !pendingMacDoubleClick) return;
      const origin = pendingMacDoubleClick;
      pendingMacDoubleClick = null;
      if (typeof window !== "undefined") {
        window.removeEventListener("mouseup", clearPendingOnWindowMouseUp);
      }
      if (
        e.button !== 0 ||
        isTargetOutsideSurface(e.currentTarget, e.target) ||
        isInteractiveTarget(e.target)
      ) {
        return;
      }
      const moved = Math.hypot(e.clientX - origin.x, e.clientY - origin.y);
      if (moved <= MAC_DOUBLE_CLICK_MOVE_TOLERANCE_PX) {
        runToggle();
      }
    },
  };
}

let sharedToggleInFlight: Promise<boolean | undefined> | null = null;

/** Invokes the Rust toggle command with a single-flight guard so rapid duplicates cannot cancel out. */
export function toggleWindowMaximize(): Promise<boolean | undefined> {
  if (sharedToggleInFlight) return sharedToggleInFlight;
  sharedToggleInFlight = invoke<boolean>("toggle_window_maximize")
    .catch(() => undefined)
    .finally(() => {
      sharedToggleInFlight = null;
    });
  return sharedToggleInFlight;
}

const defaultDragHandlers = createWindowDragHandlers({
  system: platform,
  startDragging: () => getCurrentWindow().startDragging(),
  toggleMaximize: toggleWindowMaximize,
});

export const windowDragProps: {
  onMouseDown: (e: ReactMouseEvent<HTMLElement>) => void;
  onMouseUp: (e: ReactMouseEvent<HTMLElement>) => void;
} = {
  onMouseDown: (e) => defaultDragHandlers.onMouseDown(e),
  onMouseUp: (e) => defaultDragHandlers.onMouseUp(e),
};
