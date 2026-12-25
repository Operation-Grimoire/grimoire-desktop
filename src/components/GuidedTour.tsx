import { X } from "lucide-react";
import { useCallback, useEffect, useId, useLayoutEffect, useRef, useState } from "react";
import type { ViewName } from "../api/types";
import { useI18n } from "../i18n";
import { useDesktopPrefs } from "../utils/desktopPrefs";
import {
  beginTour,
  findTour,
  moveTour,
  placePopover,
  shownSteps,
  tourFitsView,
  withTourCompleted,
  type GuidedTour,
  type Rect,
  type TourRun,
} from "../utils/guidedTours";
import { Button } from "@/components/ui/button";
import { IconButton } from "@/components/ui/icon-button";

const START_EVENT = "grimoire:guided-tour";
const POPOVER_WIDTH = 320;

/** Starts a tour from anywhere, e.g. Settings. Tours bound to the reader wait until a chapter opens. */
export function startGuidedTour(id: string): void {
  window.dispatchEvent(new CustomEvent<string>(START_EVENT, { detail: id }));
}

function findTarget(target: string): HTMLElement | null {
  return document.querySelector<HTMLElement>(`[data-tour="${CSS.escape(target)}"]`);
}

const hasTarget = (target: string) => findTarget(target) !== null;

function measure(target: string | null): Rect | null {
  const el = target ? findTarget(target) : null;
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
export function GuidedTourHost({
  view,
  onNavigate,
  onActiveChange,
}: {
  view: ViewName;
  onNavigate: (view: ViewName) => void;
  onActiveChange?: (active: boolean) => void;
}) {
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
      setRun(beginTour(tour, hasTarget));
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
        setRun(beginTour(tour, hasTarget));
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
  const active = running || pending !== null;
  useEffect(() => {
    onActiveChange?.(active);
  }, [active, onActiveChange]);
  useEffect(() => () => onActiveChange?.(false), [onActiveChange]);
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
        const move = moveTour(run, tour, delta, hasTarget);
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
  // The update below draws the popover again when a control appears or goes while the tour is open.
  const shown = shownSteps(tour, hasTarget);
  const [, setShownKey] = useState(() => shown.join());
  const before = shown.filter((i) => i < index).length;
  const after = shown.filter((i) => i > index).length;
  const total = before + 1 + after;

  // Follow the target as the window resizes, the page scrolls or the element appears late.
  useEffect(() => {
    let frame = 0;
    const update = () => {
      cancelAnimationFrame(frame);
      frame = requestAnimationFrame(() => {
        setRect((prev) => {
          const next = measure(step.target);
          return sameRect(prev, next) ? prev : next;
        });
        setShownKey(shownSteps(tour, hasTarget).join());
      });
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
  }, [step.target, tour]);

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
      } else if (e.key === "ArrowLeft" && before > 0) {
        e.preventDefault();
        e.stopImmediatePropagation();
        onMove(-1);
      }
    };
    window.addEventListener("keydown", onKey, true);
    return () => window.removeEventListener("keydown", onKey, true);
  }, [onDismiss, onMove, before]);

  const width = Math.min(POPOVER_WIDTH, window.innerWidth - 24);
  const place = placePopover(rect, { width, height }, { width: window.innerWidth, height: window.innerHeight });
  const pad = 6;

  return (
    <div className="pointer-events-none fixed inset-0 z-[60]" data-guided-tour={tour.id}>
      {rect ? (
        <div
          aria-hidden="true"
          className="absolute rounded-surface ring-2 ring-accent transition-all duration-200"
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
        className="pointer-events-auto absolute rounded-dialog border border-border-strong bg-popover p-4 shadow-popover animate-modal-enter"
        style={{ top: place.top, left: place.left, width }}
      >
        <div className="flex items-start justify-between gap-3">
          <h3 id={titleId} className="min-w-0 text-title font-semibold text-foreground">
            {t(step.title)}
          </h3>
          <IconButton size="sm" label={t("tours.end")} tooltip={t("tours.endEsc")} onClick={onDismiss} className="-me-1 -mt-1">
            <X />
          </IconButton>
        </div>
        <p id={bodyId} className="mt-1 text-body text-muted-foreground">
          {t(step.body)}
        </p>
        <div className="mt-4 flex items-center justify-between gap-2">
          <span className="text-meta tabular-nums text-muted-foreground">
            {total > 1 && t("tours.progress", { current: before + 1, total })}
          </span>
          <div className="flex items-center gap-2">
            {before > 0 && <Button onClick={() => onMove(-1)}>{t("common.back")}</Button>}
            <Button ref={nextRef} variant="primary" onClick={() => onMove(1)}>
              {after === 0 ? t("common.done") : t("common.next")}
            </Button>
          </div>
        </div>
      </div>
    </div>
  );
}
