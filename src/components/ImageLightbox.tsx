import { useEffect, useState } from "react";
import { X, ZoomIn, ZoomOut } from "lucide-react";

interface ImageLightboxProps {
  src: string;
  alt: string;
  onClose: () => void;
}

/** Full-window cover & chapter illustration viewer with Escape-to-close and click zoom. */
export function ImageLightbox({ src, alt, onClose }: ImageLightboxProps) {
  const [zoomed, setZoomed] = useState(false);

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") {
        e.preventDefault();
        e.stopPropagation();
        onClose();
      } else if (e.key === "+" || e.key === "=") {
        setZoomed(true);
      } else if (e.key === "-") {
        setZoomed(false);
      }
    };
    window.addEventListener("keydown", onKey, true);
    return () => window.removeEventListener("keydown", onKey, true);
  }, [onClose]);

  return (
    <div
      role="dialog"
      aria-modal="true"
      aria-label={alt || "Image preview"}
      onMouseDown={(e) => {
        if (e.target === e.currentTarget) onClose();
      }}
      className="fixed inset-0 z-50 flex flex-col items-center justify-center bg-black/82 p-6 backdrop-blur-md animate-modal-enter"
    >
      <div className="fixed right-5 top-5 z-10 flex items-center gap-2">
        <button
          type="button"
          aria-label={zoomed ? "Zoom out" : "Zoom in"}
          title={zoomed ? "Zoom out (-)" : "Zoom in (+)"}
          onClick={() => setZoomed((z) => !z)}
          className="flex h-9 w-9 items-center justify-center rounded-full border border-white/15 bg-black/60 text-white/90 transition-colors hover:bg-black/85"
        >
          {zoomed ? <ZoomOut className="h-4 w-4" /> : <ZoomIn className="h-4 w-4" />}
        </button>
        <button
          type="button"
          aria-label="Close image preview"
          title="Close (Esc)"
          onClick={onClose}
          className="flex h-9 w-9 items-center justify-center rounded-full border border-white/15 bg-black/60 text-white/90 transition-colors hover:bg-black/85"
        >
          <X className="h-4 w-4" />
        </button>
      </div>

      <div className="flex max-h-full max-w-full items-center justify-center overflow-auto">
        <img
          src={src}
          alt={alt}
          onClick={(e) => {
            e.stopPropagation();
            setZoomed((z) => !z);
          }}
          className={`rounded-xl shadow-2xl transition-transform duration-200 ${
            zoomed
              ? "max-h-none max-w-none cursor-zoom-out scale-125"
              : "max-h-[86vh] max-w-[88vw] cursor-zoom-in object-contain"
          }`}
        />
      </div>

      {alt && (
        <div className="mt-3 max-w-[70vw] truncate rounded-full bg-black/55 px-3.5 py-1 text-[12px] text-white/80">
          {alt}
        </div>
      )}
    </div>
  );
}
