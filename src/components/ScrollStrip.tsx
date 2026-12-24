import { useCallback, useEffect, useLayoutEffect, useRef, useState, type ReactNode } from "react";
import { useI18n } from "../i18n";

const FADE = "32px";

/**
 * One line of tabs that scrolls sideways when it does not fit. A faded edge shows that there is more, the wheel
 * scrolls it, and a newly pressed tab is brought into view.
 */
export function ScrollStrip({ active, children }: {
  /** Identifies the pressed tab; a change scrolls to it. */
  active: string | number;
  children: ReactNode;
}) {
  const { dir } = useI18n();
  const ref = useRef<HTMLDivElement>(null);
  const [more, setMore] = useState({ start: false, end: false });

  const measure = useCallback(() => {
    const strip = ref.current;
    if (!strip) return;
    // Counted from the start side: negative in right-to-left languages.
    const position = Math.abs(strip.scrollLeft);
    const start = position > 1;
    const end = position < strip.scrollWidth - strip.clientWidth - 1;
    setMore((current) => (current.start === start && current.end === end ? current : { start, end }));
  }, []);

  useEffect(() => {
    const strip = ref.current;
    if (!strip) return;
    const observer = new ResizeObserver(measure);
    observer.observe(strip);
    return () => observer.disconnect();
  }, [measure]);

  useLayoutEffect(() => {
    ref.current?.querySelector('[aria-pressed="true"]')?.scrollIntoView({ block: "nearest", inline: "nearest" });
  }, [active]);
  // The tabs can change while the strip is scrolled elsewhere; only the fades follow that.
  useLayoutEffect(measure, [children, measure]);

  const left = dir === "rtl" ? more.end : more.start;
  const right = dir === "rtl" ? more.start : more.end;
  return (
    <div
      ref={ref}
      onScroll={measure}
      onWheel={(e) => {
        if (Math.abs(e.deltaY) > Math.abs(e.deltaX)) e.currentTarget.scrollLeft += dir === "rtl" ? -e.deltaY : e.deltaY;
      }}
      style={
        left || right
          ? { maskImage: `linear-gradient(to right, transparent, black ${left ? FADE : 0}, black calc(100% - ${right ? FADE : "0px"}), transparent)` }
          : undefined
      }
      // The padding keeps focus rings inside the clipped area; tabs stop short of the fade.
      className="-m-1 flex min-w-0 flex-1 items-center gap-1 overflow-x-auto p-1 [scrollbar-width:none] *:scroll-mx-9 [&::-webkit-scrollbar]:hidden"
    >
      {children}
    </div>
  );
}
