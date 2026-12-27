import { useCallback, useEffect, useState } from "react";

const savedScrollTop = new Map<string, number>();

/**
 * Preserves and restores a scrollable container's position across navigation,
 * conditional branch mounts, and tab switches. Attach the returned callback ref
 * directly to the scrolling element.
 */
export function useScrollMemory(key: string): (el: HTMLElement | null) => void {
  return useScrollContainer(key).scrollRef;
}

/** Also expose the current element for virtual lists observing this scroll container. */
export function useScrollContainer(key: string) {
  const [node, setNode] = useState<HTMLElement | null>(null);

  const ref = useCallback((el: HTMLElement | null) => {
    setNode(el);
  }, []);

  useEffect(() => {
    if (!node) return;
    const prev = savedScrollTop.get(key) ?? 0;
    const rafId = requestAnimationFrame(() => {
      node.scrollTop = prev;
    });
    const onScroll = () => {
      savedScrollTop.set(key, node.scrollTop);
    };
    node.addEventListener("scroll", onScroll, { passive: true });
    return () => {
      cancelAnimationFrame(rafId);
      // Only record scrollTop while the node is still mounted; detached nodes always report 0.
      if (node.isConnected) {
        savedScrollTop.set(key, node.scrollTop);
      }
      node.removeEventListener("scroll", onScroll);
    };
  }, [key, node]);

  return { scrollRef: ref, scroller: node };
}
