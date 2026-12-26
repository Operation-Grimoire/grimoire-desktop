import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState, type PointerEvent } from "react";
import { Download, X, ZoomIn, ZoomOut } from "lucide-react";
import { useI18n } from "../i18n";
import {
  beginPan,
  cancelPan,
  clampScroll,
  computeImageLayout,
  finishPan,
  KEYBOARD_PAN_STEP_PX,
  panByOffset,
  scrollForViewedFraction,
  updatePan,
  viewedImageFraction,
  type ImageLayout,
  type PanSession,
  type Point,
  type Size,
} from "../utils/imageViewport";

interface ImageLightboxProps {
  src: string;
  alt: string;
  onClose: () => void;
  /** Shows a "Save image" button. */
  onSave?: () => Promise<void>;
}

/** Full-window cover & chapter illustration viewer with Escape-to-close, focus trapping, zoom, and drag-to-pan. */
export function ImageLightbox({ src, alt, onClose, onSave }: ImageLightboxProps) {
  const [zoomed, setZoomed] = useState(false);
  const [saving, setSaving] = useState(false);
  const [dragging, setDragging] = useState(false);
  const [naturalSize, setNaturalSize] = useState<Size | null>(null);
  const [viewportSize, setViewportSize] = useState<Size | null>(null);
  const { t } = useI18n();
  const dialogRef = useRef<HTMLDivElement>(null);
  const viewportRef = useRef<HTMLDivElement>(null);
  const stageRef = useRef<HTMLDivElement>(null);
  const imgRef = useRef<HTMLImageElement>(null);
  const panRef = useRef<PanSession | null>(null);
  const backdropDownRef = useRef(false);
  const suppressClickRef = useRef(false);
  const suppressTimerRef = useRef<number | null>(null);
  const pendingScrollRef = useRef<{ fraction: Point; anchor?: Point } | null>(null);
  const appliedRef = useRef<{ layout: ImageLayout; viewport: Size } | null>(null);
  const layoutRef = useRef<ImageLayout | null>(null);

  const clearSuppressedClick = useCallback(() => {
    if (suppressTimerRef.current !== null) {
      window.clearTimeout(suppressTimerRef.current);
      suppressTimerRef.current = null;
    }
    suppressClickRef.current = false;
  }, []);

  const suppressNextClick = useCallback(() => {
    if (suppressTimerRef.current !== null) window.clearTimeout(suppressTimerRef.current);
    suppressClickRef.current = true;
    // Clear on the next macrotask so a pointercancel/off-image release that emits no click
    // never swallows the user's next genuine click.
    suppressTimerRef.current = window.setTimeout(() => {
      suppressTimerRef.current = null;
      suppressClickRef.current = false;
    }, 0);
  }, []);

  useEffect(() => clearSuppressedClick, [clearSuppressedClick]);

  const layout = useMemo(
    () => (naturalSize && viewportSize ? computeImageLayout(naturalSize, viewportSize, zoomed) : null),
    [naturalSize, viewportSize, zoomed],
  );
  layoutRef.current = layout;

  // Reset measured image state if the caller switches the image while the lightbox stays open.
  useEffect(() => {
    setZoomed(false);
    setDragging(false);
    setNaturalSize(null);
    panRef.current = null;
    clearSuppressedClick();
    pendingScrollRef.current = null;
    appliedRef.current = null;
  }, [src, clearSuppressedClick]);

  // Capture natural dimensions immediately if the image is already cached/complete.
  useLayoutEffect(() => {
    const img = imgRef.current;
    if (img && img.complete && img.naturalWidth > 0 && img.naturalHeight > 0) {
      setNaturalSize((prev) =>
        prev && prev.width === img.naturalWidth && prev.height === img.naturalHeight
          ? prev
          : { width: img.naturalWidth, height: img.naturalHeight },
      );
    }
  }, [src]);

  // Measure the scroll viewport and preserve the viewed image spot across window resizes.
  useLayoutEffect(() => {
    const viewport = viewportRef.current;
    if (!viewport) return;
    const measure = () => {
      const next: Size = { width: viewport.clientWidth, height: viewport.clientHeight };
      if (next.width <= 0 || next.height <= 0) return;
      const prev = appliedRef.current;
      if (prev && (prev.viewport.width !== next.width || prev.viewport.height !== next.height)) {
        pendingScrollRef.current = {
          fraction: viewedImageFraction(
            { x: viewport.scrollLeft, y: viewport.scrollTop },
            prev.layout,
            prev.viewport,
          ),
        };
      }
      setViewportSize((cur) => (cur && cur.width === next.width && cur.height === next.height ? cur : next));
    };
    measure();
    if (typeof ResizeObserver === "undefined") return;
    const observer = new ResizeObserver(measure);
    observer.observe(viewport);
    return () => observer.disconnect();
  }, []);

  // Apply preserved scroll target (or clamp cleanly) after layout dimensions update.
  useLayoutEffect(() => {
    const viewport = viewportRef.current;
    if (!viewport || !layout || !viewportSize) return;
    if (pendingScrollRef.current) {
      const target = scrollForViewedFraction(
        pendingScrollRef.current.fraction,
        layout,
        viewportSize,
        pendingScrollRef.current.anchor,
      );
      viewport.scrollLeft = target.x;
      viewport.scrollTop = target.y;
      pendingScrollRef.current = null;
    } else {
      const clamped = clampScroll({ x: viewport.scrollLeft, y: viewport.scrollTop }, layout);
      if (viewport.scrollLeft !== clamped.x) viewport.scrollLeft = clamped.x;
      if (viewport.scrollTop !== clamped.y) viewport.scrollTop = clamped.y;
    }
    appliedRef.current = { layout, viewport: viewportSize };
  }, [layout, viewportSize]);

  const setZoomWithAnchor = useCallback(
    (nextZoomed: boolean, anchor?: Point) => {
      if (nextZoomed === zoomed) return;
      panRef.current = null;
      setDragging(false);
      const viewport = viewportRef.current;
      if (viewport && layout && viewportSize) {
        pendingScrollRef.current = {
          fraction: viewedImageFraction(
            { x: viewport.scrollLeft, y: viewport.scrollTop },
            layout,
            viewportSize,
            anchor,
          ),
          anchor,
        };
      }
      setZoomed(nextZoomed);
    },
    [zoomed, layout, viewportSize],
  );

  const zoomToRef = useRef(setZoomWithAnchor);
  zoomToRef.current = setZoomWithAnchor;

  useEffect(() => {
    const opener = document.activeElement as HTMLElement | null;
    dialogRef.current?.focus();
    return () => {
      if (opener?.isConnected) opener.focus();
    };
  }, []);

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") {
        e.preventDefault();
        e.stopPropagation();
        onClose();
      } else if (e.key === "Tab") {
        const focusable = dialogRef.current?.querySelectorAll<HTMLElement>(
          "button:not([disabled]), a[href], [tabindex='0']",
        );
        if (!focusable || focusable.length === 0) return;
        const first = focusable[0];
        const last = focusable[focusable.length - 1];
        if (
          e.shiftKey &&
          (document.activeElement === first || document.activeElement === dialogRef.current)
        ) {
          e.preventDefault();
          last.focus();
        } else if (!e.shiftKey && document.activeElement === last) {
          e.preventDefault();
          first.focus();
        }
      } else if (e.key === "+" || e.key === "=") {
        e.preventDefault();
        e.stopPropagation();
        zoomToRef.current(true);
      } else if (e.key === "-") {
        e.preventDefault();
        e.stopPropagation();
        zoomToRef.current(false);
      } else if (
        layoutRef.current?.pannable &&
        viewportRef.current &&
        (e.key === "ArrowLeft" ||
          e.key === "ArrowRight" ||
          e.key === "ArrowUp" ||
          e.key === "ArrowDown" ||
          e.key === "Home" ||
          e.key === "End")
      ) {
        e.preventDefault();
        e.stopPropagation();
        const vp = viewportRef.current;
        const curLayout = layoutRef.current;
        if (e.key === "Home") {
          vp.scrollLeft = 0;
          vp.scrollTop = 0;
        } else if (e.key === "End") {
          vp.scrollLeft = curLayout.maxScrollLeft;
          vp.scrollTop = curLayout.maxScrollTop;
        } else {
          const delta =
            e.key === "ArrowLeft"
              ? { x: -KEYBOARD_PAN_STEP_PX, y: 0 }
              : e.key === "ArrowRight"
                ? { x: KEYBOARD_PAN_STEP_PX, y: 0 }
                : e.key === "ArrowUp"
                  ? { x: 0, y: -KEYBOARD_PAN_STEP_PX }
                  : { x: 0, y: KEYBOARD_PAN_STEP_PX };
          const next = panByOffset({ x: vp.scrollLeft, y: vp.scrollTop }, delta, curLayout);
          vp.scrollLeft = next.x;
          vp.scrollTop = next.y;
        }
      }
    };
    window.addEventListener("keydown", onKey, true);
    return () => window.removeEventListener("keydown", onKey, true);
  }, [onClose]);

  const save = async () => {
    if (!onSave || saving) return;
    setSaving(true);
    try {
      await onSave();
    } finally {
      setSaving(false);
    }
  };

  const onPointerDown = (e: PointerEvent<HTMLImageElement>) => {
    if (!layout?.pannable) return;
    if (e.pointerType === "mouse" && e.button !== 0) return;
    const viewport = viewportRef.current;
    if (!viewport) return;
    panRef.current = beginPan(
      e.pointerId,
      { x: e.clientX, y: e.clientY },
      { x: viewport.scrollLeft, y: viewport.scrollTop },
    );
    clearSuppressedClick();
    try {
      e.currentTarget.setPointerCapture(e.pointerId);
    } catch {
      // Synthetic or unsupported pointer events may reject capture.
    }
  };

  const onPointerMove = (e: PointerEvent<HTMLImageElement>) => {
    const active = panRef.current;
    const viewport = viewportRef.current;
    if (!active || active.pointerId !== e.pointerId || !viewport || !layout) return;
    const { session, scroll } = updatePan(active, { x: e.clientX, y: e.clientY }, layout);
    panRef.current = session;
    if (session.moved) {
      if (!dragging) setDragging(true);
      viewport.scrollLeft = scroll.x;
      viewport.scrollTop = scroll.y;
    }
  };

  const releasePointer = (e: PointerEvent<HTMLImageElement>, canceled: boolean) => {
    const active = panRef.current;
    if (!active || active.pointerId !== e.pointerId) return;
    panRef.current = null;
    setDragging(false);
    const { suppressClick } = canceled ? cancelPan(active) : finishPan(active);
    if (suppressClick) suppressNextClick();
    try {
      if (e.currentTarget.hasPointerCapture?.(e.pointerId)) {
        e.currentTarget.releasePointerCapture(e.pointerId);
      }
    } catch {
      // Ignore already-released capture.
    }
  };

  const imageCursor = dragging
    ? "cursor-grabbing"
    : layout?.pannable
      ? "cursor-grab"
      : zoomed
        ? "cursor-zoom-out"
        : "cursor-zoom-in";

  return (
    <div
      ref={dialogRef}
      role="dialog"
      aria-modal="true"
      aria-label={alt || t("lightbox.preview")}
      tabIndex={-1}
      className="fixed inset-0 z-50 bg-black/85 outline-none animate-modal-enter"
    >
      {/* Below the window buttons, which stay where they are on every system. */}
      <div className="fixed end-5 top-[64px] z-10 flex items-center gap-2">
        <button
          type="button"
          aria-label={zoomed ? t("lightbox.zoomOut") : t("lightbox.zoomIn")}
          title={zoomed ? t("lightbox.zoomOutKey") : t("lightbox.zoomInKey")}
          onClick={() => setZoomWithAnchor(!zoomed)}
          className="flex h-9 w-9 items-center justify-center rounded-control bg-black/75 text-white transition-colors hover:bg-black/85"
        >
          {zoomed ? <ZoomOut className="h-4 w-4" /> : <ZoomIn className="h-4 w-4" />}
        </button>
        {onSave && (
          <button
            type="button"
            aria-label={t("lightbox.save")}
            title={t("lightbox.save")}
            aria-disabled={saving}
            onClick={() => void save()}
            className="flex h-9 w-9 items-center justify-center rounded-control bg-black/75 text-white transition-colors hover:bg-black/85 aria-disabled:opacity-50"
          >
            <Download className="h-4 w-4" />
          </button>
        )}
        <button
          type="button"
          aria-label={t("lightbox.close")}
          title={t("lightbox.closeKey")}
          onClick={onClose}
          className="flex h-9 w-9 items-center justify-center rounded-control bg-black/75 text-white transition-colors hover:bg-black/85"
        >
          <X className="h-4 w-4" />
        </button>
      </div>

      {/* Keep scroll coordinates LTR even in RTL UI so scrollLeft stays [0, maxScrollLeft] in WebKitGTK. */}
      <div
        ref={viewportRef}
        role="region"
        aria-label={alt || t("lightbox.preview")}
        tabIndex={layout?.pannable ? 0 : undefined}
        data-lightbox-viewport="true"
        onPointerDown={(e) => {
          backdropDownRef.current = e.target === e.currentTarget || e.target === stageRef.current;
        }}
        onClick={(e) => {
          const startedOnBackdrop = backdropDownRef.current;
          backdropDownRef.current = false;
          if (suppressClickRef.current) {
            clearSuppressedClick();
            return;
          }
          if (startedOnBackdrop && (e.target === e.currentTarget || e.target === stageRef.current)) {
            onClose();
          }
        }}
        className="h-full w-full overflow-auto focus-visible:outline-2 focus-visible:outline-offset-[-2px] focus-visible:outline-accent [direction:ltr]"
      >
        <div
          ref={stageRef}
          data-lightbox-stage="true"
          style={
            layout
              ? { width: layout.stageWidth, height: layout.stageHeight, position: "relative" }
              : undefined
          }
          className={layout ? undefined : "flex h-full w-full items-center justify-center p-6"}
        >
          <img
            ref={imgRef}
            src={src}
            alt={alt}
            draggable={false}
            onLoad={(e) => {
              const img = e.currentTarget;
              if (img.naturalWidth > 0 && img.naturalHeight > 0) {
                setNaturalSize({ width: img.naturalWidth, height: img.naturalHeight });
              }
            }}
            onPointerDown={onPointerDown}
            onPointerMove={onPointerMove}
            onPointerUp={(e) => releasePointer(e, false)}
            onPointerCancel={(e) => releasePointer(e, true)}
            onLostPointerCapture={(e) => releasePointer(e, true)}
            onClick={(e) => {
              e.stopPropagation();
              if (suppressClickRef.current) {
                clearSuppressedClick();
                return;
              }
              const rect = viewportRef.current?.getBoundingClientRect();
              const anchor = rect ? { x: e.clientX - rect.left, y: e.clientY - rect.top } : undefined;
              setZoomWithAnchor(!zoomed, anchor);
            }}
            style={
              layout
                ? {
                    position: "absolute",
                    left: layout.offsetX,
                    top: layout.offsetY,
                    width: layout.width,
                    height: layout.height,
                  }
                : undefined
            }
            className={`rounded-surface select-none ${imageCursor} ${
              layout
                ? "max-h-none max-w-none"
                : zoomed
                  ? "max-h-none max-w-none"
                  : "max-h-[86vh] max-w-[88vw] object-contain"
            }`}
          />
        </div>
      </div>
    </div>
  );
}
