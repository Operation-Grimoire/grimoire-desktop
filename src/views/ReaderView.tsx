import React, { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useVirtualizer } from "@tanstack/react-virtual";
import { getCurrentWindow } from "@tauri-apps/api/window";
import {
  ArrowLeft,
  ChevronDown,
  ChevronLeft,
  ChevronRight,
  ChevronUp,
  Download,
  ExternalLink,
  Globe,
  Check,
  CheckCircle2,
  CircleCheck,
  HardDriveDownload,
  Headphones,
  Type,
  List,
  Lock,
  Search,
  X,
  AlignLeft,
  AlignCenter,
  AlignRight,
  AlignJustify,
  Eye,
  EyeOff,
  Maximize2,
  Minimize2,
  Info,
  Sparkles,
  MoreHorizontal,
} from "lucide-react";
import type {
  Chapter,
  MarkAsReadStrategy,
  ReaderColorTheme,
  ReaderFont,
  ReaderState,
  ReaderTextAlign,
  DesktopReaderSettings,
} from "../api/types";
import { coverUrl, openExternalUrl, rpc } from "../api/client";
import { openSourceBrowser } from "../api/sourceBrowser";
import { platform } from "../utils/platform";
import { MAC_LIGHTS_CLEARANCE, WindowControls, useTrafficLights } from "../components/WindowControls";
import { ImageLightbox } from "../components/ImageLightbox";
import { useToast } from "../components/Toast";
import { renderSafeHtml } from "../utils/safeHtml";
import { sourcePage } from "../utils/sourcePage";
import { saveImage } from "../utils/saveImage";
import { registerReaderFlush } from "../utils/readerFlush";
import { createReadingIdleSync, type ReadingIdleSync } from "../utils/readingIdleSync";
import { progressFractionForScroll, scrollTopForFraction } from "../utils/readerProgress";
import { READER_WIDTH_PX, useDesktopPrefs, type DesktopPrefs, type ReaderWidthPreset } from "../utils/desktopPrefs";
import { ToggleSwitch } from "../components/ToggleSwitch";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from "@/components/ui/dropdown-menu";
import { Popover, PopoverContent, PopoverTrigger } from "@/components/ui/popover";
import { Slider } from "@/components/ui/slider";
import { Tabs, TabsContent, TabsList, TabsTrigger } from "@/components/ui/tabs";
import { ToggleGroup, ToggleGroupItem } from "@/components/ui/toggle-group";
import { cn } from "@/lib/utils";
import { readAloud, useReadAloud } from "../utils/readAloudRuntime";
import { readAloudShortcut } from "../utils/readAloudVoices";
import { t as translate, useI18n, type MessageKey } from "../i18n";

const RTL_LANGS = new Set(["ar", "he", "fa", "ur"]);
const GRIMOIRE_RE = /\b(grimoires?)\b/gi;

function escapeRegex(value: string): string {
  return value.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}

type SearchMatchRange = { start: number; end: number; matchIdx: number };

function collectPlainText(node: React.ReactNode): string {
  if (typeof node === "string") return node;
  if (typeof node === "number") return String(node);
  if (Array.isArray(node)) return node.map(collectPlainText).join("");
  if (React.isValidElement<{ children?: React.ReactNode }>(node)) {
    if (node.type === "br") return "\n";
    if (node.props.children != null) return collectPlainText(node.props.children);
  }
  return "";
}

function applySearchRanges(
  node: React.ReactNode,
  ranges: SearchMatchRange[],
  activeIdx: number,
  cursor: { offset: number },
  keyPrefix: string,
): React.ReactNode {
  if (typeof node === "string" || typeof node === "number") {
    const text = String(node);
    const start = cursor.offset;
    const end = start + text.length;
    cursor.offset = end;

    const overlapping = ranges.filter((r) => r.end > start && r.start < end);
    if (overlapping.length === 0) return node;

    const parts: React.ReactNode[] = [];
    let pos = start;
    overlapping.forEach((range, idx) => {
      const segStart = Math.max(start, range.start);
      const segEnd = Math.min(end, range.end);
      if (segStart > pos) {
        parts.push(text.slice(pos - start, segStart - start));
      }
      const isActive = range.matchIdx === activeIdx;
      parts.push(
        <mark
          key={`${keyPrefix}-${idx}-${range.matchIdx}`}
          data-find-match={range.matchIdx}
          className={
            isActive
              ? "rounded-xs bg-[var(--accent)] px-0.5 text-[var(--accent-fg)] ring-2 ring-[var(--accent)]/50"
              : "rounded-xs bg-amber-400/35 px-0.5 text-inherit"
          }
        >
          {text.slice(segStart - start, segEnd - start)}
        </mark>,
      );
      pos = segEnd;
    });
    if (pos < end) {
      parts.push(text.slice(pos - start));
    }
    return parts;
  }
  if (Array.isArray(node)) {
    return node.map((child, idx) =>
      applySearchRanges(child, ranges, activeIdx, cursor, `${keyPrefix}-${idx}`),
    );
  }
  if (React.isValidElement<{ children?: React.ReactNode }>(node)) {
    if (node.type === "br") {
      cursor.offset += 1;
      return node;
    }
    if (node.props.children != null) {
      return React.cloneElement(node, {
        children: applySearchRanges(node.props.children, ranges, activeIdx, cursor, keyPrefix),
      });
    }
  }
  return node;
}

function highlightSearchNode(
  node: React.ReactNode,
  regex: RegExp,
  activeIdx: number,
  counter: { current: number },
  keyPrefix = "f",
): React.ReactNode {
  const flat = collectPlainText(node);
  if (!flat) return node;
  const matcher = new RegExp(regex.source, regex.flags);
  const ranges: SearchMatchRange[] = [];
  let match: RegExpExecArray | null;
  while ((match = matcher.exec(flat)) !== null) {
    if (match[0].length === 0) break;
    ranges.push({
      start: match.index,
      end: match.index + match[0].length,
      matchIdx: counter.current++,
    });
  }
  if (ranges.length === 0) return node;
  return applySearchRanges(node, ranges, activeIdx, { offset: 0 }, keyPrefix);
}

export const READER_THEMES: Record<
  ReaderColorTheme,
  { bg: string; fg: string; muted: string; border: string; barBg: string; controlTone: "light" | "dark" }
> = {
  LIGHT: {
    bg: "#ffffff",
    fg: "#1a1a1f",
    muted: "#6d6d7a",
    border: "rgba(0,0,0,0.085)",
    barBg: "rgba(255,255,255,0.9)",
    controlTone: "dark",
  },
  SEPIA: {
    bg: "#fbf0d9",
    fg: "#4a3728",
    muted: "#876e56",
    border: "rgba(74,55,40,0.13)",
    barBg: "rgba(251,240,217,0.92)",
    controlTone: "dark",
  },
  DARK: {
    bg: "#16161d",
    fg: "#d8dae6",
    muted: "#7e8094",
    border: "rgba(255,255,255,0.085)",
    barBg: "rgba(22,22,29,0.9)",
    controlTone: "light",
  },
  BLACK: {
    bg: "#000000",
    fg: "#cccccc",
    muted: "#707070",
    border: "rgba(255,255,255,0.1)",
    barBg: "rgba(0,0,0,0.92)",
    controlTone: "light",
  },
};

export function resolveReaderTheme(
  colorTheme: ReaderColorTheme | null,
  appDark: boolean,
  amoledBlack: boolean,
): ReaderColorTheme {
  if (colorTheme) return colorTheme;
  if (!appDark) return "LIGHT";
  return amoledBlack ? "BLACK" : "DARK";
}

const FONT_FAMILIES: Record<ReaderFont, string> = {
  DEFAULT: '"Inter Variable", "Inter", -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif',
  SERIF: '"Newsreader Variable", "Newsreader", "Iowan Old Style", Georgia, serif',
  MONOSPACE: '"JetBrains Mono Variable", "JetBrains Mono", ui-monospace, monospace',
};

function highlightGrimoireNode(
  node: React.ReactNode,
  onToggle: () => void,
  keyPrefix = "g",
): React.ReactNode {
  if (typeof node === "string") {
    if (!GRIMOIRE_RE.test(node)) return node;
    GRIMOIRE_RE.lastIndex = 0;
    const parts = node.split(GRIMOIRE_RE);
    return parts.map((part, idx) =>
      idx % 2 === 1 ? (
        <button
          key={`${keyPrefix}-${idx}`}
          type="button"
          className="grimoire-word"
          title={translate("reader.easterEgg")}
          onClick={(e) => {
            e.stopPropagation();
            onToggle();
          }}
        >
          {part}
        </button>
      ) : (
        part
      ),
    );
  }
  if (Array.isArray(node)) {
    return node.map((child, idx) => highlightGrimoireNode(child, onToggle, `${keyPrefix}-${idx}`));
  }
  if (React.isValidElement<{ children?: React.ReactNode }>(node) && node.props.children != null) {
    return React.cloneElement(node, {
      children: highlightGrimoireNode(node.props.children, onToggle, keyPrefix),
    });
  }
  return node;
}

const READER_THEME_LABELS: Record<ReaderColorTheme, MessageKey> = {
  LIGHT: "settings.readerLight",
  SEPIA: "settings.readerSepia",
  DARK: "settings.readerDark",
  BLACK: "settings.readerBlack",
};

export function ReaderView({
  state,
  coverBaseUrl,
  appDark,
  onChapterSwitchStart,
  onChapterSwitchFail,
}: {
  state: ReaderState;
  coverBaseUrl: string | null;
  appDark: boolean;
  onChapterSwitchStart: () => void;
  onChapterSwitchFail: () => void;
}) {
  const book = state.book;
  const chapter = state.chapter;
  const settings = state.readerSettings;
  const [desktopPrefs, updateDesktopPrefs] = useDesktopPrefs();
  const { t } = useI18n();
  const { showToast } = useToast();

  const scrollRef = useRef<HTMLDivElement>(null);
  const findInputRef = useRef<HTMLInputElement>(null);
  const restoredFor = useRef<string | null>(null);
  const autoMarkedFor = useRef<string | null>(null);
  const saveTimer = useRef<number | null>(null);
  const idleSync = useRef<ReadingIdleSync | null>(null);
  idleSync.current ??= createReadingIdleSync({ send: () => void rpc("readingPaused").catch(() => {}) });
  const restoring = useRef(false);

  const [showSettings, setShowSettings] = useState(false);
  const [showToc, setShowToc] = useState(false);
  const [showFind, setShowFind] = useState(false);
  const [findQuery, setFindQuery] = useState("");
  const [findActiveIdx, setFindActiveIdx] = useState(0);
  const [findMatchCount, setFindMatchCount] = useState(0);

  const speech = useReadAloud();
  const ttsOpen = Boolean(speech?.open);

  const lights = useTrafficLights();
  const [chromeVisible, setChromeVisible] = useState(true);
  const [chapterPercent, setChapterPercent] = useState(0);
  const [revealedImages, setRevealedImages] = useState<Set<number>>(() => new Set());
  const [lightboxImage, setLightboxImage] = useState<{ src: string; url: string; alt: string } | null>(null);
  const [isFullscreen, setIsFullscreen] = useState(false);

  const effectiveTheme: ReaderColorTheme = resolveReaderTheme(
    settings.colorTheme,
    appDark,
    desktopPrefs.amoledBlack,
  );
  const palette = READER_THEMES[effectiveTheme];
  const maxWidthPx = READER_WIDTH_PX[desktopPrefs.readerWidth].px;

  const ordered = book?.chapters ?? [];
  const currentIdx = chapter ? ordered.findIndex((c) => c.url === chapter.url) : -1;
  const prevChapter = useMemo(() => {
    for (let i = currentIdx - 1; i >= 0; i--) {
      if (!ordered[i].locked) return ordered[i];
    }
    return null;
  }, [ordered, currentIdx]);
  const nextChapter = useMemo(() => {
    for (let i = currentIdx + 1; i < ordered.length; i++) {
      if (!ordered[i].locked) return ordered[i];
    }
    return null;
  }, [ordered, currentIdx]);

  const saved = Boolean(chapter && ordered[currentIdx]?.downloaded);
  const chapterKey = book && chapter ? JSON.stringify([book.sourceId, book.novelUrl, chapter.url]) : null;

  const imageOrdinals = useMemo(
    () => state.pages.filter((p) => p.kind === "image").map((p) => p.ordinal),
    [state.pages],
  );
  const speaking = speech?.phase === "playing";
  const spokenOrdinal =
    ttsOpen && speech?.chapter?.url === chapter?.url ? (speech?.chapter?.utterances[speech.index]?.ordinal ?? null) : null;
  const findRegex = useMemo(() => {
    const q = findQuery.trim();
    return q ? new RegExp(`(${escapeRegex(q)})`, "gi") : null;
  }, [findQuery]);
  const allImagesRevealed =
    imageOrdinals.length > 0 && imageOrdinals.every((ord) => revealedImages.has(ord));

  const previewSnippet = useMemo(() => {
    for (const p of state.pages) {
      if (p.kind === "text") {
        const clean = p.text.replace(/\s+/g, " ").trim();
        if (clean.length >= 24) {
          return clean.length > 155 ? `${clean.slice(0, 155).trimEnd()}…` : clean;
        }
      }
    }
    return t("reader.previewSample");
  }, [state.pages, t]);

  // Per-novel text alignment with RTL language awareness matching Android ReaderTextLayout.
  const effectiveAlign: ReaderTextAlign =
    book && book.readerTextAlign !== "AUTO" ? book.readerTextAlign : settings.textAlign;
  const isRtlLang = Boolean(book && RTL_LANGS.has(book.novel.lang.toLowerCase()));
  const textDir: "ltr" | "rtl" | "auto" =
    effectiveAlign === "LEFT" ? "ltr" : effectiveAlign === "RIGHT" ? "rtl" : isRtlLang ? "rtl" : "auto";
  const cssAlign: "start" | "left" | "right" | "center" | "justify" =
    effectiveAlign === "AUTO"
      ? "start"
      : (effectiveAlign.toLowerCase() as "left" | "right" | "center" | "justify");

  useEffect(() => {
    let active = true;
    const win = getCurrentWindow();
    win.isFullscreen().then((fs) => { if (active) setIsFullscreen(fs); }).catch(() => {});
    const unlistenPromise = win.onResized(() => {
      win.isFullscreen().then((fs) => { if (active) setIsFullscreen(fs); }).catch(() => {});
    });
    return () => {
      active = false;
      unlistenPromise.then((fn) => fn()).catch(() => {});
    };
  }, []);

  useEffect(() => {
    setFindActiveIdx(0);
  }, [chapterKey]);

  // Keep the spoken paragraph in view.
  useEffect(() => {
    if (!speaking || spokenOrdinal === null) return;
    scrollRef.current
      ?.querySelector<HTMLElement>(`[data-ordinal="${spokenOrdinal}"]`)
      ?.scrollIntoView({ behavior: "smooth", block: "center" });
  }, [speaking, spokenOrdinal]);

  const toggleReadAloud = useCallback(() => {
    if (!readAloud) showToast(t("reader.readAloudUnavailable"), "info");
    else if (readAloud.getSnapshot().open) readAloud.close();
    else readAloud.open();
  }, [showToast]);

  // Recalculate in-chapter match count & scroll active match into view.
  useEffect(() => {
    if (!showFind || !findRegex) {
      setFindMatchCount(0);
      setFindActiveIdx(0);
      return;
    }
    const marks = Array.from(scrollRef.current?.querySelectorAll<HTMLElement>("[data-find-match]") ?? []);
    const uniqueIndices = new Set(marks.map((el) => el.dataset.findMatch));
    const count = uniqueIndices.size;
    setFindMatchCount(count);
    if (count === 0) {
      setFindActiveIdx(0);
      return;
    }
    const clamped = ((findActiveIdx % count) + count) % count;
    if (clamped !== findActiveIdx) {
      setFindActiveIdx(clamped);
      return;
    }
    scrollRef.current
      ?.querySelector<HTMLElement>(`[data-find-match="${clamped}"]`)
      ?.scrollIntoView({ behavior: "smooth", block: "center" });
  }, [showFind, findRegex, findActiveIdx, state.pages]);

  // Reader-specific keyboard shortcuts: Ctrl/Cmd+F find, R read aloud (P , . control it), T typography, C chapters, M chrome, J/K scroll, Esc overlays.
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (lightboxImage) return;
      if ((e.ctrlKey || e.metaKey) && !e.altKey && e.key.toLowerCase() === "f") {
        e.preventDefault();
        e.stopPropagation();
        setShowFind(true);
        setShowSettings(false);
        setShowToc(false);
        requestAnimationFrame(() => {
          findInputRef.current?.focus();
          findInputRef.current?.select();
        });
        return;
      }
      if (e.key === "Escape" && (showFind || showSettings || showToc)) {
        e.preventDefault();
        e.stopPropagation();
        setShowFind(false);
        setShowSettings(false);
        setShowToc(false);
        return;
      }
      const target = e.target as HTMLElement | null;
      const tag = target?.tagName;
      if (tag === "INPUT" || tag === "TEXTAREA" || tag === "SELECT" || target?.isContentEditable) return;
      if (e.ctrlKey || e.metaKey || e.altKey) return;
      const key = e.key.toLowerCase();
      if (key === "t") {
        e.preventDefault();
        setShowSettings((v) => !v);
        setShowToc(false);
      } else if (key === "c") {
        e.preventDefault();
        setShowToc((v) => !v);
        setShowSettings(false);
      } else if (key === "r") {
        e.preventDefault();
        toggleReadAloud();
      } else if (key === "m") {
        e.preventDefault();
        setChromeVisible((v) => !v);
      } else if (key === "j" && scrollRef.current) {
        e.preventDefault();
        scrollRef.current.scrollBy({ top: 180, behavior: "smooth" });
      } else if (key === "k" && scrollRef.current) {
        e.preventDefault();
        scrollRef.current.scrollBy({ top: -180, behavior: "smooth" });
      } else {
        const command = readAloudShortcut(key, ttsOpen);
        if (!command) return;
        e.preventDefault();
        if (command === "toggle") readAloud?.toggle();
        else readAloud?.step(command === "nextParagraph" ? 1 : -1);
      }
    };
    window.addEventListener("keydown", onKey, true);
    return () => window.removeEventListener("keydown", onKey, true);
  }, [showFind, showSettings, showToc, lightboxImage, ttsOpen, toggleReadAloud]);

  const pendingPositionRef = useRef<(() => Promise<void> | void) | null>(null);

  const flushPendingPosition = (): Promise<void> | void => {
    if (saveTimer.current != null) {
      window.clearTimeout(saveTimer.current);
      saveTimer.current = null;
      const run = pendingPositionRef.current;
      pendingPositionRef.current = null;
      const result = run?.();
      if (result) {
        return Promise.resolve(result).finally(() => idleSync.current?.flush());
      }
      idleSync.current?.flush();
      return;
    }
  };

  useEffect(() => {
    registerReaderFlush(flushPendingPosition);
    return () => registerReaderFlush(null);
  }, []);

  // Flush pending position and nudge sync when the reader window loses focus, hides, or closes.
  useEffect(() => {
    const flushAndPause = () => {
      if (!flushPendingPosition()) idleSync.current?.flush();
    };
    const onVisibilityChange = () => {
      if (document.hidden) flushAndPause();
    };
    window.addEventListener("blur", flushAndPause);
    window.addEventListener("pagehide", flushAndPause);
    document.addEventListener("visibilitychange", onVisibilityChange);
    return () => {
      window.removeEventListener("blur", flushAndPause);
      window.removeEventListener("pagehide", flushAndPause);
      document.removeEventListener("visibilitychange", onVisibilityChange);
    };
  }, []);

  // Restore saved viewport and focus reading container once per chapter load.
  useEffect(() => {
    if (!chapterKey || restoredFor.current === chapterKey) return;
    restoredFor.current = chapterKey;
    const container = scrollRef.current;
    if (!container) return;
    const vp = state.restoreViewport;
    restoring.current = true;
    setRevealedImages(new Set());
    if (saveTimer.current != null) window.clearTimeout(saveTimer.current);
    let unlockFrame = 0;
    const frame = requestAnimationFrame(() => {
      const spoken = readAloud?.getSnapshot();
      if (spoken?.phase === "playing" && spoken.chapter?.url === chapter?.url) {
        // Read-aloud opened this chapter and starts it over, whatever position was saved before.
        const { ordinal } = spoken.chapter!.utterances[spoken.index];
        if (spoken.index === 0) container.scrollTop = 0;
        else container.querySelector(`[data-ordinal="${ordinal}"]`)?.scrollIntoView({ block: "center" });
      } else if (vp?.end) {
        container.scrollTop = container.scrollHeight;
      } else if (typeof vp?.fraction === "number" && Number.isFinite(vp.fraction)) {
        container.scrollTop = scrollTopForFraction(vp.fraction, container.scrollHeight, container.clientHeight);
      } else if (vp && (vp.index > 0 || vp.offset > 0)) {
        const el = container.querySelector<HTMLElement>(`[data-ordinal="${vp.index}"]`);
        if (el) container.scrollTop = Math.max(0, el.offsetTop - 88 + vp.offset);
      } else {
        container.scrollTop = 0;
      }
      setChapterPercent(
        Math.round(progressFractionForScroll(container.scrollTop, container.scrollHeight, container.clientHeight) * 100),
      );
      container.focus({ preventScroll: true });
      unlockFrame = requestAnimationFrame(() => {
        restoring.current = false;
      });
    });
    return () => {
      restoredFor.current = null;
      cancelAnimationFrame(frame);
      cancelAnimationFrame(unlockFrame);
      restoring.current = false;
    };
  }, [chapterKey]);

  const handleScroll = () => {
    const el = scrollRef.current;
    if (!el || !chapterKey || !book || !chapter || restoring.current) return;
    const fraction = progressFractionForScroll(el.scrollTop, el.scrollHeight, el.clientHeight);
    const pct = Math.round(fraction * 100);
    setChapterPercent(pct);
    idleSync.current?.touch();

    // Check auto-mark-as-read threshold.
    if (autoMarkedFor.current !== chapterKey && state.pages.length > 0 && !ordered[currentIdx]?.read) {
      let shouldMark = false;
      if (settings.markAsReadStrategy === "PERCENT") {
        shouldMark = pct >= settings.markAsReadThreshold;
      } else if (settings.markAsReadStrategy === "AT_END") {
        shouldMark = el.scrollTop + el.clientHeight >= el.scrollHeight - 1;
      } else if (settings.markAsReadStrategy === "PARAGRAPHS_FROM_END") {
        const blocks = el.querySelectorAll<HTMLElement>("[data-ordinal]");
        const bottom = el.scrollTop + el.clientHeight;
        let lastVisibleIdx = 0;
        blocks.forEach((b, i) => {
          if (b.offsetTop <= bottom) lastVisibleIdx = i;
        });
        shouldMark = blocks.length - 1 - lastVisibleIdx <= settings.markAsReadParagraphsFromEnd;
      }
      if (shouldMark) {
        autoMarkedFor.current = chapterKey;
        rpc("markCurrentChapterRead", {
          sourceId: book.sourceId,
          novelUrl: book.novelUrl,
          chapterUrl: chapter.url,
        }).catch(() => {});
      }
    }

    if (saveTimer.current) window.clearTimeout(saveTimer.current);
    const recording = state.historyRecording;
    const persistPosition = () => {
      const blocks = el.querySelectorAll<HTMLElement>("[data-ordinal]");
      const top = el.scrollTop + 88;
      let visibleOrdinal = 0;
      let offset = 0;
      for (const block of blocks) {
        if (block.offsetTop + block.offsetHeight >= top) {
          visibleOrdinal = Number(block.dataset.ordinal ?? 0);
          offset = Math.max(0, Math.round(top - block.offsetTop));
          break;
        }
      }
      const savedFraction = progressFractionForScroll(el.scrollTop, el.scrollHeight, el.clientHeight);
      return rpc("position", {
        sourceId: book.sourceId,
        novelUrl: book.novelUrl,
        chapterUrl: chapter.url,
        paragraph: visibleOrdinal,
        offset,
        progress: savedFraction,
        userInitiated: true,
      })
        .then(() => idleSync.current?.saved(`${chapter.url}#${visibleOrdinal}:${offset}`, recording))
        .catch(() => {});
    };
    pendingPositionRef.current = persistPosition;
    saveTimer.current = window.setTimeout(() => {
      saveTimer.current = null;
      pendingPositionRef.current = null;
      persistPosition();
    }, 160);
  };

  // Cancel any un-flushed timer once the chapter changes (navigation callers flush before RPC).
  useEffect(() => {
    return () => {
      if (saveTimer.current != null) {
        window.clearTimeout(saveTimer.current);
        saveTimer.current = null;
      }
      pendingPositionRef.current = null;
      // Leaving the chapter sends what was read in it now rather than after the pause.
      idleSync.current?.flush();
    };
  }, [chapterKey]);

  if (!book || !chapter) return null;

  const webPage = sourcePage(chapter.webUrl, state.sources.find((s) => s.sourceId === book.sourceId), chapter.name);
  const webWindow = webPage?.browser;

  const bookPercent =
    ordered.length > 0 && currentIdx >= 0
      ? Math.round(((currentIdx + chapterPercent / 100) / ordered.length) * 100)
      : null;

  const progressLabel = [
    settings.showChapterPercent ? t("reader.chapterProgress", { percent: chapterPercent }) : null,
    settings.showBookPercent && bookPercent != null ? t("reader.bookProgress", { percent: bookPercent }) : null,
  ]
    .filter(Boolean)
    .join(" · ");

  const updateSettings = (patch: Record<string, unknown>) => {
    rpc("setReaderSettings", patch).catch(() => {});
  };

  const setAlignment = (align: ReaderTextAlign) => {
    rpc("setBookTextAlign", {
      sourceId: book.sourceId,
      novelUrl: book.novelUrl,
      textAlign: align,
    }).catch(() => {});
  };

  const toggleGrimoireEgg = () => {
    const next = !settings.grimoireEasterEgg;
    updateSettings({ grimoireEasterEgg: next });
    showToast(next ? t("reader.shimmerOn") : t("reader.shimmerOff"), "info");
  };

  const toggleFullscreen = async () => {
    try {
      const win = getCurrentWindow();
      const fs = await win.isFullscreen();
      await win.setFullscreen(!fs);
      setIsFullscreen(!fs);
    } catch {
      // Ignore if fullscreen isn't supported.
    }
  };

  const navigateChapter = (method: "readPrevious" | "readNext") => {
    flushPendingPosition();
    onChapterSwitchStart();
    void rpc(method).catch(onChapterSwitchFail);
  };

  const openChapter = (url: string) => {
    setShowToc(false);
    if (url === chapter.url) return;
    flushPendingPosition();
    onChapterSwitchStart();
    void rpc("read", { chapterUrl: url }).catch(onChapterSwitchFail);
  };

  const hoverBtnClass =
    palette.controlTone === "light" ? "hover:bg-white/10" : "hover:bg-black/10";

  return (
    <div
      data-reader-theme={effectiveTheme}
      data-reader-tone={palette.controlTone}
      className="relative flex h-full flex-col transition-colors duration-150"
      style={{ backgroundColor: palette.bg, color: palette.fg }}
    >
      {/* Subtle live reading progress hairline */}
      <div className="pointer-events-none absolute left-0 right-0 top-0 z-30 h-[2px]">
        <div
          className="h-full bg-[var(--accent)] transition-[width] duration-150"
          style={{ width: `${chapterPercent}%` }}
        />
      </div>

      {/* Top-edge hover reveal trigger when chrome is hidden */}
      {!chromeVisible && (
        <div
          onMouseEnter={() => setChromeVisible(true)}
          aria-hidden="true"
          className="absolute inset-x-0 top-0 z-20 h-3"
        />
      )}

      {/* Floating reader top bar (overlays smoothly with zero scroll jump) */}
      <header
        data-tauri-drag-region
        className={`absolute inset-x-0 top-0 z-20 flex h-[52px] items-center gap-3 px-4 backdrop-blur-xl transition-all duration-200 ${
          chromeVisible ? "translate-y-0 opacity-100" : "-translate-y-full opacity-0 pointer-events-none"
        }`}
        style={{
          paddingLeft: lights ? MAC_LIGHTS_CLEARANCE : undefined,
          paddingRight: platform === "windows" ? 0 : undefined,
          backgroundColor: palette.barBg,
          borderBottom: `1px solid ${palette.border}`,
        }}
      >
        <button
          type="button"
          title={t("reader.backToBookShortcut")}
          aria-label={t("reader.backToBook")}
          onClick={() => {
            flushPendingPosition();
            void rpc("back").catch(() => {});
          }}
          className={`flex h-8 w-8 items-center justify-center rounded-full transition-colors ${hoverBtnClass}`}
        >
          <ArrowLeft className="h-4 w-4" />
        </button>

        <div data-tauri-drag-region className="min-w-0 flex-1">
          <div data-tauri-drag-region className="truncate text-[13.5px] font-medium">
            {chapter.name}
          </div>
          {progressLabel && (
            <div className="text-[11px] tabular-nums" style={{ color: palette.muted }}>
              {progressLabel}
            </div>
          )}
        </div>

        <div className="flex items-center gap-1">
          <button
            type="button"
            onClick={() => {
              const next = !showFind;
              setShowFind(next);
              if (next) {
                setShowSettings(false);
                setShowToc(false);
                requestAnimationFrame(() => {
                  findInputRef.current?.focus();
                  findInputRef.current?.select();
                });
              }
            }}
            title={t("reader.findShortcut")}
            aria-label={t("reader.find")}
            aria-pressed={showFind}
            className={`flex h-8 w-8 items-center justify-center rounded-full transition-colors ${
              showFind ? "bg-[var(--accent-soft)] text-[var(--accent)]" : hoverBtnClass
            }`}
          >
            <Search className="h-4 w-4" />
          </button>

          {readAloud && (
            <button
              type="button"
              onClick={toggleReadAloud}
              title={t("reader.readAloudShortcut")}
              aria-label={t("reader.readAloud")}
              data-tour="reader-read-aloud"
              aria-pressed={ttsOpen}
              className={`flex h-8 w-8 items-center justify-center rounded-full transition-colors ${
                ttsOpen ? "bg-[var(--accent-soft)] text-[var(--accent)]" : hoverBtnClass
              }`}
            >
              <Headphones className="h-4 w-4" />
            </button>
          )}

          <button
            type="button"
            onClick={() => {
              setShowToc((v) => !v);
              setShowSettings(false);
            }}
            title={t("reader.chaptersShortcut")}
            aria-label={t("reader.chapters")}
            data-tour="reader-chapters"
            className={`flex h-8 w-8 items-center justify-center rounded-full transition-colors ${
              showToc ? "bg-[var(--accent-soft)] text-[var(--accent)]" : hoverBtnClass
            }`}
          >
            <List className="h-4 w-4" />
          </button>

          <Popover open={showSettings} onOpenChange={setShowSettings}>
            <PopoverTrigger asChild>
              <button
                type="button"
                onClick={() => setShowToc(false)}
                title={t("reader.typographyShortcut")}
                aria-label={t("reader.typography")}
                data-tour="reader-settings"
                className={`flex h-8 items-center gap-1.5 rounded-full px-3 text-[12.5px] font-medium transition-colors ${
                  showSettings ? "bg-[var(--accent-soft)] text-[var(--accent)]" : hoverBtnClass
                }`}
              >
                <Type className="h-3.5 w-3.5" />
                {t("reader.fontSample")}
              </button>
            </PopoverTrigger>
            <PopoverContent
              align="end"
              sideOffset={8}
              aria-label={t("reader.typography")}
              // A click on the page closes the panel without also toggling the reader bars.
              onPointerDownOutside={(e) => {
                if (scrollRef.current?.contains(e.target as Node)) e.preventDefault();
              }}
              className="w-[340px] p-0"
            >
              <TypographyPanel
                settings={settings}
                desktopPrefs={desktopPrefs}
                updateDesktopPrefs={updateDesktopPrefs}
                updateSettings={updateSettings}
                textAlign={book.readerTextAlign}
                setAlignment={setAlignment}
                onHideImagesChange={() => setRevealedImages(new Set())}
                preview={
                  <div
                    dir={textDir}
                    className="rounded-control border px-3 py-2.5 transition-colors duration-150"
                    style={{
                      backgroundColor: palette.bg,
                      color: palette.fg,
                      borderColor: palette.border,
                      fontFamily: FONT_FAMILIES[settings.font],
                      fontSize: `${Math.min(settings.fontSize, 20)}px`,
                      lineHeight: settings.lineHeightTimes10 / 10,
                      textAlign: cssAlign,
                    }}
                  >
                    <p className="line-clamp-2">
                      {settings.grimoireEasterEgg
                        ? highlightGrimoireNode(previewSnippet, toggleGrimoireEgg, "prev")
                        : previewSnippet}
                    </p>
                  </div>
                }
              />
            </PopoverContent>
          </Popover>

          <DropdownMenu>
            <DropdownMenuTrigger asChild>
              <button
                type="button"
                title={t("reader.moreActions")}
                aria-label={t("reader.moreActions")}
                data-tour="reader-mark-read"
                className={`flex h-8 w-8 items-center justify-center rounded-full transition-colors data-[state=open]:bg-[var(--accent-soft)] data-[state=open]:text-[var(--accent)] ${hoverBtnClass}`}
              >
                <MoreHorizontal className="h-4 w-4" />
              </button>
            </DropdownMenuTrigger>
            <DropdownMenuContent align="end" className="min-w-[220px]">
              <DropdownMenuItem
                disabled={state.busy}
                onSelect={() => {
                  const nextRead = !ordered[currentIdx]?.read;
                  autoMarkedFor.current = chapterKey;
                  void rpc("markChaptersRead", { chapterUrls: [chapter.url], read: nextRead })
                    .then(() => showToast(nextRead ? t("reader.markedRead") : t("reader.markedUnread"), "success"))
                    .catch(() => {});
                }}
              >
                {ordered[currentIdx]?.read ? <CircleCheck className="text-accent" /> : <CheckCircle2 />}
                {ordered[currentIdx]?.read ? t("reader.markUnread") : t("reader.markRead")}
              </DropdownMenuItem>
              <DropdownMenuItem
                disabled={saved || state.busy || state.offline}
                onSelect={() => {
                  void rpc("download")
                    .then(() => showToast(t("reader.queuedOffline"), "success"))
                    .catch(() => {});
                }}
              >
                {saved ? <HardDriveDownload className="text-accent" /> : <Download />}
                {saved ? t("reader.savedOffline") : t("reader.saveOffline")}
              </DropdownMenuItem>
              {settings.hideInlineImages && imageOrdinals.length > 0 && (
                <DropdownMenuItem
                  onSelect={() => setRevealedImages(allImagesRevealed ? new Set() : new Set(imageOrdinals))}
                >
                  {allImagesRevealed ? <EyeOff /> : <Eye />}
                  {allImagesRevealed ? t("reader.hideImages") : t("reader.revealImages")}
                </DropdownMenuItem>
              )}
              {webPage && (
                <>
                  <DropdownMenuSeparator />
                  {webWindow && (
                    <DropdownMenuItem
                      disabled={state.offline}
                      onSelect={() => void openSourceBrowser(webWindow).catch((err) => showToast(String(err), "error"))}
                    >
                      <Globe />
                      {t("detail.openInBrowserWindow")}
                    </DropdownMenuItem>
                  )}
                  <DropdownMenuItem onSelect={() => void openExternalUrl(webPage.url).catch(() => {})}>
                    <ExternalLink />
                    {t("common.openInBrowser")}
                  </DropdownMenuItem>
                </>
              )}
            </DropdownMenuContent>
          </DropdownMenu>

          <button
            type="button"
            onClick={() => void toggleFullscreen()}
            title={isFullscreen ? t("reader.exitFullscreenShortcut") : t("reader.fullscreenShortcut")}
            aria-label={isFullscreen ? t("reader.exitFullscreen") : t("reader.fullscreen")}
            className={`flex h-8 w-8 items-center justify-center rounded-full transition-colors ${hoverBtnClass}`}
          >
            {isFullscreen ? <Minimize2 className="h-3.5 w-3.5" /> : <Maximize2 className="h-3.5 w-3.5" />}
          </button>
        </div>
        <WindowControls tone={palette.controlTone} />
      </header>

      {/* Virtualized slide-over Table of Contents drawer */}
      {showToc && (
        <TocDrawer
          chapters={ordered}
          currentUrl={chapter.url}
          readCount={book.readCount}
          offline={state.offline}
          onSelect={openChapter}
          onClose={() => setShowToc(false)}
        />
      )}

      {/* In-chapter floating Find bar (Ctrl/Cmd+F) */}
      {showFind && (
        <div
          role="search"
          aria-label={t("reader.find")}
          className="absolute right-5 top-[60px] z-30 flex items-center gap-1.5 rounded-xl border border-[var(--border-strong)] bg-[var(--bg-elevated)] px-2.5 py-1.5 text-[var(--text-primary)] shadow-2xl animate-modal-enter"
        >
          <Search className="h-3.5 w-3.5 shrink-0 text-[var(--text-muted)]" />
          <input
            ref={findInputRef}
            data-reader-find-input="true"
            type="text"
            aria-label={t("reader.find")}
            value={findQuery}
            onChange={(e) => {
              setFindQuery(e.target.value);
              setFindActiveIdx(0);
            }}
            onKeyDown={(e) => {
              if (e.key === "Enter" && findMatchCount > 0) {
                e.preventDefault();
                setFindActiveIdx((idx) => (e.shiftKey ? idx - 1 : idx + 1));
              }
            }}
            placeholder={t("reader.findPlaceholder")}
            className="h-7 w-[180px] bg-transparent text-[12.5px] text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:outline-none"
          />
          {findQuery.trim() && (
            <span className="shrink-0 px-1 text-[11px] tabular-nums text-[var(--text-muted)]">
              {findMatchCount > 0 ? `${findActiveIdx + 1}/${findMatchCount}` : "0/0"}
            </span>
          )}
          <button
            type="button"
            disabled={findMatchCount === 0}
            aria-label={t("reader.previousMatch")}
            title={t("reader.previousMatchShortcut")}
            onClick={() => setFindActiveIdx((idx) => idx - 1)}
            className="flex h-6 w-6 items-center justify-center rounded-md text-[var(--text-secondary)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)] disabled:opacity-30"
          >
            <ChevronUp className="h-3.5 w-3.5" />
          </button>
          <button
            type="button"
            disabled={findMatchCount === 0}
            aria-label={t("reader.nextMatch")}
            title={t("reader.nextMatchShortcut")}
            onClick={() => setFindActiveIdx((idx) => idx + 1)}
            className="flex h-6 w-6 items-center justify-center rounded-md text-[var(--text-secondary)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)] disabled:opacity-30"
          >
            <ChevronDown className="h-3.5 w-3.5" />
          </button>
          <button
            type="button"
            aria-label={t("reader.closeFind")}
            title={t("reader.closeShortcut")}
            onClick={() => setShowFind(false)}
            className="flex h-6 w-6 items-center justify-center rounded-md text-[var(--text-muted)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)]"
          >
            <X className="h-3.5 w-3.5" />
          </button>
        </div>
      )}

      {/* Reading surface */}
      <div
        ref={scrollRef}
        tabIndex={-1}
        onScroll={handleScroll}
        onClick={(e) => {
          if (showSettings || showToc) {
            setShowSettings(false);
            setShowToc(false);
            return;
          }
          // Only toggle distraction-free bars when clicking empty space (not while selecting prose).
          const selection = window.getSelection()?.toString();
          if (selection && selection.length > 0) return;
          if ((e.target as HTMLElement).closest("a, button, img, .grimoire-word")) return;
          setChromeVisible((v) => !v);
        }}
        className="flex-1 overflow-y-auto px-6 pb-12 pt-[88px] outline-none"
      >
        <article
            dir={textDir}
            className="reader-prose mx-auto transition-[max-width] duration-200"
            style={{
              maxWidth: `${maxWidthPx}px`,
              fontFamily: FONT_FAMILIES[settings.font],
              fontSize: `${settings.fontSize}px`,
              lineHeight: settings.lineHeightTimes10 / 10,
              textAlign: cssAlign,
            }}
          >
            {/* Anchor/checkpoint recovery notice matching Android ReaderPositionNotice */}
            {state.positionNotice && (
              <div
                role="status"
                className="mb-6 flex items-center gap-2.5 rounded-xl border px-3.5 py-2.5 text-[12.5px] leading-snug"
                style={{
                  borderColor: palette.border,
                  color: palette.muted,
                }}
              >
                <Info className="h-4 w-4 shrink-0 text-[var(--accent)]" />
                <span>{state.positionNotice}</span>
              </div>
            )}

            <h1 className="mb-8 text-[1.65em] font-semibold leading-tight tracking-[-0.02em]">
              {chapter.name}
            </h1>

            <div className="flex flex-col" style={{ gap: `${settings.paragraphSpacing}px` }}>
              {(() => {
                const findCounter = { current: 0 };
                return state.pages.map((page) => {
                  if (page.kind === "separator") {
                    return (
                      <hr
                        key={page.ordinal}
                        data-ordinal={page.ordinal}
                        className="my-4 border-0 border-t"
                        style={{ borderColor: palette.border }}
                      />
                    );
                  }
                  if (page.kind === "image") {
                    const src = coverUrl(coverBaseUrl, page.url);
                    const hidden = settings.hideInlineImages && !revealedImages.has(page.ordinal);
                    return (
                      <div key={page.ordinal} data-ordinal={page.ordinal} className="my-2 flex justify-center">
                        {hidden ? (
                          <button
                            type="button"
                            className="inline-flex items-center gap-2 rounded-xl border px-4 py-2.5 text-[13px] font-medium transition-opacity hover:opacity-85"
                            style={{ borderColor: palette.border, color: palette.muted }}
                            onClick={(event) => {
                              event.stopPropagation();
                              setRevealedImages((current) => new Set(current).add(page.ordinal));
                            }}
                          >
                            <Eye className="h-4 w-4" />
                            {t("reader.revealIllustration")}
                          </button>
                        ) : (
                          src && (
                            <button
                              type="button"
                              aria-label={t("reader.viewIllustration")}
                              onClick={(e) => {
                                e.stopPropagation();
                                setLightboxImage({ src, url: page.url, alt: chapter.name });
                              }}
                              className="group rounded-lg focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-[var(--accent)]"
                            >
                              <img
                                src={src}
                                alt=""
                                loading="lazy"
                                className="max-h-[70vh] cursor-zoom-in rounded-lg object-contain transition-transform duration-150 group-hover:scale-[1.01]"
                              />
                            </button>
                          )
                        )}
                      </div>
                    );
                  }
                  let content: React.ReactNode = page.html ? renderSafeHtml(page.html) : page.text;
                  if (settings.grimoireEasterEgg) {
                    content = highlightGrimoireNode(content, toggleGrimoireEgg, `p-${page.ordinal}`);
                  }
                  if (showFind && findRegex) {
                    content = highlightSearchNode(content, findRegex, findActiveIdx, findCounter, `f-${page.ordinal}`);
                  }
                  const isTtsActive = spokenOrdinal === page.ordinal;
                  return (
                    <p
                      key={page.ordinal}
                      data-ordinal={page.ordinal}
                      className={`whitespace-pre-line transition-colors duration-150 ${
                        isTtsActive
                          ? "-mx-3 rounded-lg border-l-2 border-[var(--accent)] bg-[var(--accent-soft)]/55 px-3 py-1"
                          : ""
                      }`}
                    >
                      {content}
                    </p>
                  );
                });
              })()}
            </div>

            {/* Chapter footer nav */}
            <div
              className="mt-14 flex items-center justify-between gap-4 border-t pt-6 pb-8"
              style={{ borderColor: palette.border }}
            >
              <button
                type="button"
                disabled={!prevChapter || state.busy}
                onClick={() => navigateChapter("readPrevious")}
                className="inline-flex h-10 items-center gap-2 rounded-full border px-4 text-[13px] font-medium transition-opacity hover:opacity-80 disabled:opacity-30"
                style={{ borderColor: palette.border }}
              >
                <ChevronLeft className="h-4 w-4" />
                {t("common.previous")}
              </button>
              {!nextChapter && (
                <span className="text-[12.5px]" style={{ color: palette.muted }}>
                  {t("reader.endOfChapters")}
                </span>
              )}
              <button
                type="button"
                disabled={!nextChapter || state.busy}
                data-tour="reader-next"
                onClick={() => navigateChapter("readNext")}
                className="inline-flex h-10 items-center gap-2 rounded-full bg-[var(--accent)] px-5 text-[13px] font-medium text-[var(--accent-fg)] transition-opacity hover:opacity-90 disabled:opacity-30"
              >
                {t("reader.nextChapter")}
                <ChevronRight className="h-4 w-4" />
              </button>
            </div>
        </article>
      </div>

      {lightboxImage && (
        <ImageLightbox
          src={lightboxImage.src}
          alt={lightboxImage.alt}
          onClose={() => setLightboxImage(null)}
          onSave={async () => {
            // The app shows why a save failed.
            if (await saveImage(lightboxImage).catch(() => false)) showToast(t("reader.imageSaved"), "success");
          }}
        />
      )}
    </div>
  );
}

function TocDrawer({
  chapters,
  currentUrl,
  readCount,
  offline,
  onSelect,
  onClose,
}: {
  chapters: Chapter[];
  currentUrl: string;
  readCount: number;
  offline: boolean;
  onSelect: (chapterUrl: string) => void;
  onClose: () => void;
}) {
  const { t } = useI18n();
  const [filter, setFilter] = useState("");
  const drawerRef = useRef<HTMLElement>(null);
  const scrollParentRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    const opener = document.activeElement as HTMLElement | null;
    drawerRef.current?.focus();
    return () => {
      if (opener?.isConnected) opener.focus();
    };
  }, []);

  const visibleChapters = useMemo(() => {
    const q = filter.trim().toLowerCase();
    return q ? chapters.filter((c) => c.name.toLowerCase().includes(q)) : chapters;
  }, [chapters, filter]);

  const virtualizer = useVirtualizer({
    count: visibleChapters.length,
    getScrollElement: () => scrollParentRef.current,
    estimateSize: () => 42,
    overscan: 14,
    getItemKey: (index) => visibleChapters[index]?.url ?? index,
  });

  // Auto-scroll directly to the currently open chapter when opening TOC or clearing the filter.
  useEffect(() => {
    if (filter.trim()) return;
    const idx = visibleChapters.findIndex((c) => c.url === currentUrl);
    if (idx >= 0) {
      requestAnimationFrame(() => {
        virtualizer.scrollToIndex(idx, { align: "center" });
      });
    }
  }, [currentUrl, filter]);

  return (
    <aside
      ref={drawerRef}
      role="dialog"
      aria-label={t("reader.chapters")}
      tabIndex={-1}
      className="absolute bottom-0 right-0 top-[52px] z-30 flex w-[348px] max-w-full flex-col border-l border-[var(--border-strong)] bg-[var(--bg-elevated)] text-[var(--text-primary)] shadow-2xl outline-none animate-modal-enter"
    >
      <div className="flex items-center justify-between border-b border-[var(--border-hairline)] px-4 py-3">
        <div>
          <div className="text-[13.5px] font-semibold">{t("reader.chapters")}</div>
          <div className="text-[11px] tabular-nums text-[var(--text-muted)]">
            {t("reader.tocSummary", {
              chapters: t("common.chapterCount", { count: chapters.length }),
              read: t("reader.tocRead", { count: readCount }),
            })}
          </div>
        </div>
        <button
          type="button"
          aria-label={t("reader.closeChapters")}
          onClick={onClose}
          className="flex h-7 w-7 items-center justify-center rounded-full text-[var(--text-muted)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)]"
        >
          <X className="h-4 w-4" />
        </button>
      </div>

      {chapters.length > 20 && (
        <div className="border-b border-[var(--border-hairline)] px-3 py-2">
          <input
            type="search"
            value={filter}
            onChange={(e) => setFilter(e.target.value)}
            placeholder={t("reader.filterChapters")}
            className="h-8 w-full rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-2.5 text-[12.5px] text-[var(--text-primary)] placeholder:text-[var(--text-muted)] focus:border-[var(--accent)] focus:outline-none"
          />
        </div>
      )}

      <div ref={scrollParentRef} className="flex-1 overflow-y-auto">
        <div className="relative" style={{ height: virtualizer.getTotalSize() }}>
          {virtualizer.getVirtualItems().map((item) => {
            const ch = visibleChapters[item.index];
            const active = ch.url === currentUrl;
            const readable = !ch.locked && (!offline || Boolean(ch.downloaded));
            return (
              <button
                key={item.key}
                type="button"
                disabled={!readable}
                onClick={() => onSelect(ch.url)}
                style={{
                  position: "absolute",
                  top: 0,
                  left: 0,
                  width: "100%",
                  height: `${item.size}px`,
                  transform: `translateY(${item.start}px)`,
                }}
                className={`flex items-center gap-2.5 border-b border-[var(--border-hairline)] px-4 text-left text-[13px] transition-colors ${
                  active
                    ? "bg-[var(--accent-soft)] font-medium text-[var(--accent)]"
                    : readable
                      ? "hover:bg-[var(--row-hover)]"
                      : "cursor-not-allowed opacity-40"
                }`}
              >
                <span
                  className={`flex-1 truncate ${
                    ch.locked
                      ? "text-[var(--premium-gold)]"
                      : ch.read && !active
                        ? "text-[var(--text-muted)]"
                        : ""
                  }`}
                >
                  {ch.name}
                </span>
                {ch.locked ? (
                  <Lock className="h-3.5 w-3.5 shrink-0 text-[var(--premium-gold)]" />
                ) : ch.downloaded ? (
                  <Check className="h-3.5 w-3.5 shrink-0 text-[var(--accent)]" />
                ) : null}
              </button>
            );
          })}
        </div>
      </div>
    </aside>
  );
}

type TypographyTab = "text" | "layout" | "behavior";
/** The last tab used, so T reopens where the reader left off. */
let lastTypographyTab: TypographyTab = "text";

const SECTION_LABEL = "text-caption font-semibold uppercase tracking-wider text-faint";
const CHOICE =
  "flex h-8 items-center justify-center rounded-control border text-meta font-medium transition-colors";
const CHOICE_ON = "border-accent bg-accent-soft text-accent";
const CHOICE_OFF = "border-border bg-surface text-muted-foreground hover:text-foreground";

/** Typography and reader behaviour, split into tabs so the panel stays short and the page stays visible. */
function TypographyPanel({
  settings,
  desktopPrefs,
  updateDesktopPrefs,
  updateSettings,
  textAlign,
  setAlignment,
  onHideImagesChange,
  preview,
}: {
  settings: DesktopReaderSettings;
  desktopPrefs: DesktopPrefs;
  updateDesktopPrefs: (patch: Partial<DesktopPrefs>) => void;
  updateSettings: (patch: Record<string, unknown>) => void;
  textAlign: ReaderTextAlign;
  setAlignment: (align: ReaderTextAlign) => void;
  onHideImagesChange: () => void;
  preview: React.ReactNode;
}) {
  const { t } = useI18n();
  const [tab, setTab] = useState<TypographyTab>(lastTypographyTab);
  return (
    <Tabs
      value={tab}
      onValueChange={(value) => {
        lastTypographyTab = value as TypographyTab;
        setTab(value as TypographyTab);
      }}
      className="gap-0"
    >
      <div className="flex flex-col gap-3 border-b border-border p-3">
        {preview}
        <TabsList className="grid w-full grid-cols-3">
          <TabsTrigger value="text">{t("reader.tabText")}</TabsTrigger>
          <TabsTrigger value="layout">{t("reader.tabLayout")}</TabsTrigger>
          <TabsTrigger value="behavior">{t("reader.tabBehavior")}</TabsTrigger>
        </TabsList>
      </div>

      <TabsContent value="text" className="flex flex-col gap-4 p-4">
        <div>
          <div className={SECTION_LABEL}>{t("onboarding.theme")}</div>
          <div className="mt-2 grid grid-cols-5 gap-1.5">
            <button
              type="button"
              aria-pressed={settings.colorTheme === null}
              onClick={() => updateSettings({ colorTheme: "" })}
              className={cn(
                "flex h-9 items-center justify-center rounded-control border border-border-strong bg-surface text-caption font-medium text-foreground transition-transform active:scale-95",
                settings.colorTheme === null && "ring-2 ring-accent",
              )}
            >
              {t("settings.auto")}
            </button>
            {(["LIGHT", "SEPIA", "DARK", "BLACK"] as ReaderColorTheme[]).map((theme) => {
              const th = READER_THEMES[theme];
              const active = settings.colorTheme === theme;
              return (
                <button
                  key={theme}
                  type="button"
                  aria-pressed={active}
                  onClick={() => updateSettings({ colorTheme: theme })}
                  className={cn(
                    "flex h-9 items-center justify-center rounded-control border text-caption font-medium transition-transform active:scale-95",
                    active && "ring-2 ring-accent",
                  )}
                  style={{ backgroundColor: th.bg, color: th.fg, borderColor: th.border }}
                >
                  {t(READER_THEME_LABELS[theme])}
                </button>
              );
            })}
          </div>
        </div>

        <div>
          <div className={SECTION_LABEL}>{t("settings.typeface")}</div>
          <div className="mt-2 grid grid-cols-3 gap-1.5">
            {(
              [
                ["DEFAULT", "settings.fontSans"],
                ["SERIF", "settings.fontSerif"],
                ["MONOSPACE", "settings.fontMono"],
              ] as [ReaderFont, MessageKey][]
            ).map(([f, label]) => (
              <button
                key={f}
                type="button"
                aria-pressed={settings.font === f}
                onClick={() => updateSettings({ font: f })}
                style={{ fontFamily: FONT_FAMILIES[f] }}
                className={cn(CHOICE, settings.font === f ? CHOICE_ON : CHOICE_OFF)}
              >
                {t(label)}
              </button>
            ))}
          </div>
        </div>

        <LiveSlider
          label={t("settings.fontSize")}
          format={(v) => `${v}px`}
          min={12}
          max={32}
          step={1}
          value={settings.fontSize}
          onChange={(fontSize) => updateSettings({ fontSize })}
        />
        <LiveSlider
          label={t("settings.lineHeight")}
          format={(v) => (v / 10).toFixed(1)}
          min={10}
          max={30}
          step={1}
          value={settings.lineHeightTimes10}
          onChange={(lineHeightTimes10) => updateSettings({ lineHeightTimes10 })}
        />
        <LiveSlider
          label={t("settings.paragraphSpacing")}
          format={(v) => `${v}px`}
          min={0}
          max={32}
          step={2}
          value={settings.paragraphSpacing}
          onChange={(paragraphSpacing) => updateSettings({ paragraphSpacing })}
        />
      </TabsContent>

      <TabsContent value="layout" className="flex flex-col gap-4 p-4">
        <div>
          <div className={SECTION_LABEL}>{t("settings.readingWidth")}</div>
          <ToggleGroup
            type="single"
            aria-label={t("settings.readingWidth")}
            value={desktopPrefs.readerWidth}
            onValueChange={(value) => value && updateDesktopPrefs({ readerWidth: value as ReaderWidthPreset })}
            className="mt-2 grid w-full grid-cols-4"
          >
            {(Object.keys(READER_WIDTH_PX) as ReaderWidthPreset[]).map((preset) => (
              <ToggleGroupItem key={preset} value={preset}>
                {t(READER_WIDTH_PX[preset].label)}
              </ToggleGroupItem>
            ))}
          </ToggleGroup>
        </div>

        <div>
          <div className={SECTION_LABEL}>{t("reader.alignmentNovel")}</div>
          <ToggleGroup
            type="single"
            aria-label={t("reader.alignmentNovel")}
            value={textAlign}
            onValueChange={(value) => value && setAlignment(value as ReaderTextAlign)}
            className="mt-2 grid w-full grid-cols-5"
          >
            {(
              [
                ["AUTO", t("settings.auto"), null],
                ["LEFT", t("settings.alignLeft"), AlignLeft],
                ["CENTER", t("settings.alignCenter"), AlignCenter],
                ["RIGHT", t("settings.alignRight"), AlignRight],
                ["JUSTIFY", t("settings.alignJustify"), AlignJustify],
              ] as const
            ).map(([a, label, Icon]) => (
              <ToggleGroupItem key={a} value={a} aria-label={label}>
                {Icon ? <Icon /> : label}
              </ToggleGroupItem>
            ))}
          </ToggleGroup>
        </div>
      </TabsContent>

      <TabsContent value="behavior" className="flex flex-col gap-4 p-4">
        <div>
          <div className={SECTION_LABEL}>{t("settings.autoMark")}</div>
          <ToggleGroup
            type="single"
            aria-label={t("settings.autoMarkStrategy")}
            value={settings.markAsReadStrategy}
            onValueChange={(value) => value && updateSettings({ markAsReadStrategy: value as MarkAsReadStrategy })}
            className="mt-2 grid w-full grid-cols-3"
          >
            <ToggleGroupItem value="PERCENT">{`${settings.markAsReadThreshold}%`}</ToggleGroupItem>
            <ToggleGroupItem value="PARAGRAPHS_FROM_END">{t("settings.markNearEnd")}</ToggleGroupItem>
            <ToggleGroupItem value="AT_END">{t("settings.markAtEnd")}</ToggleGroupItem>
          </ToggleGroup>
        </div>

        {settings.markAsReadStrategy === "PERCENT" && (
          <LiveSlider
            label={t("settings.readThreshold")}
            format={(v) => `${v}%`}
            min={50}
            max={100}
            step={5}
            value={settings.markAsReadThreshold}
            onChange={(markAsReadThreshold) => updateSettings({ markAsReadThreshold })}
          />
        )}
        {settings.markAsReadStrategy === "PARAGRAPHS_FROM_END" && (
          <LiveSlider
            label={t("settings.paragraphsFromEnd")}
            format={String}
            min={0}
            max={20}
            step={1}
            value={settings.markAsReadParagraphsFromEnd}
            onChange={(markAsReadParagraphsFromEnd) => updateSettings({ markAsReadParagraphsFromEnd })}
          />
        )}

        <div className="flex flex-col gap-2.5 border-t border-border pt-3">
          <SwitchRow
            label={t("reader.showChapterPercent")}
            checked={settings.showChapterPercent}
            onChange={(showChapterPercent) => updateSettings({ showChapterPercent })}
          />
          <SwitchRow
            label={t("reader.showBookPercent")}
            checked={settings.showBookPercent}
            onChange={(showBookPercent) => updateSettings({ showBookPercent })}
          />
          <SwitchRow
            label={t("reader.hideImagesPrivacy")}
            checked={settings.hideInlineImages}
            onChange={(hideInlineImages) => {
              onHideImagesChange();
              updateSettings({ hideInlineImages });
            }}
          />
          <SwitchRow
            label={
              <span className="inline-flex items-center gap-1.5">
                <Sparkles className="size-3.5 text-accent" />
                {t("settings.shimmer")}
              </span>
            }
            ariaLabel={t("settings.shimmer")}
            checked={settings.grimoireEasterEgg}
            onChange={(grimoireEasterEgg) => updateSettings({ grimoireEasterEgg })}
          />
        </div>
      </TabsContent>
    </Tabs>
  );
}

function SwitchRow({
  label,
  ariaLabel,
  checked,
  onChange,
}: {
  label: React.ReactNode;
  ariaLabel?: string;
  checked: boolean;
  onChange: (checked: boolean) => void;
}) {
  return (
    <div className="flex items-center justify-between gap-3 text-meta text-muted-foreground">
      <span>{label}</span>
      <ToggleSwitch label={ariaLabel ?? String(label)} checked={checked} onChange={onChange} />
    </div>
  );
}

/** A labelled slider that moves smoothly while the saved value catches up with each step. */
function LiveSlider({
  label,
  format,
  min,
  max,
  step,
  value,
  onChange,
}: {
  label: string;
  format: (value: number) => string;
  min: number;
  max: number;
  step: number;
  value: number;
  onChange: (value: number) => void;
}) {
  const [draft, setDraft] = useState<number | null>(null);
  const shown = draft ?? value;
  return (
    <div className="flex flex-col gap-2">
      <div className="flex items-center justify-between text-meta">
        <span className="text-muted-foreground">{label}</span>
        <span className="font-medium tabular-nums text-foreground">{format(shown)}</span>
      </div>
      <Slider
        aria-label={label}
        min={min}
        max={max}
        step={step}
        value={[shown]}
        onValueChange={([next]) => {
          setDraft(next);
          if (next !== shown) onChange(next);
        }}
        onValueCommit={() => setDraft(null)}
      />
    </div>
  );
}
