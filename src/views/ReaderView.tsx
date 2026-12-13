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
  Check,
  CheckCircle2,
  CircleCheck,
  HardDriveDownload,
  Headphones,
  Type,
  Minus,
  Pause,
  Play,
  Plus,
  List,
  Lock,
  Search,
  SkipBack,
  SkipForward,
  Square,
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
} from "lucide-react";
import type {
  Chapter,
  MarkAsReadStrategy,
  ReaderColorTheme,
  ReaderFont,
  ReaderState,
  ReaderTextAlign,
} from "../api/types";
import { coverUrl, rpc } from "../api/client";
import { WindowControls } from "../components/WindowControls";
import { ImageLightbox } from "../components/ImageLightbox";
import { useToast } from "../components/Toast";
import { renderSafeHtml } from "../utils/safeHtml";
import { registerReaderFlush } from "../utils/readerFlush";
import { READER_WIDTH_PX, useDesktopPrefs, type ReaderWidthPreset } from "../utils/desktopPrefs";

const RTL_LANGS = new Set(["ar", "he", "fa", "ur"]);
const GRIMOIRE_RE = /\b(grimoires?)\b/gi;
const TTS_RATES = [0.75, 1.0, 1.25, 1.5, 1.75, 2.0] as const;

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
          title="Grimoire easter egg — click to toggle"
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
  const { showToast } = useToast();

  const scrollRef = useRef<HTMLDivElement>(null);
  const settingsDialogRef = useRef<HTMLDivElement>(null);
  const findInputRef = useRef<HTMLInputElement>(null);
  const ttsSessionRef = useRef(0);
  const restoredFor = useRef<string | null>(null);
  const autoMarkedFor = useRef<string | null>(null);
  const saveTimer = useRef<number | null>(null);
  const restoring = useRef(false);

  const [showSettings, setShowSettings] = useState(false);
  const [showToc, setShowToc] = useState(false);
  const [showFind, setShowFind] = useState(false);
  const [findQuery, setFindQuery] = useState("");
  const [findActiveIdx, setFindActiveIdx] = useState(0);
  const [findMatchCount, setFindMatchCount] = useState(0);

  const ttsSupported = typeof window !== "undefined" && "speechSynthesis" in window;
  const [ttsOpen, setTtsOpen] = useState(false);
  const [ttsPlaying, setTtsPlaying] = useState(false);
  const [ttsPaused, setTtsPaused] = useState(false);
  const [ttsIdx, setTtsIdx] = useState(0);
  const [ttsVoices, setTtsVoices] = useState<SpeechSynthesisVoice[]>([]);

  const [chromeVisible, setChromeVisible] = useState(true);
  const [chapterPercent, setChapterPercent] = useState(0);
  const [revealedImages, setRevealedImages] = useState<Set<number>>(() => new Set());
  const [lightboxImage, setLightboxImage] = useState<{ src: string; alt: string } | null>(null);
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
  const ttsParagraphs = useMemo(
    () =>
      state.pages
        .filter((p): p is Extract<typeof p, { kind: "text" }> => p.kind === "text" && p.text.trim().length > 0)
        .map((p) => ({ ordinal: p.ordinal, text: p.text.trim() })),
    [state.pages],
  );
  const activeTtsOrdinal = ttsOpen && ttsParagraphs[ttsIdx] ? ttsParagraphs[ttsIdx].ordinal : null;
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
    return "The grimoire lay open upon the desk, its ink catching the quiet lamplight as the next chapter began.";
  }, [state.pages]);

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

  // Move focus into the typography popover when opened and restore focus on close.
  useEffect(() => {
    if (!showSettings) return;
    const opener = document.activeElement as HTMLElement | null;
    settingsDialogRef.current?.focus();
    return () => {
      if (opener?.isConnected) opener.focus();
    };
  }, [showSettings]);

  // Load available OS speech synthesis voices.
  useEffect(() => {
    if (!ttsSupported) return;
    const synth = window.speechSynthesis;
    const loadVoices = () => {
      const list = synth.getVoices();
      if (list.length > 0) setTtsVoices(list);
    };
    loadVoices();
    synth.addEventListener?.("voiceschanged", loadVoices);
    return () => {
      synth.removeEventListener?.("voiceschanged", loadVoices);
    };
  }, [ttsSupported]);

  const stopTts = useCallback(() => {
    ttsSessionRef.current += 1;
    setTtsPlaying(false);
    setTtsPaused(false);
    if (ttsSupported) {
      try {
        window.speechSynthesis.cancel();
      } catch {
        // Ignore platform synthesis errors.
      }
    }
  }, [ttsSupported]);

  const pauseTts = useCallback(() => {
    if (!ttsSupported) return;
    try {
      window.speechSynthesis.pause();
      setTtsPlaying(false);
      setTtsPaused(true);
    } catch {
      stopTts();
    }
  }, [ttsSupported, stopTts]);

  const speakParagraphAt = useCallback(
    (index: number, rateOverride?: number, voiceUriOverride?: string) => {
      if (!ttsSupported) return;
      if (index < 0 || index >= ttsParagraphs.length) {
        stopTts();
        return;
      }
      const session = ++ttsSessionRef.current;
      const synth = window.speechSynthesis;
      try {
        synth.cancel();
      } catch {
        // Ignore cancel errors.
      }
      const entry = ttsParagraphs[index];
      setTtsIdx(index);
      setTtsPaused(false);
      setTtsPlaying(true);

      const el = scrollRef.current?.querySelector<HTMLElement>(`[data-ordinal="${entry.ordinal}"]`);
      el?.scrollIntoView({ behavior: "smooth", block: "center" });

      const rate = rateOverride ?? desktopPrefs.ttsRate;
      const voiceUri = voiceUriOverride ?? desktopPrefs.ttsVoiceUri;
      const utterance = new SpeechSynthesisUtterance(entry.text);
      utterance.rate = rate;
      if (voiceUri) {
        const chosen = ttsVoices.find((v) => v.voiceURI === voiceUri);
        if (chosen) utterance.voice = chosen;
      }
      utterance.onend = () => {
        if (ttsSessionRef.current !== session) return;
        if (index + 1 < ttsParagraphs.length) {
          speakParagraphAt(index + 1, rate, voiceUri);
        } else {
          setTtsPlaying(false);
          setTtsPaused(false);
        }
      };
      utterance.onerror = () => {
        if (ttsSessionRef.current !== session) return;
        setTtsPlaying(false);
        setTtsPaused(false);
      };
      synth.speak(utterance);
    },
    [ttsSupported, ttsParagraphs, desktopPrefs.ttsRate, desktopPrefs.ttsVoiceUri, ttsVoices, stopTts],
  );

  const resumeOrPlayTts = useCallback(() => {
    if (!ttsSupported) return;
    const synth = window.speechSynthesis;
    if (ttsPaused && (synth.paused || synth.speaking)) {
      try {
        synth.resume();
        setTtsPaused(false);
        setTtsPlaying(true);
        return;
      } catch {
        // Fall through to starting the paragraph fresh.
      }
    }
    setTtsPaused(false);
    speakParagraphAt(ttsIdx);
  }, [ttsSupported, ttsPaused, speakParagraphAt, ttsIdx]);

  // Cancel TTS cleanly on chapter change or unmount so speech never leaks.
  useEffect(() => {
    stopTts();
    setTtsIdx(0);
    setFindActiveIdx(0);
  }, [chapterKey, stopTts]);

  useEffect(() => {
    return () => {
      ttsSessionRef.current += 1;
      if (ttsSupported) {
        try {
          window.speechSynthesis.cancel();
        } catch {
          // Ignore cleanup errors.
        }
      }
    };
  }, [ttsSupported]);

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

  // Reader-specific keyboard shortcuts: Ctrl/Cmd+F find, R TTS, T typography, C chapters, M chrome, J/K scroll, Esc overlays.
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
        if (!ttsSupported) {
          showToast("Read aloud is unavailable on this system", "info");
          return;
        }
        if (ttsOpen) {
          stopTts();
          setTtsOpen(false);
        } else {
          setTtsOpen(true);
        }
      } else if (key === "m") {
        e.preventDefault();
        setChromeVisible((v) => !v);
      } else if (key === "j" && scrollRef.current) {
        e.preventDefault();
        scrollRef.current.scrollBy({ top: 180, behavior: "smooth" });
      } else if (key === "k" && scrollRef.current) {
        e.preventDefault();
        scrollRef.current.scrollBy({ top: -180, behavior: "smooth" });
      }
    };
    window.addEventListener("keydown", onKey, true);
    return () => window.removeEventListener("keydown", onKey, true);
  }, [showFind, showSettings, showToc, lightboxImage, ttsSupported, ttsOpen, showToast, stopTts]);

  const pendingPositionRef = useRef<(() => Promise<void> | void) | null>(null);

  const flushPendingPosition = (): Promise<void> | void => {
    if (saveTimer.current != null) {
      window.clearTimeout(saveTimer.current);
      saveTimer.current = null;
      const run = pendingPositionRef.current;
      pendingPositionRef.current = null;
      return run?.();
    }
  };

  useEffect(() => {
    registerReaderFlush(flushPendingPosition);
    return () => registerReaderFlush(null);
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
      if (vp?.end) {
        container.scrollTop = container.scrollHeight;
      } else if (vp && (vp.index > 0 || vp.offset > 0)) {
        const el = container.querySelector<HTMLElement>(`[data-ordinal="${vp.index}"]`);
        if (el) container.scrollTop = Math.max(0, el.offsetTop - 88 + vp.offset);
      } else {
        container.scrollTop = 0;
      }
      const max = Math.max(1, container.scrollHeight - container.clientHeight);
      setChapterPercent(Math.min(100, Math.round((container.scrollTop / max) * 100)));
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
    const maxScroll = Math.max(1, el.scrollHeight - el.clientHeight);
    const pct = Math.min(100, Math.max(0, Math.round((el.scrollTop / maxScroll) * 100)));
    setChapterPercent(pct);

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
      return rpc("position", {
        sourceId: book.sourceId,
        novelUrl: book.novelUrl,
        chapterUrl: chapter.url,
        paragraph: visibleOrdinal,
        offset,
        progress: pct / 100,
        userInitiated: true,
      }).catch(() => {});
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
    };
  }, [chapterKey]);

  if (!book || !chapter) return null;

  const bookPercent =
    ordered.length > 0 && currentIdx >= 0
      ? Math.round(((currentIdx + chapterPercent / 100) / ordered.length) * 100)
      : null;

  const progressLabel = [
    settings.showChapterPercent ? `${chapterPercent}%` : null,
    settings.showBookPercent && bookPercent != null ? `Book ${bookPercent}%` : null,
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
    showToast(next ? "Grimoire word shimmer enabled" : "Grimoire word shimmer disabled", "info");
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
      <div className="pointer-events-none fixed left-0 right-0 top-0 z-30 h-[2px]">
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
          className="fixed inset-x-0 top-0 z-20 h-3"
        />
      )}

      {/* Floating reader top bar (overlays smoothly with zero scroll jump) */}
      <header
        data-tauri-drag-region
        className={`absolute inset-x-0 top-0 z-20 flex h-[52px] items-center gap-3 px-4 backdrop-blur-xl transition-all duration-200 ${
          chromeVisible ? "translate-y-0 opacity-100" : "-translate-y-full opacity-0 pointer-events-none"
        }`}
        style={{
          backgroundColor: palette.barBg,
          borderBottom: `1px solid ${palette.border}`,
        }}
      >
        <button
          type="button"
          title="Back to book (Esc)"
          aria-label="Back to book"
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
          {settings.hideInlineImages && imageOrdinals.length > 0 && (
            <button
              type="button"
              title={allImagesRevealed ? "Hide chapter images" : "Reveal all chapter images"}
              aria-label={allImagesRevealed ? "Hide chapter images" : "Reveal all chapter images"}
              onClick={() => {
                setRevealedImages(allImagesRevealed ? new Set() : new Set(imageOrdinals));
              }}
              className={`flex h-8 w-8 items-center justify-center rounded-full transition-colors ${hoverBtnClass}`}
            >
              {allImagesRevealed ? <EyeOff className="h-4 w-4" /> : <Eye className="h-4 w-4" />}
            </button>
          )}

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
            title="Find in chapter (Ctrl+F)"
            aria-label="Find in chapter"
            aria-pressed={showFind}
            className={`flex h-8 w-8 items-center justify-center rounded-full transition-colors ${
              showFind ? "bg-[var(--accent-soft)] text-[var(--accent)]" : hoverBtnClass
            }`}
          >
            <Search className="h-4 w-4" />
          </button>

          {ttsSupported && (
            <button
              type="button"
              onClick={() => {
                if (ttsOpen) {
                  stopTts();
                  setTtsOpen(false);
                } else {
                  setTtsOpen(true);
                }
              }}
              title="Read aloud (R)"
              aria-label="Read aloud"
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
            title="Chapters (C)"
            aria-label="Chapters"
            className={`flex h-8 w-8 items-center justify-center rounded-full transition-colors ${
              showToc ? "bg-[var(--accent-soft)] text-[var(--accent)]" : hoverBtnClass
            }`}
          >
            <List className="h-4 w-4" />
          </button>

          <button
            type="button"
            disabled={state.busy}
            title={ordered[currentIdx]?.read ? "Mark as unread" : "Mark as read"}
            aria-label={ordered[currentIdx]?.read ? "Mark as unread" : "Mark as read"}
            onClick={() => {
              const nextRead = !ordered[currentIdx]?.read;
              autoMarkedFor.current = chapterKey;
              void rpc("markChaptersRead", { chapterUrls: [chapter.url], read: nextRead })
                .then(() => showToast(nextRead ? "Marked chapter as read" : "Marked chapter as unread", "success"))
                .catch(() => {});
            }}
            className={`flex h-8 w-8 items-center justify-center rounded-full transition-colors disabled:opacity-55 ${hoverBtnClass}`}
          >
            {ordered[currentIdx]?.read ? (
              <CircleCheck className="h-4 w-4 text-[var(--accent)]" />
            ) : (
              <CheckCircle2 className="h-4 w-4 opacity-75" />
            )}
          </button>

          <button
            type="button"
            disabled={saved || state.busy || state.offline}
            onClick={() => {
              void rpc("download")
                .then(() => showToast("Queued chapter for offline reading", "success"))
                .catch(() => {});
            }}
            title={saved ? "Saved offline" : "Save chapter offline"}
            aria-label={saved ? "Saved offline" : "Save chapter offline"}
            className={`flex h-8 w-8 items-center justify-center rounded-full transition-colors disabled:opacity-55 ${hoverBtnClass}`}
          >
            {saved ? (
              <HardDriveDownload className="h-4 w-4 text-[var(--accent)]" />
            ) : (
              <Download className="h-4 w-4" />
            )}
          </button>

          <button
            type="button"
            onClick={() => {
              setShowSettings((v) => !v);
              setShowToc(false);
            }}
            title="Typography & reader settings (T)"
            className={`flex h-8 items-center gap-1.5 rounded-full px-3 text-[12.5px] font-medium transition-colors ${
              showSettings ? "bg-[var(--accent-soft)] text-[var(--accent)]" : hoverBtnClass
            }`}
          >
            <Type className="h-3.5 w-3.5" />
            Aa
          </button>

          <button
            type="button"
            onClick={() => void toggleFullscreen()}
            title={isFullscreen ? "Exit fullscreen (F11)" : "Fullscreen (F11)"}
            aria-label={isFullscreen ? "Exit fullscreen" : "Fullscreen"}
            className={`flex h-8 w-8 items-center justify-center rounded-full transition-colors ${hoverBtnClass}`}
          >
            {isFullscreen ? <Minimize2 className="h-3.5 w-3.5" /> : <Maximize2 className="h-3.5 w-3.5" />}
          </button>

          <WindowControls tone={palette.controlTone} />
        </div>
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
          aria-label="Find in chapter"
          className="absolute right-5 top-[60px] z-30 flex items-center gap-1.5 rounded-xl border border-[var(--border-strong)] bg-[var(--bg-elevated)] px-2.5 py-1.5 text-[var(--text-primary)] shadow-2xl animate-modal-enter"
        >
          <Search className="h-3.5 w-3.5 shrink-0 text-[var(--text-muted)]" />
          <input
            ref={findInputRef}
            data-reader-find-input="true"
            type="text"
            aria-label="Find in chapter"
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
            placeholder="Find in chapter…"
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
            aria-label="Previous match"
            title="Previous match (Shift+Enter)"
            onClick={() => setFindActiveIdx((idx) => idx - 1)}
            className="flex h-6 w-6 items-center justify-center rounded-md text-[var(--text-secondary)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)] disabled:opacity-30"
          >
            <ChevronUp className="h-3.5 w-3.5" />
          </button>
          <button
            type="button"
            disabled={findMatchCount === 0}
            aria-label="Next match"
            title="Next match (Enter)"
            onClick={() => setFindActiveIdx((idx) => idx + 1)}
            className="flex h-6 w-6 items-center justify-center rounded-md text-[var(--text-secondary)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)] disabled:opacity-30"
          >
            <ChevronDown className="h-3.5 w-3.5" />
          </button>
          <button
            type="button"
            aria-label="Close find bar"
            title="Close (Esc)"
            onClick={() => setShowFind(false)}
            className="flex h-6 w-6 items-center justify-center rounded-md text-[var(--text-muted)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)]"
          >
            <X className="h-3.5 w-3.5" />
          </button>
        </div>
      )}

      {/* Typography & reader settings popover with live chapter preview */}
      {showSettings && (
        <div
          ref={settingsDialogRef}
          role="dialog"
          aria-label="Typography & reader settings"
          tabIndex={-1}
          className="absolute right-5 top-[60px] z-30 max-h-[calc(100vh-80px)] w-[356px] overflow-y-auto rounded-2xl border border-[var(--border-strong)] bg-[var(--bg-elevated)] p-4 text-[var(--text-primary)] shadow-2xl outline-none animate-modal-enter"
        >
          {/* Pinned live chapter preview card matching Android ReaderPreviewCard */}
          <div
            dir={textDir}
            className="mb-4 rounded-xl border px-3.5 py-3 transition-colors duration-150"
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
            <p className="line-clamp-3">
              {settings.grimoireEasterEgg
                ? highlightGrimoireNode(previewSnippet, toggleGrimoireEgg, "prev")
                : previewSnippet}
            </p>
          </div>

          <div className="text-[11px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">
            Theme
          </div>
          <div className="mt-2 grid grid-cols-5 gap-1.5">
            <button
              type="button"
              onClick={() => updateSettings({ colorTheme: "" })}
              className={`flex h-9 items-center justify-center rounded-lg border border-[var(--border-strong)] bg-[var(--bg-surface)] text-[11.5px] font-medium text-[var(--text-primary)] transition-transform active:scale-95 ${
                settings.colorTheme === null ? "ring-2 ring-[var(--accent)]" : ""
              }`}
            >
              Auto
            </button>
            {(["LIGHT", "SEPIA", "DARK", "BLACK"] as ReaderColorTheme[]).map((t) => {
              const th = READER_THEMES[t];
              const active = settings.colorTheme === t;
              return (
                <button
                  key={t}
                  type="button"
                  onClick={() => updateSettings({ colorTheme: t })}
                  className={`flex h-9 items-center justify-center rounded-lg border text-[11.5px] font-medium transition-transform active:scale-95 ${
                    active ? "ring-2 ring-[var(--accent)]" : ""
                  }`}
                  style={{ backgroundColor: th.bg, color: th.fg, borderColor: th.border }}
                >
                  {t[0] + t.slice(1).toLowerCase()}
                </button>
              );
            })}
          </div>

          <div className="mt-4 text-[11px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">
            Typeface
          </div>
          <div className="mt-2 grid grid-cols-3 gap-1.5">
            {(
              [
                ["DEFAULT", "Sans"],
                ["SERIF", "Serif"],
                ["MONOSPACE", "Mono"],
              ] as [ReaderFont, string][]
            ).map(([f, label]) => (
              <button
                key={f}
                type="button"
                onClick={() => updateSettings({ font: f })}
                style={{ fontFamily: FONT_FAMILIES[f] }}
                className={`h-8 rounded-lg border text-[12.5px] font-medium transition-colors ${
                  settings.font === f
                    ? "border-[var(--accent)] bg-[var(--accent-soft)] text-[var(--accent)]"
                    : "border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:text-[var(--text-primary)]"
                }`}
              >
                {label}
              </button>
            ))}
          </div>

          <div className="mt-4 text-[11px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">
            Reading width
          </div>
          <div className="mt-2 grid grid-cols-4 gap-1.5">
            {(Object.keys(READER_WIDTH_PX) as ReaderWidthPreset[]).map((preset) => (
              <button
                key={preset}
                type="button"
                onClick={() => updateDesktopPrefs({ readerWidth: preset })}
                className={`h-8 rounded-lg border text-[11.5px] font-medium transition-colors ${
                  desktopPrefs.readerWidth === preset
                    ? "border-[var(--accent)] bg-[var(--accent-soft)] text-[var(--accent)]"
                    : "border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:text-[var(--text-primary)]"
                }`}
              >
                {READER_WIDTH_PX[preset].label}
              </button>
            ))}
          </div>

          <div className="mt-4 text-[11px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">
            Alignment (this novel)
          </div>
          <div className="mt-2 grid grid-cols-5 gap-1">
            {(
              [
                ["AUTO", "Auto", null],
                ["LEFT", "Left", AlignLeft],
                ["CENTER", "Center", AlignCenter],
                ["RIGHT", "Right", AlignRight],
                ["JUSTIFY", "Justify", AlignJustify],
              ] as const
            ).map(([a, label, Icon]) => (
              <button
                key={a}
                type="button"
                title={label}
                onClick={() => setAlignment(a)}
                className={`flex h-8 items-center justify-center rounded-lg border text-[11px] font-medium transition-colors ${
                  book.readerTextAlign === a
                    ? "border-[var(--accent)] bg-[var(--accent-soft)] text-[var(--accent)]"
                    : "border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:text-[var(--text-primary)]"
                }`}
              >
                {Icon ? <Icon className="h-3.5 w-3.5" /> : label}
              </button>
            ))}
          </div>

          <div className="mt-4 flex flex-col gap-3">
            <Stepper
              label="Font size"
              value={`${settings.fontSize}px`}
              onDec={() => updateSettings({ fontSize: Math.max(12, settings.fontSize - 1) })}
              onInc={() => updateSettings({ fontSize: Math.min(32, settings.fontSize + 1) })}
            />
            <Stepper
              label="Line height"
              value={(settings.lineHeightTimes10 / 10).toFixed(1)}
              onDec={() =>
                updateSettings({ lineHeightTimes10: Math.max(10, settings.lineHeightTimes10 - 1) })
              }
              onInc={() =>
                updateSettings({ lineHeightTimes10: Math.min(30, settings.lineHeightTimes10 + 1) })
              }
            />
            <Stepper
              label="Paragraph gap"
              value={`${settings.paragraphSpacing}px`}
              onDec={() =>
                updateSettings({ paragraphSpacing: Math.max(0, settings.paragraphSpacing - 2) })
              }
              onInc={() =>
                updateSettings({ paragraphSpacing: Math.min(32, settings.paragraphSpacing + 2) })
              }
            />
          </div>

          <div className="mt-4 border-t border-[var(--border-hairline)] pt-3">
            <div className="text-[11px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">
              Auto mark as read
            </div>
            <div className="mt-2 grid grid-cols-3 gap-1">
              {(
                [
                  ["PERCENT", `${settings.markAsReadThreshold}%`],
                  ["PARAGRAPHS_FROM_END", "Near end"],
                  ["AT_END", "At end"],
                ] as [MarkAsReadStrategy, string][]
              ).map(([s, label]) => (
                <button
                  key={s}
                  type="button"
                  onClick={() => updateSettings({ markAsReadStrategy: s })}
                  className={`h-8 rounded-lg border text-[11px] font-medium transition-colors ${
                    settings.markAsReadStrategy === s
                      ? "border-[var(--accent)] bg-[var(--accent-soft)] text-[var(--accent)]"
                      : "border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)]"
                  }`}
                >
                  {label}
                </button>
              ))}
            </div>
          </div>

          {settings.markAsReadStrategy === "PERCENT" && (
            <div className="mt-2.5">
              <Stepper
                label="Read threshold"
                value={`${settings.markAsReadThreshold}%`}
                onDec={() =>
                  updateSettings({ markAsReadThreshold: Math.max(50, settings.markAsReadThreshold - 5) })
                }
                onInc={() =>
                  updateSettings({ markAsReadThreshold: Math.min(100, settings.markAsReadThreshold + 5) })
                }
              />
            </div>
          )}

          {settings.markAsReadStrategy === "PARAGRAPHS_FROM_END" && (
            <div className="mt-2.5">
              <Stepper
                label="Paragraphs from end"
                value={String(settings.markAsReadParagraphsFromEnd)}
                onDec={() =>
                  updateSettings({
                    markAsReadParagraphsFromEnd: Math.max(0, settings.markAsReadParagraphsFromEnd - 1),
                  })
                }
                onInc={() =>
                  updateSettings({
                    markAsReadParagraphsFromEnd: Math.min(20, settings.markAsReadParagraphsFromEnd + 1),
                  })
                }
              />
            </div>
          )}

          <div className="mt-3.5 flex flex-col gap-2 border-t border-[var(--border-hairline)] pt-3 text-[12px] text-[var(--text-secondary)]">
            <label className="flex cursor-pointer items-center gap-2">
              <input
                type="checkbox"
                checked={settings.hideInlineImages}
                className="accent-[var(--accent)]"
                onChange={(e) => {
                  setRevealedImages(new Set());
                  updateSettings({ hideInlineImages: e.target.checked });
                }}
              />
              Hide chapter images (privacy)
            </label>
            <label className="flex cursor-pointer items-center gap-2">
              <input
                type="checkbox"
                checked={settings.grimoireEasterEgg}
                className="accent-[var(--accent)]"
                onChange={(e) => updateSettings({ grimoireEasterEgg: e.target.checked })}
              />
              <Sparkles className="h-3.5 w-3.5 text-[var(--accent)]" />
              Grimoire word shimmer
            </label>
            <div className="mt-0.5 flex items-center justify-between">
              <label className="flex cursor-pointer items-center gap-2">
                <input
                  type="checkbox"
                  checked={settings.showChapterPercent}
                  onChange={(e) => updateSettings({ showChapterPercent: e.target.checked })}
                  className="accent-[var(--accent)]"
                />
                Chapter %
              </label>
              <label className="flex cursor-pointer items-center gap-2">
                <input
                  type="checkbox"
                  checked={settings.showBookPercent}
                  onChange={(e) => updateSettings({ showBookPercent: e.target.checked })}
                  className="accent-[var(--accent)]"
                />
                Book %
              </label>
            </div>
          </div>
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
                            Reveal illustration
                          </button>
                        ) : (
                          src && (
                            <button
                              type="button"
                              aria-label="View illustration full size"
                              onClick={(e) => {
                                e.stopPropagation();
                                setLightboxImage({ src, alt: chapter.name });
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
                  const isTtsActive = activeTtsOrdinal === page.ordinal;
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
                Previous
              </button>
              {!nextChapter && (
                <span className="text-[12.5px]" style={{ color: palette.muted }}>
                  End of available chapters
                </span>
              )}
              <button
                type="button"
                disabled={!nextChapter || state.busy}
                onClick={() => navigateChapter("readNext")}
                className="inline-flex h-10 items-center gap-2 rounded-full bg-[var(--accent)] px-5 text-[13px] font-medium text-[var(--accent-fg)] transition-opacity hover:opacity-90 disabled:opacity-30"
              >
                Next chapter
                <ChevronRight className="h-4 w-4" />
              </button>
            </div>
        </article>
      </div>

      {/* Floating native Text-to-Speech (TTS) audio player bar */}
      {ttsOpen && ttsSupported && (
        <div
          role="region"
          aria-label="Read aloud controls"
          className="fixed bottom-5 left-1/2 z-30 flex -translate-x-1/2 flex-wrap items-center gap-2 rounded-2xl border border-[var(--border-strong)] bg-[var(--bg-elevated)] px-3.5 py-2 text-[12px] text-[var(--text-primary)] shadow-2xl animate-modal-enter"
        >
          <Headphones className="h-4 w-4 shrink-0 text-[var(--accent)]" />
          <div className="flex items-center gap-1">
            <button
              type="button"
              disabled={ttsIdx <= 0 || ttsParagraphs.length === 0}
              aria-label="Previous paragraph"
              title="Previous paragraph"
              onClick={() => speakParagraphAt(Math.max(0, ttsIdx - 1))}
              className="flex h-7 w-7 items-center justify-center rounded-full text-[var(--text-secondary)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)] disabled:opacity-30"
            >
              <SkipBack className="h-3.5 w-3.5" />
            </button>
            <button
              type="button"
              disabled={ttsParagraphs.length === 0}
              aria-label={ttsPlaying ? "Pause reading aloud" : ttsPaused ? "Resume reading aloud" : "Start reading aloud"}
              title={ttsPlaying ? "Pause" : ttsPaused ? "Resume" : "Play"}
              onClick={() => {
                if (ttsPlaying) {
                  pauseTts();
                } else {
                  resumeOrPlayTts();
                }
              }}
              className="flex h-8 w-8 items-center justify-center rounded-full bg-[var(--accent)] text-[var(--accent-fg)] transition-opacity hover:opacity-90 disabled:opacity-40"
            >
              {ttsPlaying ? <Pause className="h-3.5 w-3.5" /> : <Play className="h-3.5 w-3.5 fill-current pl-0.5" />}
            </button>
            <button
              type="button"
              disabled={ttsIdx + 1 >= ttsParagraphs.length}
              aria-label="Next paragraph"
              title="Next paragraph"
              onClick={() => speakParagraphAt(Math.min(ttsParagraphs.length - 1, ttsIdx + 1))}
              className="flex h-7 w-7 items-center justify-center rounded-full text-[var(--text-secondary)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)] disabled:opacity-30"
            >
              <SkipForward className="h-3.5 w-3.5" />
            </button>
            <button
              type="button"
              disabled={!ttsPlaying && !ttsPaused}
              aria-label="Stop reading aloud"
              title="Stop"
              onClick={() => {
                stopTts();
                setTtsIdx(0);
              }}
              className="flex h-7 w-7 items-center justify-center rounded-full text-[var(--text-muted)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)] disabled:opacity-30"
            >
              <Square className="h-3 w-3 fill-current" />
            </button>
          </div>

          <span className="text-[11.5px] tabular-nums text-[var(--text-secondary)]">
            {ttsParagraphs.length > 0 ? `¶ ${ttsIdx + 1} / ${ttsParagraphs.length}` : "No text"}
          </span>

          <select
            aria-label="Speech speed"
            value={desktopPrefs.ttsRate}
            onChange={(e) => {
              const rate = Number(e.target.value);
              updateDesktopPrefs({ ttsRate: rate });
              if (ttsPlaying) {
                speakParagraphAt(ttsIdx, rate, desktopPrefs.ttsVoiceUri);
              } else if (ttsPaused) {
                stopTts();
              }
            }}
            className="h-7 rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-2 text-[11.5px] tabular-nums text-[var(--text-primary)] focus:border-[var(--accent)] focus:outline-none"
          >
            {TTS_RATES.map((r) => (
              <option key={r} value={r} className="bg-[var(--bg-canvas)]">
                {r}×
              </option>
            ))}
          </select>

          {ttsVoices.length > 0 && (
            <select
              aria-label="Speech voice"
              value={desktopPrefs.ttsVoiceUri}
              onChange={(e) => {
                const uri = e.target.value;
                updateDesktopPrefs({ ttsVoiceUri: uri });
                if (ttsPlaying) {
                  speakParagraphAt(ttsIdx, desktopPrefs.ttsRate, uri);
                } else if (ttsPaused) {
                  stopTts();
                }
              }}
              className="h-7 max-w-[170px] truncate rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-2 text-[11.5px] text-[var(--text-primary)] focus:border-[var(--accent)] focus:outline-none"
            >
              <option value="" className="bg-[var(--bg-canvas)]">System voice</option>
              {ttsVoices.map((v) => (
                <option key={v.voiceURI} value={v.voiceURI} className="bg-[var(--bg-canvas)]">
                  {v.name} ({v.lang})
                </option>
              ))}
            </select>
          )}

          <button
            type="button"
            aria-label="Close read aloud"
            title="Close (R)"
            onClick={() => {
              stopTts();
              setTtsOpen(false);
            }}
            className="flex h-6 w-6 items-center justify-center rounded-full text-[var(--text-muted)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)]"
          >
            <X className="h-3.5 w-3.5" />
          </button>
        </div>
      )}

      {lightboxImage && (
        <ImageLightbox
          src={lightboxImage.src}
          alt={lightboxImage.alt}
          onClose={() => setLightboxImage(null)}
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
      aria-label="Chapters"
      tabIndex={-1}
      className="absolute bottom-0 right-0 top-[52px] z-30 flex w-[348px] max-w-full flex-col border-l border-[var(--border-strong)] bg-[var(--bg-elevated)] text-[var(--text-primary)] shadow-2xl outline-none animate-modal-enter"
    >
      <div className="flex items-center justify-between border-b border-[var(--border-hairline)] px-4 py-3">
        <div>
          <div className="text-[13.5px] font-semibold">Chapters</div>
          <div className="text-[11px] tabular-nums text-[var(--text-muted)]">
            {chapters.length} chapters · {readCount} read
          </div>
        </div>
        <button
          type="button"
          aria-label="Close chapters"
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
            placeholder="Filter chapters…"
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

function Stepper({
  label,
  value,
  onDec,
  onInc,
}: {
  label: string;
  value: string;
  onDec: () => void;
  onInc: () => void;
}) {
  return (
    <div className="flex items-center justify-between">
      <span className="text-[12.5px] text-[var(--text-secondary)]">{label}</span>
      <div className="flex items-center gap-2">
        <button
          type="button"
          aria-label={`Decrease ${label}`}
          onClick={onDec}
          className="flex h-7 w-7 items-center justify-center rounded-md border border-[var(--border-hairline)] bg-[var(--bg-surface)] transition-colors hover:bg-[var(--bg-surface-hover)]"
        >
          <Minus className="h-3 w-3" />
        </button>
        <span className="w-12 text-center text-[12.5px] font-medium tabular-nums">{value}</span>
        <button
          type="button"
          aria-label={`Increase ${label}`}
          onClick={onInc}
          className="flex h-7 w-7 items-center justify-center rounded-md border border-[var(--border-hairline)] bg-[var(--bg-surface)] transition-colors hover:bg-[var(--bg-surface-hover)]"
        >
          <Plus className="h-3 w-3" />
        </button>
      </div>
    </div>
  );
}
