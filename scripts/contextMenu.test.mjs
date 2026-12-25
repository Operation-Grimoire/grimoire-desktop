import assert from "node:assert/strict";
import { test } from "node:test";
import {
  handleGlobalContextMenu,
  isDialogOverlayTarget,
  isEditableContextTarget,
  shouldAllowNativeContextMenu,
} from "../src/utils/contextMenu.ts";

function fakeElement({ tagName = "DIV", type, isContentEditable = false, attrs = {}, closestMatch = false } = {}) {
  return {
    nodeType: 1,
    tagName,
    type,
    isContentEditable,
    getAttribute(name) {
      return name in attrs ? attrs[name] : null;
    },
    closest(selector) {
      if (typeof closestMatch === "function") return closestMatch(selector) ? {} : null;
      return closestMatch ? {} : null;
    },
  };
}

function fakeEvent(target, { defaultPrevented = false } = {}) {
  let prevented = defaultPrevented;
  return {
    target,
    get defaultPrevented() {
      return prevented;
    },
    preventDefault() {
      prevented = true;
    },
  };
}

const emptySelection = () => ({ toString: () => "   " });
const activeSelection = (text = "selected prose") => () => ({ toString: () => text });

test("isEditableContextTarget allows text inputs, textareas, and contenteditable nodes", () => {
  for (const type of [undefined, "", "text", "search", "url", "email", "tel", "password", "number"]) {
    const attrs = type === undefined ? {} : { type };
    assert.equal(isEditableContextTarget(fakeElement({ tagName: "INPUT", type, attrs })), true, `input type=${type}`);
  }
  assert.equal(isEditableContextTarget(fakeElement({ tagName: "TEXTAREA" })), true);
  assert.equal(isEditableContextTarget(fakeElement({ tagName: "DIV", isContentEditable: true })), true);
  assert.equal(
    isEditableContextTarget({ nodeType: 3, parentElement: fakeElement({ tagName: "TEXTAREA" }) }),
    true,
    "text node inside textarea",
  );
  // Non-text inputs and plain chrome are not editable targets.
  for (const type of ["checkbox", "radio", "button", "submit", "range", "color"]) {
    assert.equal(isEditableContextTarget(fakeElement({ tagName: "INPUT", type, attrs: { type } })), false, `input type=${type}`);
  }
  assert.equal(isEditableContextTarget(fakeElement({ tagName: "BUTTON" })), false);
  assert.equal(isEditableContextTarget(null), false);
});

test("isDialogOverlayTarget recognizes dialog, alert-dialog, and sheet backdrops", () => {
  for (const slot of ["dialog-overlay", "alert-dialog-overlay", "sheet-overlay"]) {
    assert.equal(isDialogOverlayTarget(fakeElement({ attrs: { "data-slot": slot } })), true, slot);
  }
  assert.equal(isDialogOverlayTarget(fakeElement({ attrs: { "data-slot": "dialog-content" } })), false);
});

test("handleGlobalContextMenu blocks browser chrome menu on backdrops and chrome", () => {
  const chromeEvent = fakeEvent(fakeElement({ tagName: "DIV" }));
  handleGlobalContextMenu(chromeEvent, emptySelection);
  assert.equal(chromeEvent.defaultPrevented, true);

  // Even if background prose remained selected before a modal opened, right-clicking the dialog backdrop is blocked.
  const overlayEvent = fakeEvent(fakeElement({ attrs: { "data-slot": "dialog-overlay" } }));
  handleGlobalContextMenu(overlayEvent, activeSelection("stale background text"));
  assert.equal(overlayEvent.defaultPrevented, true);
  assert.equal(shouldAllowNativeContextMenu(overlayEvent.target, { toString: () => "stale" }), false);
});

test("handleGlobalContextMenu preserves native menu in editable inputs and non-empty text selections", () => {
  const inputEvent = fakeEvent(fakeElement({ tagName: "INPUT", attrs: { type: "search" } }));
  handleGlobalContextMenu(inputEvent, emptySelection);
  assert.equal(inputEvent.defaultPrevented, false);

  const selectionEvent = fakeEvent(fakeElement({ tagName: "P" }));
  handleGlobalContextMenu(selectionEvent, activeSelection("Chapter prose"));
  assert.equal(selectionEvent.defaultPrevented, false);

  // Custom app context menus that already called preventDefault are untouched.
  let preventCalls = 0;
  const customEvent = {
    target: fakeElement({ tagName: "DIV" }),
    defaultPrevented: true,
    preventDefault() {
      preventCalls++;
    },
  };
  handleGlobalContextMenu(customEvent, emptySelection);
  assert.equal(preventCalls, 0);
});
