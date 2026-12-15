import { useEffect, useMemo, useRef, useState } from "react";
import { Copy, Download, Link, Loader2 } from "lucide-react";
import type { SavedBook } from "../api/types";
import { coverUrl, savePng } from "../api/client";
import { novelStatusLabel, uniqueGenres } from "../utils/novelMeta";
import { richTextToPlain } from "../utils/safeHtml";
import {
  applyShareOptions,
  shareCardFileName,
  shareProgress,
  type ShareCardData,
  type ShareCardOptions,
} from "../utils/shareCard";
import { canvasPng, drawShareCard, loadCover } from "../utils/shareCardCanvas";
import { ModalDialog } from "./ModalDialog";
import { useToast } from "./Toast";
import { ToggleSwitch } from "./ToggleSwitch";

const SECONDARY =
  "inline-flex h-9 items-center gap-2 rounded-full border border-[var(--border-strong)] bg-[var(--bg-surface)] px-4 text-[13px] font-medium text-[var(--text-primary)] transition-colors hover:bg-[var(--bg-surface-hover)] disabled:opacity-40";

/** Android's share dialog: a card image of the novel, to copy or save. */
export function ShareNovelModal({
  book,
  sourceName,
  coverBaseUrl,
  offline,
  onClose,
}: {
  book: SavedBook;
  /** Null when the source is not installed. */
  sourceName: string | null;
  coverBaseUrl: string | null;
  offline: boolean;
  onClose: () => void;
}) {
  const { showToast } = useToast();
  const canvasRef = useRef<HTMLCanvasElement>(null);
  const [options, setOptions] = useState<ShareCardOptions>({ synopsis: true, rating: true, progress: true });
  // Undefined while loading; null when no cover could be loaded.
  const [cover, setCover] = useState<HTMLImageElement | null | undefined>(undefined);
  const [png, setPng] = useState<Blob | null>(null);
  const [failed, setFailed] = useState(false);
  const [saving, setSaving] = useState(false);

  // Every state event brings a new book object; redraw only when something on the card changed.
  const key = JSON.stringify({
    title: book.novel.title,
    author: book.novel.author,
    source: sourceName,
    status: novelStatusLabel(book.novel.status),
    genres: uniqueGenres(book.novel.genres),
    synopsis: book.novel.description ? richTextToPlain(book.novel.description) || null : null,
    rating: book.userRating,
    progress: shareProgress(book.readCount, book.totalChapters, book.lockedCount),
  } satisfies ShareCardData);
  const data = useMemo(() => JSON.parse(key) as ShareCardData, [key]);

  const rawCover = book.novel.thumbnailUrl;
  useEffect(() => {
    let active = true;
    setCover(undefined);
    // The engine's cover proxy allows CORS; the site itself is only worth trying while online.
    void loadCover([coverUrl(coverBaseUrl, rawCover), offline ? null : rawCover]).then((image) => {
      if (active) setCover(image);
    });
    return () => {
      active = false;
    };
  }, [coverBaseUrl, rawCover, offline]);

  useEffect(() => {
    const visible = canvasRef.current;
    if (cover === undefined || !visible) return;
    let active = true;
    setPng(null);
    setFailed(false);
    // Drawn aside, so a slower earlier drawing never ends up on screen or in the copied image.
    const canvas = document.createElement("canvas");
    void (async () => {
      try {
        await drawShareCard(canvas, applyShareOptions(data, options), cover);
        const blob = await canvasPng(canvas);
        if (!active) return;
        visible.width = canvas.width;
        visible.height = canvas.height;
        visible.getContext("2d")?.drawImage(canvas, 0, 0);
        setPng(blob);
      } catch {
        if (active) setFailed(true);
      }
    })();
    return () => {
      active = false;
    };
  }, [data, options, cover]);

  const copyImage = () => {
    if (!png) return;
    const unavailable = () => showToast("This system can't copy images. Use Save PNG instead.", "error");
    if (typeof ClipboardItem === "undefined" || !navigator.clipboard?.write) {
      unavailable();
      return;
    }
    navigator.clipboard
      .write([new ClipboardItem({ "image/png": png })])
      .then(() => showToast("Copied the card", "success"))
      .catch(unavailable);
  };

  const saveImage = async () => {
    if (!png || saving) return;
    setSaving(true);
    try {
      if (await savePng(png, shareCardFileName(data.title))) showToast("Saved the card", "success");
    } catch (err) {
      showToast(`Could not save the card: ${err instanceof Error ? err.message : String(err)}`, "error");
    } finally {
      setSaving(false);
    }
  };

  const toggles: { id: keyof ShareCardOptions; label: string; available: boolean }[] = [
    { id: "synopsis", label: "Synopsis", available: data.synopsis != null },
    { id: "rating", label: "Your rating", available: data.rating != null },
    { id: "progress", label: "Reading progress", available: data.progress != null },
  ];
  const shown = toggles.filter((t) => t.available);

  return (
    <ModalDialog
      title="Share card"
      onClose={onClose}
      widthClass="w-[620px] max-w-[calc(100vw-32px)]"
      footer={
        <>
          {/^https?:\/\//i.test(book.novelUrl) ? (
            <button
              type="button"
              className={SECONDARY}
              onClick={() => {
                navigator.clipboard
                  .writeText(book.novelUrl)
                  .then(() => showToast("Copied novel URL", "success"))
                  .catch(() => showToast("Could not copy URL", "error"));
              }}
            >
              <Link className="h-3.5 w-3.5" />
              Copy link
            </button>
          ) : (
            <span />
          )}
          <div className="flex gap-2">
            <button type="button" className={SECONDARY} disabled={!png} onClick={copyImage}>
              <Copy className="h-3.5 w-3.5" />
              Copy image
            </button>
            <button
              type="button"
              disabled={!png}
              aria-disabled={saving}
              onClick={() => void saveImage()}
              className="inline-flex h-9 items-center gap-2 rounded-full bg-[var(--accent)] px-5 text-[13px] font-medium text-[var(--accent-fg)] transition-opacity hover:opacity-90 disabled:opacity-40 aria-disabled:opacity-40"
            >
              <Download className="h-3.5 w-3.5" />
              Save PNG
            </button>
          </div>
        </>
      }
    >
      <div className="flex flex-col items-center gap-5 sm:flex-row sm:items-start">
        <div className="relative aspect-[2/3] h-[min(54vh,465px)] shrink-0 overflow-hidden rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]">
          <canvas
            ref={canvasRef}
            role="img"
            aria-label={`Share card for ${data.title}`}
            aria-busy={!png && !failed}
            className={`h-full w-full ${failed ? "invisible" : ""}`}
          />
          {!png && (
            <div
              role="status"
              className="absolute inset-0 flex items-center justify-center p-4 text-center text-[13px] text-[var(--text-secondary)]"
            >
              {failed ? (
                "The card could not be drawn."
              ) : (
                <Loader2 className="h-5 w-5 animate-spin" aria-label="Drawing the card" />
              )}
            </div>
          )}
        </div>
        {shown.length > 0 && (
          <div className="w-full min-w-0 flex-1">
            <h4 className="text-[12px] font-medium text-[var(--text-secondary)]">Show on the card</h4>
            <div className="mt-1 divide-y divide-[var(--border-hairline)]">
              {shown.map(({ id, label }) => (
                <div key={id} className="flex items-center justify-between gap-3 py-3 text-[13.5px]">
                  <span>{label}</span>
                  <ToggleSwitch
                    label={`Show ${label.toLowerCase()}`}
                    checked={options[id]}
                    onChange={(checked) => setOptions((current) => ({ ...current, [id]: checked }))}
                  />
                </div>
              ))}
            </div>
          </div>
        )}
      </div>
    </ModalDialog>
  );
}
