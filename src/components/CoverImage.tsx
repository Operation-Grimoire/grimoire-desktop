import { createContext, useContext, useEffect, useRef, useState, type ReactNode } from "react";
import { BookOpen } from "lucide-react";

const CoverRetryContext = createContext(0);

/** Whether a cover URL can be retried over the network (including the local cover proxy). */
export function isRemoteCoverUrl(src: string | null): boolean {
  return Boolean(src && /^https?:\/\//i.test(src));
}

/** Whether a previously failed cover should clear its error state and reload on a new retry signal. */
export function shouldRetryCoverLoad(
  src: string | null,
  failed: boolean,
  prevSignal: number,
  nextSignal: number,
): boolean {
  return failed && nextSignal > prevSignal && isRemoteCoverUrl(src);
}

/**
 * Broadcasts a retry generation to all mounted [CoverImage] instances whenever app offline mode
 * transitions `true -> false` or the browser fires an `online` event.
 */
export function CoverRetryProvider({ offline, children }: { offline: boolean; children: ReactNode }) {
  const [generation, setGeneration] = useState(0);
  const prevOffline = useRef(offline);

  useEffect(() => {
    if (prevOffline.current && !offline) {
      setGeneration((g) => g + 1);
    }
    prevOffline.current = offline;
  }, [offline]);

  useEffect(() => {
    if (typeof window === "undefined") return;
    const onOnline = () => setGeneration((g) => g + 1);
    window.addEventListener("online", onOnline);
    return () => window.removeEventListener("online", onOnline);
  }, []);

  return <CoverRetryContext.Provider value={generation}>{children}</CoverRetryContext.Provider>;
}

interface CoverImageProps {
  src: string | null;
  alt: string;
  className?: string;
  iconClassName?: string;
  loading?: "lazy" | "eager";
  /** Optional caller-driven counter that triggers a reload of a failed remote cover when incremented. */
  retryKey?: number;
}

/** Cover thumbnail with automatic fallback reset whenever `src` changes or connectivity returns. */
export function CoverImage({
  src,
  alt,
  className = "h-full w-full object-cover",
  iconClassName = "h-6 w-6 stroke-[1.35] opacity-40",
  loading = "lazy",
  retryKey = 0,
}: CoverImageProps) {
  const contextRetry = useContext(CoverRetryContext);
  const signal = contextRetry + retryKey;
  const [failed, setFailed] = useState(false);
  const [attempt, setAttempt] = useState(0);
  const lastSignal = useRef(signal);

  useEffect(() => {
    setFailed(false);
    setAttempt(0);
  }, [src]);

  useEffect(() => {
    if (shouldRetryCoverLoad(src, failed, lastSignal.current, signal)) {
      setFailed(false);
      setAttempt((a) => a + 1);
    }
    lastSignal.current = signal;
  }, [src, failed, signal]);

  if (!src || failed) {
    return (
      <div className="flex h-full w-full items-center justify-center bg-surface text-faint">
        <BookOpen className={iconClassName} />
      </div>
    );
  }

  return (
    <img
      key={attempt}
      src={src}
      alt={alt}
      loading={loading}
      onError={() => setFailed(true)}
      className={className}
    />
  );
}
