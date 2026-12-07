import { useEffect, type RefObject } from "react";

const savedScrollTop = new Map<string, number>();

/** Preserves and restores a view's scroll position across section/book navigation. */
export function useScrollMemory(key: string, ref: RefObject<HTMLElement | null>) {
  useEffect(() => {
    const el = ref.current;
    if (!el) return;
    const prev = savedScrollTop.get(key);
    if (typeof prev === "number" && prev > 0) {
      requestAnimationFrame(() => {
        if (ref.current) ref.current.scrollTop = prev;
      });
    }
    const onScroll = () => {
      if (ref.current) savedScrollTop.set(key, ref.current.scrollTop);
    };
    el.addEventListener("scroll", onScroll, { passive: true });
    return () => {
      savedScrollTop.set(key, el.scrollTop);
      el.removeEventListener("scroll", onScroll);
    };
  }, [key, ref]);
}
