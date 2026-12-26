import assert from "node:assert/strict";
import { test } from "node:test";
import { createElement as h } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { createServer } from "vite";
import {
  beginPan,
  cancelPan,
  clampScroll,
  computeImageLayout,
  DRAG_THRESHOLD_PX,
  finishPan,
  KEYBOARD_PAN_STEP_PX,
  panByOffset,
  scrollForViewedFraction,
  updatePan,
  VIEWPORT_INSET_PX,
  viewedImageFraction,
} from "../src/utils/imageViewport.ts";

test("wide oversized panorama (4000x800) fits cleanly and keeps both edges reachable when zoomed", () => {
  const viewport = { width: 1280, height: 800 };
  const panorama = { width: 4000, height: 800 };

  const fit = computeImageLayout(panorama, viewport, false);
  assert.ok(fit.width <= viewport.width - VIEWPORT_INSET_PX * 2);
  assert.ok(fit.height <= viewport.height - VIEWPORT_INSET_PX * 2);
  assert.equal(fit.maxScrollLeft, 0);
  assert.equal(fit.maxScrollTop, 0);
  assert.equal(fit.pannable, false);
  assert.equal(fit.offsetX, Math.round((viewport.width - fit.width) / 2));
  assert.equal(fit.offsetY, Math.round((viewport.height - fit.height) / 2));

  const zoomed = computeImageLayout(panorama, viewport, true);
  assert.equal(zoomed.width, 4000);
  assert.equal(zoomed.height, 800);
  assert.equal(zoomed.offsetX, VIEWPORT_INSET_PX, "overflowing horizontal axis starts at inset, never negative");
  assert.equal(zoomed.stageWidth, 4000 + VIEWPORT_INSET_PX * 2);
  assert.equal(zoomed.maxScrollLeft, zoomed.stageWidth - viewport.width);
  assert.equal(zoomed.pannable, true);

  // Top-left edge marker (x=0, y=0 on image) is inside viewport at scroll (0, 0).
  const topLeftAtStartX = zoomed.offsetX - 0;
  const topLeftAtStartY = zoomed.offsetY - 0;
  assert.ok(topLeftAtStartX >= 0 && topLeftAtStartX < viewport.width);
  assert.ok(topLeftAtStartY >= 0 && topLeftAtStartY < viewport.height);

  // Bottom-right edge marker (x=4000, y=800 on image) is inside viewport at max scroll.
  const bottomRightAtEndX = zoomed.offsetX + zoomed.width - zoomed.maxScrollLeft;
  const bottomRightAtEndY = zoomed.offsetY + zoomed.height - zoomed.maxScrollTop;
  assert.ok(bottomRightAtEndX > 0 && bottomRightAtEndX <= viewport.width);
  assert.ok(bottomRightAtEndY > 0 && bottomRightAtEndY <= viewport.height);
});

test("tall oversized illustration (800x4000) centers horizontally while keeping top and bottom edges reachable", () => {
  const viewport = { width: 1280, height: 800 };
  const tall = { width: 800, height: 4000 };

  const zoomed = computeImageLayout(tall, viewport, true);
  assert.equal(zoomed.width, 800);
  assert.equal(zoomed.height, 4000);
  // Width fits inside 1280 -> centered horizontally, zero horizontal overflow.
  assert.equal(zoomed.stageWidth, viewport.width);
  assert.equal(zoomed.offsetX, (1280 - 800) / 2);
  assert.equal(zoomed.maxScrollLeft, 0);
  // Height overflows 800 -> starts at inset and reaches full bottom at maxScrollTop.
  assert.equal(zoomed.offsetY, VIEWPORT_INSET_PX);
  assert.equal(zoomed.stageHeight, 4000 + VIEWPORT_INSET_PX * 2);
  assert.equal(zoomed.maxScrollTop, zoomed.stageHeight - viewport.height);
  assert.equal(zoomed.pannable, true);

  // Narrower 960x720 window still centers 800px width cleanly and clamps vertical reach.
  const narrow = computeImageLayout(tall, { width: 960, height: 720 }, true);
  assert.equal(narrow.offsetX, (960 - 800) / 2);
  assert.equal(narrow.maxScrollLeft, 0);
  assert.equal(narrow.offsetY + narrow.height - narrow.maxScrollTop, 720 - VIEWPORT_INSET_PX);
});

test("small source image stays centered in both fit and zoomed modes without stray scrollbars", () => {
  const viewport = { width: 1280, height: 800 };
  const small = { width: 200, height: 300 };

  const fit = computeImageLayout(small, viewport, false);
  assert.equal(fit.width, 200);
  assert.equal(fit.height, 300);
  assert.equal(fit.offsetX, (1280 - 200) / 2);
  assert.equal(fit.offsetY, (800 - 300) / 2);
  assert.equal(fit.pannable, false);

  const zoomed = computeImageLayout(small, viewport, true);
  assert.equal(zoomed.width, 300);
  assert.equal(zoomed.height, 450);
  assert.equal(zoomed.offsetX, (1280 - 300) / 2);
  assert.equal(zoomed.offsetY, (800 - 450) / 2);
  assert.equal(zoomed.maxScrollLeft, 0);
  assert.equal(zoomed.maxScrollTop, 0);
  assert.equal(zoomed.pannable, false);
});

test("viewed image point is preserved across zoom toggle and window resize with clamping", () => {
  const largeViewport = { width: 1280, height: 800 };
  const smallViewport = { width: 960, height: 720 };
  const image = { width: 4000, height: 800 };

  const fit = computeImageLayout(image, largeViewport, false);
  const zoomed = computeImageLayout(image, largeViewport, true);

  // Clicking near the right edge of the fitted panorama zooms onto the right end.
  const rightClickAnchor = { x: fit.offsetX + fit.width * 0.9, y: fit.offsetY + fit.height * 0.5 };
  const clickedFraction = viewedImageFraction({ x: 0, y: 0 }, fit, largeViewport, rightClickAnchor);
  assert.ok(Math.abs(clickedFraction.x - 0.9) < 0.01);
  const zoomedScroll = scrollForViewedFraction(clickedFraction, zoomed, largeViewport, rightClickAnchor);
  assert.ok(zoomedScroll.x > zoomed.maxScrollLeft * 0.75);
  assert.ok(zoomedScroll.x <= zoomed.maxScrollLeft);

  // Resizing from 1280x800 to 960x720 preserves the centered viewed point and clamps within bounds.
  const centerBeforeResize = viewedImageFraction(zoomedScroll, zoomed, largeViewport);
  const resizedZoomed = computeImageLayout(image, smallViewport, true);
  const scrollAfterResize = scrollForViewedFraction(centerBeforeResize, resizedZoomed, smallViewport);
  assert.ok(scrollAfterResize.x >= 0 && scrollAfterResize.x <= resizedZoomed.maxScrollLeft);
  assert.ok(scrollAfterResize.y >= 0 && scrollAfterResize.y <= resizedZoomed.maxScrollTop);

  // Clamping handles extreme out-of-range and NaN coordinates safely.
  assert.deepEqual(clampScroll({ x: -500, y: 99_999 }, resizedZoomed), {
    x: 0,
    y: resizedZoomed.maxScrollTop,
  });
  assert.deepEqual(clampScroll({ x: Number.NaN, y: Number.POSITIVE_INFINITY }, resizedZoomed), { x: 0, y: 0 });
});

test("drag-to-pan distinguishes click vs drag, clamps scroll, and handles canceled pointers cleanly", () => {
  const layout = computeImageLayout({ width: 4000, height: 4000 }, { width: 1280, height: 800 }, true);

  // Micro jitter below DRAG_THRESHOLD_PX counts as a click (does not suppress click, does not scroll).
  const clickStart = beginPan(1, { x: 500, y: 400 }, { x: 1000, y: 1000 });
  const jitter = updatePan(clickStart, { x: 500 + DRAG_THRESHOLD_PX - 1, y: 400 }, layout);
  assert.equal(jitter.session.moved, false);
  assert.deepEqual(jitter.scroll, { x: 1000, y: 1000 });
  assert.deepEqual(finishPan(jitter.session), { suppressClick: false });

  // Deliberate drag moves opposite the pointer delta, clamps at edges, and suppresses trailing click.
  const drag = updatePan(clickStart, { x: 300, y: 250 }, layout);
  assert.equal(drag.session.moved, true);
  assert.deepEqual(drag.scroll, { x: 1200, y: 1150 });
  const overEdge = updatePan(drag.session, { x: 10_000, y: -10_000 }, layout);
  assert.deepEqual(overEdge.scroll, { x: 0, y: layout.maxScrollTop });
  assert.deepEqual(finishPan(overEdge.session), { suppressClick: true });

  // Canceled pointer before drag does not suppress click; canceled after drag suppresses click cleanly.
  assert.deepEqual(cancelPan(clickStart), { suppressClick: false });
  assert.deepEqual(cancelPan(drag.session), { suppressClick: true });
  assert.deepEqual(cancelPan(null), { suppressClick: false });

  // Keyboard panning steps clamp cleanly at both edges of oversized images.
  assert.deepEqual(panByOffset({ x: 0, y: 0 }, { x: KEYBOARD_PAN_STEP_PX, y: KEYBOARD_PAN_STEP_PX }, layout), {
    x: KEYBOARD_PAN_STEP_PX,
    y: KEYBOARD_PAN_STEP_PX,
  });
  assert.deepEqual(panByOffset({ x: 20, y: 20 }, { x: -KEYBOARD_PAN_STEP_PX, y: -KEYBOARD_PAN_STEP_PX }, layout), {
    x: 0,
    y: 0,
  });
  assert.deepEqual(
    panByOffset({ x: layout.maxScrollLeft - 10, y: layout.maxScrollTop - 10 }, { x: KEYBOARD_PAN_STEP_PX, y: KEYBOARD_PAN_STEP_PX }, layout),
    { x: layout.maxScrollLeft, y: layout.maxScrollTop },
  );
});

test("ImageLightbox renders accessible controls without transform-only scaling", async (t) => {
  const server = await createServer({
    server: { middlewareMode: true, ws: false, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true },
  });
  t.after(() => server.close());
  const { ImageLightbox } = await server.ssrLoadModule("/src/components/ImageLightbox.tsx");
  const { I18nProvider } = await server.ssrLoadModule("/src/i18n");

  const markup = renderToStaticMarkup(
    h(
      I18nProvider,
      null,
      h(ImageLightbox, {
        src: "data:image/png;base64,iVBORw0KGgo=",
        alt: "Panorama illustration",
        onClose: () => {},
        onSave: async () => {},
      }),
    ),
  );
  assert.match(markup, /role="dialog"/);
  assert.match(markup, /aria-modal="true"/);
  assert.match(markup, /aria-label="Zoom in"/);
  assert.match(markup, /aria-label="Save image"/);
  assert.match(markup, /aria-label="Close image preview"/);
  assert.match(markup, /data-lightbox-viewport="true"/);
  assert.match(markup, /draggable="false"/);
  assert.doesNotMatch(markup, /scale-125/, "must not use layout-blind CSS transform scale");
});
