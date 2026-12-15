import { X } from "lucide-react";
import { useCallback, useEffect, useId, useLayoutEffect, useRef, useState } from "react";
import type { ViewName } from "../api/types";
import { useI18n } from "../i18n";
import { useDesktopPrefs } from "../utils/desktopPrefs";
import {
  findTour,
  moveTour,
  placePopover,
  tourFitsView,
  withTourCompleted,
  type GuidedTour,
  type Rect,
  type TourRun,
} from "../utils/guidedTours";

const START_EVENT = "grimoire:guided-tour";
const POPOVER_WIDTH = 320;

/** Starts a tour from anywhere, e.g. Settings. Tours bound to the reader wait until a chapter opens. */
export function startGuidedTour(id: string): void {
  window.dispatchEvent(new CustomEvent<string>(START_EVENT, { detail: id }));
}

function measure(target: string | null): Rect | null {
  if (!target) return null;
  const el = document.querySelector<HTMLElement>(`[data-tour="${CSS.escape(target)}"]`);
  if (!el) return null;
  const r = el.getBoundingClientRect();
  const visible =
    r.width > 0 && r.height > 0 && r.bottom > 0 && r.right > 0 && r.top < window.innerHeight && r.left < window.innerWidth;
  return visible ? { top: r.top, left: r.left, width: r.width, height: r.height } : null;
}

function sameRect(a: Rect | null, b: Rect | null): boolean {
  if (!a || !b) return a === b;
  return a.top === b.top && a.left === b.left && a.width === b.width && a.height === b.height;
}

/**
 * Runs guided tours over the app. Mount once at the root. It never blocks the page: the dim layer
 * ignores the pointer, focus is not trapped, and Escape ends the tour.
 */
export function GuidedTourHost({ view, onNavigate }: { view: ViewName; onNavigate: (view: ViewName) => void }) {
  const [prefs, updatePrefs] = useDesktopPrefs();
  const [run, setRun] = useState<TourRun | null>(null);
  const [pending, setPending] = useState<string | null>(null);
  const viewRef = useRef(view);
  viewRef.current = view;
  const navigateRef = useRef(onNavigate);
  navigateRef.current = onNavigate;
  const openerRef = useRef<HTMLElement | null>(null);
  const completedRef = useRef(prefs.completedTours);
  completedRef.current = prefs.completedTours;

  const finish = useCallback(
    (tour: GuidedTour) => {
      setRun(null);
      updatePrefs({ completedTours: withTourCompleted(completedRef.current, tour) });
    },
    [updatePrefs],
  );

  useEffect(() => {
    const onStart = (e: Event) => {
      const tour = findTour((e as CustomEvent<string>).detail);
      if (!tour) return;
      openerRef.current = document.activeElement instanceof HTMLElement ? document.activeElement : null;
      if (tour.view === "READER" && viewRef.current !== "READER") {
        setRun(null);
        setPending(tour.id);
        return;
      }
      setPending(null);
      if (!tourFitsView(tour, viewRef.current)) {
        // The tour runs once its screen is showing, so nothing ends it on the way there.
        setPending(tour.id);
        navigateRef.current(tour.view ?? "LIBRARY");
        return;
      }
      setRun({ tourId: tour.id, index: 0 });
    };
    window.addEventListener(START_EVENT, onStart);
    return () => window.removeEventListener(START_EVENT, onStart);
  }, []);

  // Start a waiting tour once its screen is up; end a running one when the user leaves its screen.
  useEffect(() => {
    if (pending) {
      const tour = findTour(pending);
      if (tour && tourFitsView(tour, view)) {
        setPending(null);
        setRun({ tourId: tour.id, index: 0 });
      }
      return;
    }
    if (run) {
      const tour = findTour(run.tourId);
      if (!tour || !tourFitsView(tour, view)) setRun(null);
    }
  }, [view, pending, run]);

  // Hand focus back to where it was when the tour began.
  const running = run !== null;
  useEffect(() => {
    if (!running) return;
    return () => {
      const opener = openerRef.current;
      openerRef.current = null;
      if (opener?.isConnected) opener.focus({ preventScroll: true });
    };
  }, [running]);

  const tour = run ? findTour(run.tourId) : undefined;
  if (!run || !tour) return null;
  return (
    <TourPopover
      tour={tour}
      index={run.index}
      onMove={(delta) => {
        const move = moveTour(run, tour, delta);
        if (move.kind === "finish") finish(tour);
        else setRun(move.run);
      }}
      onDismiss={() => finish(tour)}
    />
  );
}

function TourPopover({
  tour,
  index,
  onMove,
  onDismiss,
}: {
  tour: GuidedTour;
  index: number;
  onMove: (delta: 1 | -1) => void;
  onDismiss: () => void;
}) {
  const { t } = useI18n();
  const step = tour.steps[index];
  const titleId = useId();
  const bodyId = useId();
  const popoverRef = useRef<HTMLDivElement>(null);
  const nextRef = useRef<HTMLButtonElement>(null);
  const [rect, setRect] = useState<Rect | null>(() => measure(step.target));
  const [height, setHeight] = useState(160);
  const last = index === tour.steps.length - 1;

  // Follow the target as the window resizes, the page scrolls or the element appears late.
  useEffect(() => {
    let frame = 0;
    const update = () => {
      cancelAnimationFrame(frame);
      frame = requestAnimationFrame(() => setRect((prev) => {
        const next = measure(step.target);
        return sameRect(prev, next) ? prev : next;
      }));
    };
    update();
    const poll = window.setInterval(update, 400);
    window.addEventListener("resize", update);
    window.addEventListener("scroll", update, true);
    return () => {
      cancelAnimationFrame(frame);
      window.clearInterval(poll);
      window.removeEventListener("resize", update);
      window.removeEventListener("scroll", update, true);
    };
  }, [step.target]);

  useLayoutEffect(() => {
    const h = popoverRef.current?.offsetHeight;
    if (h && h !== height) setHeight(h);
  });

  // Move focus to the popover without trapping it; Tab still reaches the page behind.
  useEffect(() => {
    nextRef.current?.focus({ preventScroll: true });
  }, [tour.id, index]);

  // Escape ends the tour before any view handles it (the reader would otherwise close the chapter).
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") {
        e.preventDefault();
        e.stopImmediatePropagation();
        onDismiss();
        return;
      }
      if (!popoverRef.current?.contains(document.activeElement)) return;
      if (e.key === "ArrowRight") {
        e.preventDefault();
        e.stopImmediatePropagation();
        onMove(1);
      } else if (e.key === "ArrowLeft" && index > 0) {
        e.preventDefault();
        e.stopImmediatePropagation();
        onMove(-1);
      }
    };
    window.addEventListener("keydown", onKey, true);
    return () => window.removeEventListener("keydown", onKey, true);
  }, [onDismiss, onMove, index]);

  const width = Math.min(POPOVER_WIDTH, window.innerWidth - 24);
  const place = placePopover(rect, { width, height }, { width: window.innerWidth, height: window.innerHeight });
  const pad = 6;

  return (
    <div className="pointer-events-none fixed inset-0 z-[60]" data-guided-tour={tour.id}>
      {rect ? (
        <div
          aria-hidden="true"
          className="absolute rounded-xl ring-2 ring-[var(--accent)] transition-all duration-200"
          style={{
            top: rect.top - pad,
            left: rect.left - pad,
            width: rect.width + pad * 2,
            height: rect.height + pad * 2,
            boxShadow: "0 0 0 9999px rgb(0 0 0 / 0.38)",
          }}
        />
      ) : (
        <div aria-hidden="true" className="absolute inset-0 bg-black/30" />
      )}
      <div
        ref={popoverRef}
        role="dialog"
        aria-modal="false"
        aria-labelledby={titleId}
        aria-describedby={bodyId}
        className="pointer-events-auto absolute rounded-2xl border border-[var(--border-strong)] bg-[var(--bg-elevated)] p-4 shadow-2xl animate-modal-enter"
        style={{ top: place.top, left: place.left, width }}
      >
        <div className="flex items-start justify-between gap-3">
          <div className="min-w-0">
            <div className="text-[10.5px] font-semibold uppercase tracking-wider text-[var(--accent)]">
              {t(tour.title)} · {t("tours.progress", { current: index + 1, total: tour.steps.length })}
            </div>
            <h3 id={titleId} className="mt-1 text-[14px] font-semibold text-[var(--text-primary)]">
              {t(step.title)}
            </h3>
          </div>
          <button
            type="button"
            aria-label={t("tours.end")}
            title={t("tours.endEsc")}
            onClick={onDismiss}
            className="-mr-1 -mt-1 flex h-7 w-7 shrink-0 items-center justify-center rounded-full text-[var(--text-muted)] transition-colors hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)]"
          >
            <X className="h-3.5 w-3.5" />
          </button>
        </div>
        <p id={bodyId} className="mt-1.5 text-[12.5px] leading-relaxed text-[var(--text-secondary)]">
          {t(step.body)}
        </p>
        <div className="mt-3.5 flex items-center justify-between gap-2">
          <button
            type="button"
            onClick={onDismiss}
            className="h-8 rounded-full px-2.5 text-[12px] font-medium text-[var(--text-secondary)] hover:text-[var(--text-primary)]"
          >
            {last ? t("common.close") : t("tours.skip")}
          </button>
          <div className="flex items-center gap-1.5">
            {index > 0 && (
              <button
                type="button"
                onClick={() => onMove(-1)}
                className="h-8 rounded-full border border-[var(--border-strong)] px-3.5 text-[12px] font-medium text-[var(--text-primary)] transition-colors hover:border-[var(--accent)] hover:text-[var(--accent)]"
              >
                {t("common.back")}
              </button>
            )}
            <button
              ref={nextRef}
              type="button"
              onClick={() => onMove(1)}
              className="h-8 rounded-full bg-[var(--accent)] px-4 text-[12px] font-medium text-[var(--accent-fg)] transition-opacity hover:opacity-90"
            >
              {last ? t("common.done") : t("common.next")}

            </button>
          </div>
        </div>
      </div>
    </div>
  );
}
