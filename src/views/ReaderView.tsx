import React, { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useVirtualizer } from "@tanstack/react-virtual";
import { getCurrentWindow } from "@tauri-apps/api/window";
import {
  ArrowLeft,
  ChevronDown,
  ChevronUp,
  Check,
  Eye,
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
  Maximize2,
  Minimize2,
  MoreHorizontal,
  SearchX,
} from "lucide-react";
import type {
  Chapter,
  MarkAsReadStrategy,
  ReaderColorTheme,
  ReaderFont,
  ReaderState,
  ReaderTextAlign,
  DesktopReaderSettings,
  TopOfPage,
} from "../api/types";
import { coverUrl, openExternalUrl, rpc } from "../api/client";
import { openSourceBrowser } from "../api/sourceBrowser";
import { platform } from "../utils/platform";
import { windowDragProps } from "../utils/windowDrag";
import { WindowControls } from "../components/WindowControls";
import { ImageLightbox } from "../components/ImageLightbox";
import { useToast } from "../components/Toast";
import { renderSafeHtml } from "../utils/safeHtml";
import { isImportedBook } from "../utils/chapterListing";
import { CHAPTER_ROW_HEIGHT, chapterNumbers, chapterTitle, matchesChapter } from "../utils/chapterRows";
import { formatChapterNumber, formatCount, formatProgress } from "../utils/format";
import { sourcePage } from "../utils/sourcePage";
import { saveImage } from "../utils/saveImage";
import { registerReaderFlush } from "../utils/readerFlush";
import { createReadingIdleSync, type ReadingIdleSync } from "../utils/readingIdleSync";
import {
  contentFitsViewport,
  effectivePlace,
  measureTopOfPage,
  ONE_SCREEN_READ_MS,
  openingMarksRead,
  READER_TOP_EDGE_PX,
  scrollMarksRead,
  scrollTopForFraction,
  scrollTopForTopOfPage,
  shownPercent,
  TextPlaces,
  type ReadingView,
} from "../utils/readerProgress";
import { READER_WIDTH_PX, useDesktopPrefs, type DesktopPrefs, type ReaderWidthPreset } from "../utils/desktopPrefs";
import { EmptyState } from "../components/EmptyState";
import { SearchPill } from "../components/SearchPill";
import { scrollY } from "../components/page";
import { SwitchRow } from "../components/SettingRow";
import { Button } from "@/components/ui/button";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from "@/components/ui/dropdown-menu";
import { IconButton } from "@/components/ui/icon-button";
import { Popover, PopoverContent, PopoverTrigger } from "@/components/ui/popover";
import { Slider } from "@/components/ui/slider";
import { Tabs, TabsContent, TabsList, TabsTrigger } from "@/components/ui/tabs";
import { ToggleGroup, ToggleGroupItem } from "@/components/ui/toggle-group";
import { cn } from "@/lib/utils";
import { readAloud, setReadAloudStartPlace, useReadAloud } from "../utils/readAloudRuntime";
import { readAloudShortcut } from "../utils/readAloudVoices";
import { t as translate, useI18n, type MessageKey } from "../i18n";

/** How long the page stands still before a chapter that never scrolled is measured. */
const LAYOUT_SETTLE_MS = 200;

const RTL_LANGS = new Set(["ar", "he", "fa", "ur"]);
const GRIMOIRE_RE = /\b(grimoires?)\b/gi;

function escapeRegex(value: string): string {
  return value.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}

function readingView(el: HTMLElement): ReadingView {
  return {
    scrollTop: el.scrollTop,
    scrollHeight: el.scrollHeight,
    clientHeight: el.clientHeight,
    paragraphs: Array.from(el.querySelectorAll<HTMLElement>("[data-ordinal]"), (block) => ({
      top: block.offsetTop,
      bottom: block.offsetTop + block.offsetHeight,
    })),
  };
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
              ? "rounded-xs bg-accent px-0.5 text-accent-foreground ring-2 ring-accent/50"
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
    muted: "#7d654e",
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
    muted: "#7a7a7a",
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

/** Buttons on the page follow the reading theme, not the app theme. */
const barButton = "text-inherit hover:bg-current/10 hover:text-inherit data-[state=open]:bg-current/10";
const barButtonOn = "bg-current/15 hover:bg-current/15";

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

export function SavedCopyReader(props: { state: ReaderState }) {
  const { t } = useI18n();
  return <section className="h-full overflow-auto p-6">
    <header className="flex items-center gap-4">
      <button onClick={() => void rpc("back")}>{t("common.back")}</button>
      <span>{t("review.readOnly")}</span>
    </header>
    <article className="mx-auto max-w-prose space-y-4 py-6 text-lg leading-relaxed">
      <h1>{props.state.chapter?.name}</h1>
      {props.state.pages.map((page) => page.kind === "text"
        ? <p key={page.ordinal} className="whitespace-pre-wrap">{page.text}</p>
        : page.kind === "image" && page.url.startsWith("data:image/")
          ? <img key={page.ordinal} alt="" src={page.url} /> : <hr key={page.ordinal} />)}
    </article>
  </section>;
}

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
  const privateChapter = useRef<string | null>(null);
  const userMovedRef = useRef(false);
  const measuredChapterKeyRef = useRef<string | null>(null);
  const measuredRecordingRef = useRef(false);
  const manualMarkRef = useRef(false);
  const currentPlaceRef = useRef(0);
  const lastMeasuredTopRef = useRef<TopOfPage | null>(null);
  const lastFinalSentRef = useRef<string | null>(null);
  const lastStableTopRef = useRef<TopOfPage | null>(null);
  const oneScreenTimerRef = useRef<number | null>(null);
  const oneScreenReadyRef = useRef(false);
  const oneScreenChapterKeyRef = useRef<string | null>(null);
  const oneScreenRecordingRef = useRef(false);
  const oneScreenSavedRef = useRef(false);
  const suppressVoiceScrollUntilRef = useRef(0);
  const saveTimer = useRef<number | null>(null);
  const idleSync = useRef<ReadingIdleSync | null>(null);
  idleSync.current ??= createReadingIdleSync({ send: () => void rpc("readingPaused").catch(() => {}) });
  const restoring = useRef(false);
  const restoreTargetRef = useRef<ReaderState["restoreViewport"]>(null);
  restoreTargetRef.current = state.restoreViewport;

  const [showSettings, setShowSettings] = useState(false);
  const [showToc, setShowToc] = useState(false);
  const [showFind, setShowFind] = useState(false);
  const [findQuery, setFindQuery] = useState("");
  const [findActiveIdx, setFindActiveIdx] = useState(0);
  const [findMatchCount, setFindMatchCount] = useState(0);

  const speech = useReadAloud();
  const ttsOpen = Boolean(speech?.open);

  const [chromeVisible, setChromeVisible] = useState(true);
  const [titleScrolledOut, setTitleScrolledOut] = useState(false);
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
  const textPlaces = useMemo(() => new TextPlaces(state.pages), [state.pages]);
  const restoreSeq = state.restoreViewport?.seq ?? 0;
  const restoreKey = chapterKey ? `${chapterKey}#${restoreSeq}` : null;

  const imageOrdinals = useMemo(
    () => state.pages.filter((p) => p.kind === "image").map((p) => p.ordinal),
    [state.pages],
  );
  const speaking = speech?.phase === "playing";
  const spokenUtterance =
    ttsOpen && speech?.chapter?.url === chapter?.url ? (speech?.chapter?.utterances[speech.index] ?? null) : null;
  const spokenOrdinal = spokenUtterance?.ordinal ?? null;
  const findRegex = useMemo(() => {
    const q = findQuery.trim();
    return q ? new RegExp(`(${escapeRegex(q)})`, "gi") : null;
  }, [findQuery]);
  const allImagesRevealed =
    imageOrdinals.length > 0 && imageOrdinals.every((ord) => revealedImages.has(ord));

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

  // Keep the spoken paragraph in view without triggering user-scroll writes, and show spoken place %.
  useEffect(() => {
    if (!speaking || !spokenUtterance) return;
    // Read-aloud now owns saving the reading place: clear stale manual-scroll flush refs so a
    // subsequent blur/Back flush cannot overwrite the spoken place, while marking moved=true so
    // resize/image-load/typography effects never re-pin back to the stale opening restoreTarget.
    if (saveTimer.current != null) {
      window.clearTimeout(saveTimer.current);
      saveTimer.current = null;
    }
    pendingPositionRef.current = null;
    userMovedRef.current = true;
    measuredChapterKeyRef.current = null;
    lastMeasuredTopRef.current = null;
    const spokenTop: TopOfPage = {
      kind: "text",
      ordinal: spokenUtterance.ordinal,
      letter: spokenUtterance.letter ?? 0,
    };
    const place = textPlaces.placeAt(spokenTop);
    currentPlaceRef.current = place;
    lastStableTopRef.current = spokenTop;
    setChapterPercent(shownPercent(place));
    suppressVoiceScrollUntilRef.current = Date.now() + 800;
    scrollRef.current
      ?.querySelector<HTMLElement>(`[data-ordinal="${spokenUtterance.ordinal}"]`)
      ?.scrollIntoView({ behavior: "smooth", block: "center" });
  }, [speaking, spokenUtterance, textPlaces]);

  // Supply the current page place so Read-aloud starts at the sentence holding letter k.
  useEffect(() => {
    if (!chapterKey) {
      setReadAloudStartPlace(null);
      return;
    }
    setReadAloudStartPlace({
      key: chapterKey,
      pages: state.pages,
      place: () => currentPlaceRef.current,
    });
    return () => setReadAloudStartPlace(null);
  }, [chapterKey, state.pages]);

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
        userMovedRef.current = true;
        suppressVoiceScrollUntilRef.current = 0;
        scrollRef.current.scrollBy({ top: 180, behavior: "smooth" });
      } else if (key === "k" && scrollRef.current) {
        e.preventDefault();
        userMovedRef.current = true;
        suppressVoiceScrollUntilRef.current = 0;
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

  type FlushTarget = {
    chapterSession?: string;
    book: NonNullable<ReaderState["book"]>;
    chapter: NonNullable<ReaderState["chapter"]>;
    historyRecording: boolean;
    pages: ReaderState["pages"];
    chapterKey: string;
  };

  const pendingPositionRef = useRef<((final: boolean) => Promise<void> | void) | null>(null);
  const latestStateRef = useRef({ book, chapter, chapterKey, chapterSession: state.chapterSession, historyRecording: state.historyRecording, pages: state.pages, textPlaces });
  latestStateRef.current = { book, chapter, chapterKey, chapterSession: state.chapterSession, historyRecording: state.historyRecording, pages: state.pages, textPlaces };

  const sendPositionNow = (
    top: TopOfPage,
    place: number,
    recording: boolean,
    userInitiated: boolean,
    final: boolean,
    target?: Pick<FlushTarget, "book" | "chapter" | "pages" | "chapterSession">,
  ): Promise<void> | void => {
    if (!recording) return;
    const curBook = target?.book ?? latestStateRef.current.book;
    const curChapter = target?.chapter ?? latestStateRef.current.chapter;
    const pages = target?.pages ?? latestStateRef.current.pages;
    if (!curBook || !curChapter) return;
    const lastOrdinal = pages.at(-1)?.ordinal ?? 0;
    const paragraph =
      top.kind === "text" || top.kind === "image"
        ? top.ordinal
        : top.kind === "end"
          ? lastOrdinal
          : 0;
    const tag = JSON.stringify([curChapter.url, top]);
    if (final) lastFinalSentRef.current = tag;
    return rpc("position", {
      chapterSession: (target ?? latestStateRef.current).chapterSession,
      sourceId: curBook.sourceId,
      novelUrl: curBook.novelUrl,
      chapterUrl: curChapter.url,
      paragraph,
      offset: 0,
      progress: place,
      top,
      recording,
      userInitiated,
      final,
    })
      .then(() => idleSync.current?.saved(tag, recording))
      .catch(() => {});
  };

  const flushPendingPosition = (leaving?: FlushTarget): Promise<void> | void => {
    if (saveTimer.current != null) {
      window.clearTimeout(saveTimer.current);
      saveTimer.current = null;
      const run = pendingPositionRef.current;
      pendingPositionRef.current = null;
      const result = run?.(true);
      if (result) {
        return Promise.resolve(result).finally(() => idleSync.current?.flush());
      }
      idleSync.current?.flush();
      return;
    }
    const targetBook = leaving?.book ?? latestStateRef.current.book;
    const targetChapter = leaving?.chapter ?? latestStateRef.current.chapter;
    const targetKey = leaving?.chapterKey ?? latestStateRef.current.chapterKey;
    const targetPages = leaving?.pages ?? latestStateRef.current.pages;
    const historyRecording = leaving?.historyRecording ?? latestStateRef.current.historyRecording;
    if (!targetBook || !targetChapter || !targetKey) return;
    const target = { book: targetBook, chapter: targetChapter, pages: targetPages, chapterSession: (leaving ?? latestStateRef.current).chapterSession };
    if (userMovedRef.current && measuredChapterKeyRef.current === targetKey && lastMeasuredTopRef.current) {
      const top = lastMeasuredTopRef.current;
      const tag = JSON.stringify([targetChapter.url, top]);
      if (lastFinalSentRef.current !== tag) {
        const recording = historyRecording && measuredRecordingRef.current;
        const result = sendPositionNow(top, currentPlaceRef.current, recording, true, true, target);
        if (result) return Promise.resolve(result).finally(() => idleSync.current?.flush());
      }
    } else if (
      oneScreenReadyRef.current &&
      oneScreenChapterKeyRef.current === targetKey &&
      !oneScreenSavedRef.current &&
      !userMovedRef.current &&
      !manualMarkRef.current
    ) {
      oneScreenSavedRef.current = true;
      const recording = historyRecording && oneScreenRecordingRef.current;
      const result = sendPositionNow({ kind: "end" }, 1, recording, false, true, target);
      if (result) return Promise.resolve(result).finally(() => idleSync.current?.flush());
    }
  };
  const flushPendingRef = useRef(flushPendingPosition);
  flushPendingRef.current = flushPendingPosition;

  useEffect(() => {
    registerReaderFlush(() => flushPendingRef.current());
    return () => registerReaderFlush(null);
  }, []);

  // Never replay a private measurement on blur, navigation or a later toggle.
  useEffect(() => {
    if (privateChapter.current !== chapterKey) privateChapter.current = null;
    if (state.historyRecording) return;
    privateChapter.current = chapterKey;
    if (oneScreenTimerRef.current != null) window.clearTimeout(oneScreenTimerRef.current);
    oneScreenTimerRef.current = null;
    oneScreenReadyRef.current = false;
    lastMeasuredTopRef.current = null;
    measuredRecordingRef.current = false;
    lastFinalSentRef.current = null;
  }, [state.historyRecording, chapterKey]);

  // Flush pending position and nudge sync when the reader window loses focus, hides, or closes.
  useEffect(() => {
    const flushAndPause = () => {
      if (!flushPendingRef.current()) idleSync.current?.flush();
    };
    const onVisibilityChange = () => {
      if (document.hidden) {
        if (oneScreenTimerRef.current != null) {
          window.clearTimeout(oneScreenTimerRef.current);
          oneScreenTimerRef.current = null;
        }
        flushAndPause();
      }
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

  /**
   * An illustration takes no room until it loads, which makes the chapter look shorter than it is. Only those on
   * screen count, since the others load when scrolled to. One that failed holds back only a chapter of nothing but
   * illustrations.
   */
  const illustrationsLoaded = (el: HTMLElement): boolean => {
    const hasText = state.pages.some((page) => page.kind === "text");
    const screen = el.getBoundingClientRect();
    return Array.from(el.querySelectorAll<HTMLImageElement>("[data-ordinal] img")).every((img) => {
      if (img.complete && (hasText || img.naturalWidth > 0)) return true;
      const box = img.getBoundingClientRect();
      return box.bottom < screen.top || box.top > screen.bottom;
    });
  };

  const applyRestoreViewport = (container: HTMLElement, vp: ReaderState["restoreViewport"]) => {
    const chapterRead = Boolean(ordered[currentIdx]?.read);
    const spoken = speech ?? readAloud?.getSnapshot();
    if (spoken?.phase === "playing" && spoken.chapter && spoken.chapter.url === chapter?.url) {
      const target = spoken.chapter.utterances[spoken.index];
      if (spoken.index === 0 || !target) container.scrollTop = 0;
      else container.querySelector(`[data-ordinal="${target.ordinal}"]`)?.scrollIntoView({ block: "center" });
      if (target) {
        const place = textPlaces.placeAt({ kind: "text", ordinal: target.ordinal, letter: target.letter ?? 0 });
        currentPlaceRef.current = place;
        setChapterPercent(shownPercent(place));
      }
      return;
    }
    if (vp?.top) {
      const hasStoredPlace = typeof vp.place === "number" && Number.isFinite(vp.place);
      const rawPlace = hasStoredPlace ? vp.place! : textPlaces.placeAt(vp.top);
      // Only sanitize stored places (vp.place present); live process-recovery (`reopenedAt`) omits vp.place
      // and carries the live `seenAt` top directly so an unread chapter scrolled to the bottom stays there.
      const effectiveTop: TopOfPage = hasStoredPlace && !chapterRead && (vp.top.kind === "end" || rawPlace >= 1)
        ? { kind: "start" }
        : vp.top;
      const place = hasStoredPlace ? effectivePlace(chapterRead, rawPlace) : rawPlace;
      const y = scrollTopForTopOfPage(container, effectiveTop, READER_TOP_EDGE_PX);
      if (y != null) container.scrollTop = y;
      currentPlaceRef.current = place;
      lastStableTopRef.current = effectiveTop;
      setChapterPercent(hasStoredPlace ? shownPercent(chapterRead, place) : shownPercent(place));
      return;
    }
    if (vp?.end) {
      if (!chapterRead) {
        container.scrollTop = 0;
        currentPlaceRef.current = 0;
        lastStableTopRef.current = { kind: "start" };
        setChapterPercent(0);
        return;
      }
      container.scrollTop = container.scrollHeight;
      currentPlaceRef.current = 1;
      lastStableTopRef.current = { kind: "end" };
      setChapterPercent(100);
      return;
    }
    if (typeof vp?.fraction === "number" && Number.isFinite(vp.fraction)) {
      const place = effectivePlace(chapterRead, vp.fraction);
      const top = textPlaces.topFor(place);
      const y = top
        ? scrollTopForTopOfPage(container, top, READER_TOP_EDGE_PX)
        : scrollTopForFraction(place, container.scrollHeight, container.clientHeight);
      container.scrollTop = y ?? scrollTopForFraction(place, container.scrollHeight, container.clientHeight);
      currentPlaceRef.current = place;
      lastStableTopRef.current = top;
      setChapterPercent(shownPercent(chapterRead, place));
      return;
    }
    if (vp && (vp.index > 0 || vp.offset > 0)) {
      const el = container.querySelector<HTMLElement>(`[data-ordinal="${vp.index}"]`);
      if (el) container.scrollTop = Math.max(0, el.offsetTop - READER_TOP_EDGE_PX + vp.offset);
      const top = measureTopOfPage(container, { topEdgePx: READER_TOP_EDGE_PX, hasMoved: false });
      const place = textPlaces.placeAt(top);
      currentPlaceRef.current = place;
      lastStableTopRef.current = top;
      setChapterPercent(shownPercent(place));
      return;
    }
    container.scrollTop = 0;
    currentPlaceRef.current = 0;
    lastStableTopRef.current = { kind: "start" };
    setChapterPercent(0);
  };
  const applyRestoreRef = useRef(applyRestoreViewport);
  applyRestoreRef.current = applyRestoreViewport;

  // Reset per-chapter transient flags when switching chapters.
  useEffect(() => {
    userMovedRef.current = false;
    measuredChapterKeyRef.current = null;
    manualMarkRef.current = false;
    lastMeasuredTopRef.current = null;
    lastFinalSentRef.current = null;
    lastStableTopRef.current = null;
    oneScreenReadyRef.current = false;
    oneScreenChapterKeyRef.current = null;
    oneScreenSavedRef.current = false;
    if (oneScreenTimerRef.current != null) {
      window.clearTimeout(oneScreenTimerRef.current);
      oneScreenTimerRef.current = null;
    }
    setRevealedImages(new Set());
  }, [chapterKey]);

  // Restore saved viewport on chapter open and whenever a live jump (`restoreSeq`) arrives.
  useEffect(() => {
    if (!restoreKey || restoredFor.current === restoreKey) return;
    restoredFor.current = restoreKey;
    const container = scrollRef.current;
    if (!container) return;
    const vp = state.restoreViewport;
    restoring.current = true;
    // Live jump (accepted offer or late open fetch) pins the target against lazy-image shifts until the user moves again.
    userMovedRef.current = false;
    if (saveTimer.current != null) window.clearTimeout(saveTimer.current);
    let unlockFrame = 0;
    const frame = requestAnimationFrame(() => {
      applyRestoreRef.current(container, vp);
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
  }, [restoreKey]);

  // Keep the same text at the top edge when typography, line spacing, or column width changes.
  useEffect(() => {
    const container = scrollRef.current;
    const pinTop = userMovedRef.current ? lastStableTopRef.current : restoreTargetRef.current?.top ?? lastStableTopRef.current;
    if (!chapterKey || !container || !pinTop) return;
    restoring.current = true;
    let unlockFrame = 0;
    const frame = requestAnimationFrame(() => {
      const y = scrollTopForTopOfPage(container, pinTop, READER_TOP_EDGE_PX);
      if (y != null) container.scrollTop = y;
      unlockFrame = requestAnimationFrame(() => {
        restoring.current = false;
      });
    });
    return () => {
      cancelAnimationFrame(frame);
      cancelAnimationFrame(unlockFrame);
      restoring.current = false;
    };
  }, [settings.fontSize, settings.lineHeightTimes10, settings.paragraphSpacing, settings.font, desktopPrefs.readerWidth]);

  const autoMarkRead = (el: HTMLElement, marksRead: typeof scrollMarksRead, afterScroll = false) => {
    if (!chapterKey || !book || !chapter) return;
    if (!state.historyRecording || autoMarkedFor.current === chapterKey || state.pages.length === 0) return;
    const open = ordered[currentIdx];
    // Older versions left private marks. Finishing again publicly can make one public.
    if (open?.read && !open.incognitoRead) return;
    if (!marksRead(readingView(el), settings)) return;
    autoMarkedFor.current = chapterKey;
    rpc("markCurrentChapterRead", { chapterSession: state.chapterSession,
      sourceId: book.sourceId,
      novelUrl: book.novelUrl,
      chapterUrl: chapter.url,
      ...(afterScroll && { afterScroll }),
    }).catch(() => {});
  };

  const savePositionSoon = (top: TopOfPage, place: number) => {
    if (!book || !chapter) return;
    if (saveTimer.current) window.clearTimeout(saveTimer.current);
    const recording = state.historyRecording;
    const target = { book, chapter, chapterSession: state.chapterSession, pages: state.pages };
    const persistPosition = (final: boolean) => sendPositionNow(top, place, recording, true, final, target);
    pendingPositionRef.current = persistPosition;
    saveTimer.current = window.setTimeout(() => {
      saveTimer.current = null;
      pendingPositionRef.current = null;
      persistPosition(false);
    }, 160);
  };

  const markUserInteraction = () => {
    suppressVoiceScrollUntilRef.current = 0;
  };

  const handleScroll = () => {
    const el = scrollRef.current;
    if (el) setTitleScrolledOut(el.scrollTop > 100);
    if (!el || !chapterKey || !book || !chapter || restoring.current) return;
    if (speaking && Date.now() < suppressVoiceScrollUntilRef.current) return;
    userMovedRef.current = true;
    if (oneScreenTimerRef.current != null) {
      window.clearTimeout(oneScreenTimerRef.current);
      oneScreenTimerRef.current = null;
    }
    const top = measureTopOfPage(el, { topEdgePx: READER_TOP_EDGE_PX, hasMoved: true });
    const place = textPlaces.placeAt(top);
    measuredChapterKeyRef.current = chapterKey;
    measuredRecordingRef.current = state.historyRecording;
    lastMeasuredTopRef.current = top;
    lastStableTopRef.current = top;
    currentPlaceRef.current = place;
    setChapterPercent(shownPercent(place));
    if (!state.historyRecording) return;
    idleSync.current?.touch();
    privateChapter.current = null;
    autoMarkRead(el, scrollMarksRead, true);
    savePositionSoon(top, place);
  };

  /**
   * Re-pins the restored place while lazy images/fonts settle before the user moves, runs unchanged
   * bottom-of-screen auto-mark-as-read, and arms the 3-second dwell rule for one-screen chapters.
   */
  const handleLayoutSettled = (el: HTMLElement) => {
    if (!userMovedRef.current && restoreTargetRef.current && spokenOrdinal === null) {
      restoring.current = true;
      applyRestoreRef.current(el, restoreTargetRef.current);
      requestAnimationFrame(() => {
        restoring.current = false;
      });
    }
    if (!state.historyRecording || privateChapter.current === chapterKey || !illustrationsLoaded(el)) return;
    autoMarkRead(el, openingMarksRead);
    // Opening writes nothing; only a chapter that fits on one screen and stays wholly visible in front for 3s counts.
    if (
      !contentFitsViewport(el.scrollHeight, el.clientHeight) ||
      document.hidden ||
      userMovedRef.current ||
      manualMarkRef.current ||
      spokenOrdinal !== null ||
      state.positionNotice
    ) {
      if (oneScreenTimerRef.current != null) {
        window.clearTimeout(oneScreenTimerRef.current);
        oneScreenTimerRef.current = null;
      }
      return;
    }
    if (!oneScreenReadyRef.current && oneScreenTimerRef.current == null && chapterKey) {
      const armedKey = chapterKey;
      oneScreenTimerRef.current = window.setTimeout(() => {
        oneScreenTimerRef.current = null;
        if (
          latestStateRef.current.chapterKey === armedKey &&
          !document.hidden &&
          !userMovedRef.current &&
          !manualMarkRef.current &&
          contentFitsViewport(el.scrollHeight, el.clientHeight) &&
          illustrationsLoaded(el)
        ) {
          oneScreenChapterKeyRef.current = armedKey;
          oneScreenRecordingRef.current = latestStateRef.current.historyRecording;
          oneScreenReadyRef.current = true;
          currentPlaceRef.current = 1;
          setChapterPercent(100);
        }
      }, ONE_SCREEN_READ_MS);
    }
  };
  const layoutSettled = useRef(handleLayoutSettled);
  layoutSettled.current = handleLayoutSettled;

  // Keep restored place steady as images/fonts/resize settle, and watch one-screen chapters.
  useEffect(() => {
    const container = scrollRef.current;
    if (!chapterKey || !container) return;
    let active = true;
    let timer = 0;
    const settle = () => {
      if (!userMovedRef.current && restoreTargetRef.current && spokenOrdinal === null) {
        restoring.current = true;
        applyRestoreRef.current(container, restoreTargetRef.current);
        requestAnimationFrame(() => {
          restoring.current = false;
        });
      }
      window.clearTimeout(timer);
      timer = window.setTimeout(async () => {
        await document.fonts.ready;
        if (!active) return;
        if (restoring.current) settle();
        else layoutSettled.current(container);
      }, LAYOUT_SETTLE_MS);
    };
    const observer = new ResizeObserver(settle);
    observer.observe(container);
    for (const child of container.children) observer.observe(child);
    // An illustration that fails, or that loads into a box of the same size, resizes nothing.
    container.addEventListener("load", settle, true);
    container.addEventListener("error", settle, true);
    return () => {
      active = false;
      window.clearTimeout(timer);
      observer.disconnect();
      container.removeEventListener("load", settle, true);
      container.removeEventListener("error", settle, true);
    };
  }, [chapterKey]);

  // Flush final position / one-screen dwell and cancel timers when leaving the chapter.
  // Capture the leaving chapter snapshot so a direct chapter A -> B render never flushes A's state under B.
  useEffect(() => {
    const leaving: FlushTarget | undefined =
      book && chapter && chapterKey
        ? { book, chapter, chapterKey, chapterSession: state.chapterSession, historyRecording: state.historyRecording, pages: state.pages }
        : undefined;
    return () => {
      if (oneScreenTimerRef.current != null) {
        window.clearTimeout(oneScreenTimerRef.current);
        oneScreenTimerRef.current = null;
      }
      if (leaving) {
        flushPendingRef.current({
          ...leaving,
          // Pick up any Incognito toggle that occurred before leaving.
          historyRecording: latestStateRef.current.historyRecording,
        });
      }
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

  const progress = [
    settings.showChapterPercent ? t("reader.chapterProgress", { percent: formatCount(chapterPercent) }) : null,
    settings.showBookPercent && bookPercent != null ? t("reader.bookProgress", { percent: formatCount(bookPercent) }) : null,
  ].filter((part) => part != null);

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
    void rpc(method, { chapterSession: state.chapterSession }).catch(onChapterSwitchFail);
  };

  const openChapter = (url: string) => {
    setShowToc(false);
    if (url === chapter.url) return;
    flushPendingPosition();
    onChapterSwitchStart();
    void rpc("read", { chapterSession: state.chapterSession, chapterUrl: url }).catch(onChapterSwitchFail);
  };

  return (
    <div
      data-reader-theme={effectiveTheme}
      data-reader-tone={palette.controlTone}
      className="relative flex h-full flex-col transition-colors duration-150"
      style={{ backgroundColor: palette.bg, color: palette.fg }}
    >
      {/* The chapter's progress while the bar that shows it as a number is hidden */}
      {(!chromeVisible || !settings.showChapterPercent) && (
        <div className="pointer-events-none absolute inset-x-0 top-0 z-30 h-0.5">
          <div
            className="h-full bg-accent transition-[width] duration-150"
            style={{ width: `${chapterPercent}%` }}
          />
        </div>
      )}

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
        {...windowDragProps}
        className={`absolute inset-x-0 top-0 z-20 flex h-[52px] items-center gap-3 px-4 backdrop-blur-xl transition-all duration-200 ${
          chromeVisible ? "translate-y-0 opacity-100" : "-translate-y-full opacity-0 pointer-events-none"
        }`}
        style={{
          paddingInlineEnd: platform === "windows" ? 0 : undefined,
          backgroundColor: palette.barBg,
          borderBottom: `1px solid ${palette.border}`,
        }}
      >
        <IconButton
          label={t("reader.backToBook")}
          tooltip={t("reader.backToBookShortcut")}
          onClick={() => {
            flushPendingPosition();
            void rpc("back").catch(() => {});
          }}
          className={barButton}
        >
          <ArrowLeft className="rtl:-scale-x-100" />
        </IconButton>

        <div className="flex min-w-0 flex-1 items-baseline gap-4">
          {/* The chapter's heading scrolls out of view first, so its name shows once. */}
          <div dir="auto" aria-hidden={!titleScrolledOut} className={cn("truncate text-title font-semibold transition-opacity", !titleScrolledOut && "opacity-0")}>
            {chapter.name}
          </div>
        </div>

        <div className="flex shrink-0 items-center gap-4 px-2 text-meta tabular-nums" style={{ color: palette.muted }}>
          {progress.map((part) => (
            <span key={part}>{part}</span>
          ))}
        </div>

        <div className="flex items-center gap-1">
          <IconButton
            label={t("reader.find")}
            tooltip={t("reader.findShortcut")}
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
            aria-pressed={showFind}
            className={cn(barButton, showFind && barButtonOn)}
          >
            <Search />
          </IconButton>

          {readAloud && (
            <IconButton
              label={t("reader.readAloud")}
              tooltip={t("reader.readAloudShortcut")}
              onClick={toggleReadAloud}
              data-tour="reader-read-aloud"
              aria-pressed={ttsOpen}
              className={cn(barButton, ttsOpen && barButtonOn)}
            >
              <Headphones />
            </IconButton>
          )}

          <IconButton
            label={t("reader.chapters")}
            tooltip={t("reader.chaptersShortcut")}
            onClick={() => {
              setShowToc((v) => !v);
              setShowSettings(false);
            }}
            data-tour="reader-chapters"
            className={cn(barButton, showToc && barButtonOn)}
          >
            <List />
          </IconButton>

          <Popover open={showSettings} onOpenChange={setShowSettings}>
            <PopoverTrigger asChild>
              <IconButton
                label={t("reader.typography")}
                tooltip={t("reader.typographyShortcut")}
                onClick={() => setShowToc(false)}
                data-tour="reader-settings"
                className={cn(barButton, showSettings && barButtonOn)}
              >
                <Type />
              </IconButton>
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
              />
            </PopoverContent>
          </Popover>

          <DropdownMenu>
            <DropdownMenuTrigger asChild>
              <IconButton
                label={t("reader.moreActions")}
                tooltip={t("reader.moreActions")}
                data-tour="reader-mark-read"
                className={barButton}
              >
                <MoreHorizontal />
              </IconButton>
            </DropdownMenuTrigger>
            <DropdownMenuContent align="end" className="min-w-[220px]">
              <DropdownMenuItem
                disabled={state.busy}
                onSelect={() => {
                  const nextRead = !ordered[currentIdx]?.read;
                  manualMarkRef.current = true;
                  if (oneScreenTimerRef.current != null) {
                    window.clearTimeout(oneScreenTimerRef.current);
                    oneScreenTimerRef.current = null;
                  }
                  autoMarkedFor.current = chapterKey;
                  void rpc("markChaptersRead", { chapterSession: state.chapterSession, chapterUrls: [chapter.url], read: nextRead })
                    .then(() => showToast(nextRead ? t("reader.markedRead") : t("reader.markedUnread"), "success"))
                    .catch(() => {});
                }}
              >
                {ordered[currentIdx]?.read ? t("reader.markUnread") : t("reader.markRead")}
              </DropdownMenuItem>
              <DropdownMenuItem
                disabled={saved || state.busy || state.offline}
                onSelect={() => {
                  void rpc("download", { chapterSession: state.chapterSession })
                    .then(() => showToast(t("reader.queuedOffline"), "success"))
                    .catch(() => {});
                }}
              >
                {saved ? t("reader.savedOffline") : t("reader.saveOffline")}
              </DropdownMenuItem>
              {settings.hideInlineImages && imageOrdinals.length > 0 && (
                <DropdownMenuItem
                  onSelect={() => setRevealedImages(allImagesRevealed ? new Set() : new Set(imageOrdinals))}
                >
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
                      {t("detail.openInBrowserWindow")}
                    </DropdownMenuItem>
                  )}
                  <DropdownMenuItem onSelect={() => void openExternalUrl(webPage.url).catch(() => {})}>
                    {t("common.openInBrowser")}
                  </DropdownMenuItem>
                </>
              )}
            </DropdownMenuContent>
          </DropdownMenu>

          <IconButton
            label={isFullscreen ? t("reader.exitFullscreen") : t("reader.fullscreen")}
            tooltip={isFullscreen ? t("reader.exitFullscreenShortcut") : t("reader.fullscreenShortcut")}
            onClick={() => void toggleFullscreen()}
            className={barButton}
          >
            {isFullscreen ? <Minimize2 /> : <Maximize2 />}
          </IconButton>
        </div>
        <WindowControls tone={palette.controlTone} />
      </header>

      {/* Virtualized slide-over Table of Contents drawer */}
      {showToc && (
        <TocDrawer
          chapters={ordered}
          currentUrl={chapter.url}
          readCount={book.readCount}
          local={isImportedBook(book.sourceId)}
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
          className="absolute end-5 top-[60px] z-30 flex items-center gap-1 rounded-surface border border-border-strong bg-popover px-2.5 py-1.5 text-foreground shadow-popover animate-modal-enter"
        >
          <Search className="h-3.5 w-3.5 shrink-0 text-faint" />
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
            className="ms-1 h-7 w-[180px] bg-transparent text-body text-foreground placeholder:text-faint focus:outline-none"
          />
          {/* As wide as its longest text, so the bar never changes size. */}
          <span role="status" className="grid shrink-0 justify-items-end px-1 text-meta tabular-nums text-muted-foreground *:col-start-1 *:row-start-1">
            <span aria-hidden className="invisible">{t("reader.noMatches")}</span>
            {findQuery.trim() && (
              <bdi dir={findMatchCount > 0 ? "ltr" : undefined}>
                {findMatchCount > 0 ? formatProgress(findActiveIdx + 1, findMatchCount) : t("reader.noMatches")}
              </bdi>
            )}
          </span>
          <IconButton
            size="sm"
            label={t("reader.previousMatch")}
            tooltip={t("reader.previousMatchShortcut")}
            disabled={findMatchCount === 0}
            onClick={() => setFindActiveIdx((idx) => idx - 1)}
          >
            <ChevronUp />
          </IconButton>
          <IconButton
            size="sm"
            label={t("reader.nextMatch")}
            tooltip={t("reader.nextMatchShortcut")}
            disabled={findMatchCount === 0}
            onClick={() => setFindActiveIdx((idx) => idx + 1)}
          >
            <ChevronDown />
          </IconButton>
          <IconButton
            size="sm"
            label={t("reader.closeFind")}
            tooltip={t("reader.closeShortcut")}
            onClick={() => setShowFind(false)}
          >
            <X />
          </IconButton>
        </div>
      )}

      {/* Quiet non-blocking cross-device reading place offer (floats at bottom with zero layout shift) */}
      {state.placeOffer && (
        <div className="pointer-events-none absolute inset-x-4 bottom-5 z-20 flex justify-center">
          <div
            role="status"
            aria-live="polite"
            data-place-offer={state.placeOffer.kind}
            onClick={(e) => e.stopPropagation()}
            className="pointer-events-auto flex max-w-full flex-wrap items-center gap-x-3 gap-y-1.5 rounded-surface border px-4 py-2 text-body shadow-popover backdrop-blur-xl animate-fade-in"
            style={{
              backgroundColor: palette.barBg,
              borderColor: palette.border,
              color: palette.fg,
            }}
          >
            <span className="min-w-0 flex-1 wrap-anywhere">
              {state.placeOffer.kind === "further"
                ? t("reader.offerFurther", { percent: formatCount(state.placeOffer.percent) })
                : state.placeOffer.kind === "finished"
                  ? t("reader.offerFinished")
                  : state.placeOffer.kind === "otherChapter"
                    ? t("reader.offerChapter", { name: state.placeOffer.name })
                    : t("reader.offerOpened")}
            </span>
            <div className="flex shrink-0 items-center gap-1.5">
              {state.placeOffer.kind === "further" && (
                <button
                  type="button"
                  onClick={() => void rpc("acceptPlaceOffer", { chapterSession: state.chapterSession }).catch(() => {})}
                  className="rounded-control bg-current/10 px-2.5 py-1 text-meta font-medium text-inherit transition-colors hover:bg-current/15 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-accent"
                >
                  {t("reader.offerGoThere")}
                </button>
              )}
              {state.placeOffer.kind === "finished" && state.placeOffer.hasNext && (
                <button
                  type="button"
                  disabled={state.busy}
                  onClick={() => {
                    flushPendingPosition();
                    onChapterSwitchStart();
                    void rpc("acceptPlaceOffer", { chapterSession: state.chapterSession }).catch(onChapterSwitchFail);
                  }}
                  className="rounded-control bg-current/10 px-2.5 py-1 text-meta font-medium text-inherit transition-colors hover:bg-current/15 disabled:opacity-50 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-accent"
                >
                  {state.placeOffer.isImmediateNext !== false ? t("reader.nextChapter") : t("reader.continue")}
                </button>
              )}
              {state.placeOffer.kind === "otherChapter" && (
                <button
                  type="button"
                  disabled={state.busy}
                  onClick={() => {
                    flushPendingPosition();
                    onChapterSwitchStart();
                    void rpc("acceptPlaceOffer", { chapterSession: state.chapterSession }).catch(onChapterSwitchFail);
                  }}
                  className="rounded-control bg-current/10 px-2.5 py-1 text-meta font-medium text-inherit transition-colors hover:bg-current/15 disabled:opacity-50 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-accent"
                >
                  {t("reader.offerGoThere")}
                </button>
              )}
              <IconButton
                size="sm"
                label={t("updates.dismiss")}
                onClick={() => void rpc("dismissPlaceOffer", { chapterSession: state.chapterSession }).catch(() => {})}
                className={barButton}
              >
                <X />
              </IconButton>
            </div>
          </div>
        </div>
      )}

      {/* Reading surface */}
      <div
        ref={scrollRef}
        tabIndex={-1}
        onScroll={handleScroll}
        onWheel={markUserInteraction}
        onTouchStart={markUserInteraction}
        onPointerDown={markUserInteraction}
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
        // The article sets its own direction.
        className="flex-1 overflow-y-auto px-6 pt-[88px] pb-12 outline-none rtl:[direction:ltr]"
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
              <p role="status" className="mb-6 text-meta" style={{ color: palette.muted }}>
                {state.positionNotice}
              </p>
            )}

            <h1 className="mb-8 text-[1.65em] font-semibold leading-tight tracking-[-0.015em]">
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
                        data-block-kind="separator"
                        className="my-4 border-0 border-t"
                        style={{ borderColor: palette.border }}
                      />
                    );
                  }
                  if (page.kind === "image") {
                    const src = coverUrl(coverBaseUrl, page.url);
                    const hidden = settings.hideInlineImages && !revealedImages.has(page.ordinal);
                    return (
                      <div key={page.ordinal} data-ordinal={page.ordinal} data-block-kind="image" className="my-2 flex justify-center">
                        {hidden ? (
                          <button
                            type="button"
                            className="rounded-control border px-4 py-2 text-body font-medium transition-opacity hover:opacity-85"
                            style={{ borderColor: palette.border, color: palette.muted }}
                            onClick={(event) => {
                              event.stopPropagation();
                              setRevealedImages((current) => new Set(current).add(page.ordinal));
                            }}
                          >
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
                              className="rounded-surface focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-accent"
                            >
                              <img
                                src={src}
                                alt=""
                                loading="lazy"
                                className="max-h-[70vh] cursor-zoom-in rounded-surface object-contain"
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
                      data-block-kind="text"
                      className={`whitespace-pre-line transition-colors duration-150 ${
                        isTtsActive
                          ? "-mx-3 rounded-control bg-accent-soft px-3"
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
              className="mt-14 flex items-center justify-between gap-4 pb-8"
            >
              <Button
                variant="ghost"
                size="lg"
                disabled={!prevChapter || state.busy}
                onClick={() => navigateChapter("readPrevious")}
                className={cn(barButton, "-ms-4")}
              >
                {t("reader.previousChapter")}
              </Button>
              {!nextChapter && (
                <span className="text-meta" style={{ color: palette.muted }}>
                  {t("reader.endOfChapters")}
                </span>
              )}
              <Button
                variant="primary"
                size="lg"
                disabled={!nextChapter || state.busy}
                data-tour="reader-next"
                onClick={() => navigateChapter("readNext")}
              >
                {t("reader.nextChapter")}
              </Button>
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
  local,
  offline,
  onSelect,
  onClose,
}: {
  chapters: Chapter[];
  currentUrl: string;
  readCount: number;
  /** An imported book: its chapters are always on this computer. */
  local: boolean;
  offline: boolean;
  onSelect: (chapterUrl: string) => void;
  onClose: () => void;
}) {
  const { t, lang } = useI18n();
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

  // Numbered as on the novel page.
  const { rows, numberChars } = useMemo(() => {
    const numbers = chapterNumbers(chapters);
    const rows = chapters.map((chapter, i) => {
      const number = numbers[i];
      return { chapter, number, label: number == null ? null : formatChapterNumber(number, lang) };
    });
    return { rows, numberChars: rows.reduce((max, { label }) => Math.max(max, label?.length ?? 0), 2) };
  }, [chapters, lang]);
  const visible = useMemo(
    () => (filter.trim() ? rows.filter(({ chapter, number }) => matchesChapter(chapter.name, number, filter)) : rows),
    [rows, filter],
  );

  const virtualizer = useVirtualizer({
    count: visible.length,
    getScrollElement: () => scrollParentRef.current,
    estimateSize: () => CHAPTER_ROW_HEIGHT,
    overscan: 14,
    getItemKey: (index) => visible[index]?.chapter.url ?? index,
  });

  // Auto-scroll directly to the currently open chapter when opening TOC or clearing the filter.
  useEffect(() => {
    if (filter.trim()) return;
    const idx = visible.findIndex(({ chapter }) => chapter.url === currentUrl);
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
      className="absolute end-0 top-[52px] bottom-0 z-30 flex w-[348px] max-w-full flex-col border-s border-border-strong bg-popover text-popover-foreground shadow-popover outline-none animate-modal-enter"
    >
      <div className="flex items-center justify-between px-4 pt-3 pb-2">
        <div className="flex items-baseline gap-4">
          <h2 className="text-title font-semibold">{t("reader.chapters")}</h2>
          <span className="text-meta tabular-nums text-muted-foreground">
            {t("detail.readOf", { read: formatCount(readCount), total: formatCount(chapters.length) })}
          </span>
        </div>
        <IconButton
          size="sm"
          label={t("reader.closeChapters")}
          onClick={onClose}
        >
          <X />
        </IconButton>
      </div>

      {chapters.length > 20 && (
        <div className="px-4 pb-2">
          <SearchPill value={filter} onChange={setFilter} placeholder={t("reader.filterChapters")} />
        </div>
      )}

      <div ref={scrollParentRef} className={cn("mx-1 min-h-0 flex-1 pb-2", scrollY)}>
        {visible.length === 0 ? (
          <EmptyState
            icon={SearchX}
            title={t("detail.noMatchingChapters")}
            actionLabel={t("common.clearSearch")}
            onAction={() => setFilter("")}
          />
        ) : (
          <div className="relative" style={{ height: virtualizer.getTotalSize() }}>
            {virtualizer.getVirtualItems().map((item) => {
              const { chapter: ch, number, label } = visible[item.index];
              const active = ch.url === currentUrl;
              const readable = !ch.locked && (!offline || Boolean(ch.downloaded));
              return (
                <button
                  key={item.key}
                  type="button"
                  disabled={!readable}
                  aria-current={active ? "true" : undefined}
                  onClick={() => onSelect(ch.url)}
                  style={{
                    height: `${item.size}px`,
                    transform: `translateY(${item.start}px)`,
                  }}
                  className={cn(
                    "absolute inset-x-0 top-0 flex cursor-default items-center gap-3 rounded-control px-3 text-start text-body transition-colors disabled:cursor-not-allowed [&_svg]:size-3.5 [&_svg]:shrink-0",
                    active ? "bg-accent-soft" : readable && "hover:bg-highlight",
                  )}
                >
                  <span style={{ width: `${numberChars}ch` }} className={cn("shrink-0 text-end text-meta whitespace-nowrap tabular-nums", active ? "text-accent" : "text-faint")}>
                    {label ?? <span aria-hidden>—</span>}
                  </span>
                  <span
                    dir="auto"
                    className={cn("min-w-0 flex-1 truncate", active ? "text-accent" : !readable || ch.read ? "text-faint" : "text-foreground")}
                  >
                    {chapterTitle(ch.name, number)}
                  </span>
                  <span className="flex shrink-0 items-center gap-2 text-faint">
                    {ch.read && <Eye role="img" aria-label={t("detail.chapterRead")} />}
                    {ch.locked ? (
                      <Lock role="img" aria-label={t("detail.filterLocked")} />
                    ) : (
                      // Every chapter of an imported book is saved, so there is nothing to tell apart.
                      !local && (ch.downloaded ? <Check role="img" aria-label={t("detail.savedOffline")} /> : <span className="size-3.5" />)
                    )}
                  </span>
                </button>
              );
            })}
          </div>
        )}
      </div>
    </aside>
  );
}

type TypographyTab = "text" | "layout" | "behavior";
/** The last tab used, so T reopens where the reader left off. */
let lastTypographyTab: TypographyTab = "text";

const SECTION_LABEL = "text-meta text-muted-foreground";
/** Typography and reader behaviour, split into tabs so the panel stays short and the page stays visible. */
function TypographyPanel({
  settings,
  desktopPrefs,
  updateDesktopPrefs,
  updateSettings,
  textAlign,
  setAlignment,
  onHideImagesChange,
}: {
  settings: DesktopReaderSettings;
  desktopPrefs: DesktopPrefs;
  updateDesktopPrefs: (patch: Partial<DesktopPrefs>) => void;
  updateSettings: (patch: Record<string, unknown>) => void;
  textAlign: ReaderTextAlign;
  setAlignment: (align: ReaderTextAlign) => void;
  onHideImagesChange: () => void;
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
      <div className="p-3 pb-0">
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
                "flex h-9 items-center justify-center rounded-control bg-highlight text-caption font-medium text-foreground",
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
                    "flex h-9 items-center justify-center rounded-control border text-caption font-medium",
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
          <ToggleGroup
            type="single"
            aria-label={t("settings.typeface")}
            value={settings.font}
            onValueChange={(font) => font && updateSettings({ font })}
            className="mt-2 grid w-full grid-cols-3"
          >
            {(
              [
                ["DEFAULT", "settings.fontSans"],
                ["SERIF", "settings.fontSerif"],
                ["MONOSPACE", "settings.fontMono"],
              ] as [ReaderFont, MessageKey][]
            ).map(([font, label]) => (
              <ToggleGroupItem key={font} value={font} style={{ fontFamily: FONT_FAMILIES[font] }}>
                {t(label)}
              </ToggleGroupItem>
            ))}
          </ToggleGroup>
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
            aria-label={t("settings.autoMark")}
            value={settings.markAsReadStrategy}
            onValueChange={(value) => value && updateSettings({ markAsReadStrategy: value as MarkAsReadStrategy })}
            className="mt-2 grid w-full grid-cols-3"
          >
            <ToggleGroupItem value="PERCENT">{t("settings.markPercent")}</ToggleGroupItem>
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

        <div>
          <SwitchRow
            title={t("reader.showChapterPercent")}
            checked={settings.showChapterPercent}
            onChange={(showChapterPercent) => updateSettings({ showChapterPercent })}
          />
          <SwitchRow
            title={t("reader.showBookPercent")}
            checked={settings.showBookPercent}
            onChange={(showBookPercent) => updateSettings({ showBookPercent })}
          />
          <SwitchRow
            title={t("reader.hideImagesPrivacy")}
            checked={settings.hideInlineImages}
            onChange={(hideInlineImages) => {
              onHideImagesChange();
              updateSettings({ hideInlineImages });
            }}
          />
          <SwitchRow
            title={t("settings.shimmer")}
            checked={settings.grimoireEasterEgg}
            onChange={(grimoireEasterEgg) => updateSettings({ grimoireEasterEgg })}
          />
        </div>
      </TabsContent>
    </Tabs>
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
