import { useEffect, useState } from "react";
import { BookOpen } from "lucide-react";

interface CoverImageProps {
  src: string | null;
  alt: string;
  className?: string;
  iconClassName?: string;
  loading?: "lazy" | "eager";
}

/** Cover thumbnail with automatic fallback reset whenever `src` changes. */
export function CoverImage({
  src,
  alt,
  className = "h-full w-full object-cover",
  iconClassName = "h-6 w-6 stroke-[1.35] opacity-40",
  loading = "lazy",
}: CoverImageProps) {
  const [failed, setFailed] = useState(false);

  useEffect(() => {
    setFailed(false);
  }, [src]);

  if (!src || failed) {
    return (
      <div className="flex h-full w-full items-center justify-center bg-gradient-to-br from-[var(--bg-surface)] to-[var(--bg-elevated)] text-[var(--text-muted)]">
        <BookOpen className={iconClassName} />
      </div>
    );
  }

  return (
    <img
      src={src}
      alt={alt}
      loading={loading}
      onError={() => setFailed(true)}
      className={className}
    />
  );
}
