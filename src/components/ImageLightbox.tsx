import { useEffect, useRef, useState } from "react";
import { Download, X, ZoomIn, ZoomOut } from "lucide-react";
import { useI18n } from "../i18n";

interface ImageLightboxProps {
  src: string;
  alt: string;
  onClose: () => void;
  /** Shows a "Save image" button. */
  onSave?: () => Promise<void>;
}

/** Full-window cover & chapter illustration viewer with Escape-to-close, focus trapping, and zoom. */
export function ImageLightbox({ src, alt, onClose, onSave }: ImageLightboxProps) {
  const [zoomed, setZoomed] = useState(false);
  const [saving, setSaving] = useState(false);
  const { t } = useI18n();
  const dialogRef = useRef<HTMLDivElement>(null);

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
        setZoomed(true);
      } else if (e.key === "-") {
        setZoomed(false);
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

  return (
    <div
      ref={dialogRef}
      role="dialog"
      aria-modal="true"
      aria-label={alt || t("lightbox.preview")}
      tabIndex={-1}
      onMouseDown={(e) => {
        if (e.target === e.currentTarget) onClose();
      }}
      className="fixed inset-0 z-50 flex flex-col items-center justify-center bg-black/82 p-6 backdrop-blur-md outline-none animate-modal-enter"
    >
      <div className="fixed right-5 top-5 z-10 flex items-center gap-2">
        <button
          type="button"
          aria-label={zoomed ? t("lightbox.zoomOut") : t("lightbox.zoomIn")}
          title={zoomed ? t("lightbox.zoomOutKey") : t("lightbox.zoomInKey")}
          onClick={() => setZoomed((z) => !z)}
          className="flex h-9 w-9 items-center justify-center rounded-full border border-white/15 bg-black/60 text-white/90 transition-colors hover:bg-black/85"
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
            className="flex h-9 w-9 items-center justify-center rounded-full border border-white/15 bg-black/60 text-white/90 transition-colors hover:bg-black/85 aria-disabled:opacity-50"
          >
            <Download className="h-4 w-4" />
          </button>
        )}
        <button
          type="button"
          aria-label={t("lightbox.close")}
          title={t("lightbox.closeKey")}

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
