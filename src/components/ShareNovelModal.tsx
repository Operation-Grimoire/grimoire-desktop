import { useEffect, useMemo, useRef, useState } from "react";
import { Loader2 } from "lucide-react";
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
import { SwitchRow } from "./SettingRow";
import { Button } from "@/components/ui/button";
import { useI18n } from "../i18n";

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
  const { t } = useI18n();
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
    const unavailable = () => showToast(t("share.cantCopyImages"), "error");
    if (typeof ClipboardItem === "undefined" || !navigator.clipboard?.write) {
      unavailable();
      return;
    }
    navigator.clipboard
      .write([new ClipboardItem({ "image/png": png })])
      .then(() => showToast(t("share.copied"), "success"))
      .catch(unavailable);
  };

  const saveImage = async () => {
    if (!png || saving) return;
    setSaving(true);
    try {
      if (await savePng(png, shareCardFileName(data.title))) showToast(t("share.saved"), "success");
    } catch (err) {
      showToast(t("share.saveFailed", { error: err instanceof Error ? err.message : String(err) }), "error");
    } finally {
      setSaving(false);
    }
  };

  const toggles: { id: keyof ShareCardOptions; label: string; available: boolean }[] = [
    { id: "synopsis", label: t("share.synopsis"), available: data.synopsis != null },
    { id: "rating", label: t("share.yourRating"), available: data.rating != null },
    { id: "progress", label: t("share.readingProgress"), available: data.progress != null },
  ];
  const shown = toggles.filter((t) => t.available);

  return (
    <ModalDialog
      title={t("share.title")}
      onClose={onClose}
      widthClass="w-[620px] max-w-[calc(100vw-32px)]"
      footer={
        <>
          {/^https?:\/\//i.test(book.novelUrl) ? (
            <Button
              onClick={() => {
                navigator.clipboard
                  .writeText(book.novelUrl)
                  .then(() => showToast(t("share.copiedUrl"), "success"))
                  .catch(() => showToast(t("share.copyUrlFailed"), "error"));
              }}
            >
              {t("share.copyLink")}
            </Button>
          ) : (
            <span />
          )}
          <div className="flex gap-2">
            <Button disabled={!png} onClick={copyImage}>
              {t("share.copyImage")}
            </Button>
            <Button
              variant="primary"
              disabled={!png}
              aria-disabled={saving}
              onClick={() => void saveImage()}
              className="aria-disabled:opacity-50"
            >
              {t("share.savePng")}
            </Button>
          </div>
        </>
      }
    >
      <div className="flex flex-col items-center gap-5 sm:flex-row sm:items-start">
        <div className="relative aspect-[2/3] h-[min(54vh,465px)] shrink-0 overflow-hidden rounded-surface bg-surface">
          <canvas
            ref={canvasRef}
            role="img"
            aria-label={t("share.cardFor", { title: data.title })}
            aria-busy={!png && !failed}
            className={`h-full w-full ${failed ? "invisible" : ""}`}
          />
          {!png && (
            <div
              role="status"
              className="absolute inset-0 flex items-center justify-center p-4 text-center text-body text-muted-foreground"
            >
              {failed ? (
                t("share.drawFailed")
              ) : (
                <Loader2 className="h-5 w-5 animate-spin" aria-label={t("share.drawing")} />
              )}
            </div>
          )}
        </div>
        {shown.length > 0 && (
          <div className="w-full min-w-0 flex-1">
            <h3 className="mb-1 text-body font-semibold text-foreground">{t("share.showOnCard")}</h3>
            {shown.map(({ id, label }) => (
              <SwitchRow
                key={id}
                title={label}
                checked={options[id]}
                onChange={(checked) => setOptions((current) => ({ ...current, [id]: checked }))}
              />
            ))}
          </div>
        )}
      </div>
    </ModalDialog>
  );
}
