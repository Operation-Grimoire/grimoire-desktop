import { useEffect, useRef, useState } from "react";
import { Headphones, Minus, Pause, Play, Plus, SkipBack, SkipForward, SlidersHorizontal, Square, Volume2, X } from "lucide-react";
import { useDesktopPrefs } from "../utils/desktopPrefs";
import { readAloud, toggleVoicePreview, useReadAloud, useSpeechVoices } from "../utils/readAloudRuntime";
import { clampPitch, TTS_PITCH, TTS_RATES, voicePatch } from "../utils/readAloudVoices";
import { ToggleSwitch } from "./ToggleSwitch";
import { useToast } from "./Toast";
import { VoiceSelect } from "./VoiceSelect";

const iconButton =
  "flex h-7 w-7 items-center justify-center rounded-full text-[var(--text-secondary)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)] disabled:opacity-30";

/** Floating read-aloud player. App renders it, so it stays up while the next chapter loads. */
export function ReadAloudBar({ lang }: { lang: string }) {
  const snapshot = useReadAloud();
  const voices = useSpeechVoices();
  const [prefs, updatePrefs] = useDesktopPrefs();
  const { showToast } = useToast();
  const [showOptions, setShowOptions] = useState(false);
  const barRef = useRef<HTMLDivElement>(null);
  const optionsRef = useRef<HTMLDivElement>(null);
  const optionsButtonRef = useRef<HTMLButtonElement>(null);

  const open = Boolean(snapshot?.open);
  const error = snapshot?.error ?? null;
  const shownError = useRef(error?.id ?? 0);

  useEffect(() => {
    if (!error || error.id === shownError.current) return;
    shownError.current = error.id;
    showToast(error.message, "error");
  }, [error, showToast]);

  useEffect(() => {
    if (!open) setShowOptions(false);
  }, [open]);

  useEffect(() => {
    if (!showOptions) return;
    optionsRef.current?.focus();
    const onPointerDown = (e: PointerEvent) => {
      if (!barRef.current?.contains(e.target as Node)) setShowOptions(false);
    };
    // Capture: the reader and the app would otherwise take Escape as "go back".
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key !== "Escape") return;
      e.preventDefault();
      e.stopImmediatePropagation();
      setShowOptions(false);
      optionsButtonRef.current?.focus();
    };
    window.addEventListener("pointerdown", onPointerDown);
    window.addEventListener("keydown", onKeyDown, true);
    return () => {
      window.removeEventListener("pointerdown", onPointerDown);
      window.removeEventListener("keydown", onKeyDown, true);
    };
  }, [showOptions]);

  if (!readAloud || !snapshot?.open) return null;
  const controller = readAloud;
  const { phase, index, chapter, previewKey } = snapshot;
  const count = chapter?.utterances.length ?? 0;
  const loading = phase === "loading" || !chapter;
  const active = phase === "playing" || phase === "loading";
  const previewing = previewKey === "reader";

  return (
    <div
      ref={barRef}
      role="region"
      aria-label="Read aloud controls"
      className="fixed bottom-5 left-1/2 z-30 flex -translate-x-1/2 items-center gap-2 rounded-2xl border border-[var(--border-strong)] bg-[var(--bg-elevated)] px-3.5 py-2 text-[12px] text-[var(--text-primary)] shadow-2xl animate-modal-enter"
    >
      {showOptions && (
        <div
          ref={optionsRef}
          role="dialog"
          aria-label="Read aloud options"
          tabIndex={-1}
          className="absolute bottom-[calc(100%+8px)] right-0 flex w-[290px] flex-col gap-3 rounded-2xl border border-[var(--border-strong)] bg-[var(--bg-elevated)] p-4 shadow-2xl outline-none"
        >
          <PitchStepper value={prefs.ttsPitch} onChange={(ttsPitch) => updatePrefs({ ttsPitch })} />
          <div className="flex items-center justify-between gap-3">
            <span className="text-[12.5px] text-[var(--text-secondary)]">Auto-advance to next chapter</span>
            <ToggleSwitch
              label="Auto-advance to next chapter"
              checked={prefs.ttsAutoAdvance}
              onChange={(ttsAutoAdvance) => updatePrefs({ ttsAutoAdvance })}
            />
          </div>
          <PreviewButton active={previewing} onClick={() => toggleVoicePreview("reader", lang)} />
        </div>
      )}

      <Headphones className="h-4 w-4 shrink-0 text-[var(--accent)]" />
      <div className="flex items-center gap-1">
        <button
          type="button"
          disabled={loading || index <= 0}
          aria-label="Previous paragraph"
          title="Previous paragraph (,)"
          onClick={() => controller.step(-1)}
          className={iconButton}
        >
          <SkipBack className="h-3.5 w-3.5" />
        </button>
        <button
          type="button"
          disabled={!loading && count === 0}
          aria-label={active ? "Pause reading aloud" : phase === "paused" ? "Resume reading aloud" : "Start reading aloud"}
          title={`${active ? "Pause" : phase === "paused" ? "Resume" : "Play"} (P)`}
          onClick={() => controller.toggle()}
          className="flex h-8 w-8 items-center justify-center rounded-full bg-[var(--accent)] text-[var(--accent-fg)] transition-opacity hover:opacity-90 disabled:opacity-40"
        >
          {active ? <Pause className="h-3.5 w-3.5" /> : <Play className="h-3.5 w-3.5 fill-current pl-0.5" />}
        </button>
        <button
          type="button"
          disabled={loading || index + 1 >= count}
          aria-label="Next paragraph"
          title="Next paragraph (.)"
          onClick={() => controller.step(1)}
          className={iconButton}
        >
          <SkipForward className="h-3.5 w-3.5" />
        </button>
        <button
          type="button"
          disabled={phase === "idle"}
          aria-label="Stop reading aloud"
          title="Stop"
          onClick={() => controller.stop()}
          className={iconButton}
        >
          <Square className="h-3 w-3 fill-current" />
        </button>
      </div>

      <span role="status" className="whitespace-nowrap text-[11.5px] tabular-nums text-[var(--text-secondary)]">
        {loading ? "Loading…" : count > 0 ? `¶ ${index + 1} / ${count}` : "No text"}
      </span>

      <select
        aria-label="Speech speed"
        value={prefs.ttsRate}
        onChange={(e) => updatePrefs({ ttsRate: Number(e.target.value) })}
        className="h-7 rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-2 text-[11.5px] tabular-nums text-[var(--text-primary)] focus:border-[var(--accent)] focus:outline-none"
      >
        {TTS_RATES.map((r) => (
          <option key={r} value={r} className="bg-[var(--bg-canvas)]">
            {r}×
          </option>
        ))}
      </select>

      {voices.length > 0 && (
        <VoiceSelect
          label="Speech voice"
          voices={voices}
          lang={lang}
          prefs={prefs}
          onSelect={(uri) => updatePrefs(voicePatch(lang, uri, prefs))}
          className="h-7 max-w-[170px] text-[11.5px]"
        />
      )}

      <button
        ref={optionsButtonRef}
        type="button"
        aria-label="Read aloud options"
        title="Pitch, auto-advance and voice preview"
        aria-expanded={showOptions}
        onClick={() => setShowOptions((v) => !v)}
        className={showOptions ? `${iconButton} bg-[var(--accent-soft)] text-[var(--accent)]` : iconButton}
      >
        <SlidersHorizontal className="h-3.5 w-3.5" />
      </button>

      <button
        type="button"
        aria-label="Close read aloud"
        title="Close (R)"
        onClick={() => controller.close()}
        className="flex h-6 w-6 shrink-0 items-center justify-center rounded-full text-[var(--text-muted)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)]"
      >
        <X className="h-3.5 w-3.5" />
      </button>
    </div>
  );
}

function PitchStepper({ value, onChange }: { value: number; onChange: (pitch: number) => void }) {
  const button =
    "flex h-7 w-7 items-center justify-center rounded-md border border-[var(--border-hairline)] bg-[var(--bg-surface)] transition-colors hover:bg-[var(--bg-surface-hover)] disabled:opacity-30";
  return (
    <div className="flex items-center justify-between">
      <span className="text-[12.5px] text-[var(--text-secondary)]">Pitch</span>
      <PitchControls value={value} onChange={onChange} buttonClass={button} />
    </div>
  );
}

export function PitchControls({
  value,
  onChange,
  buttonClass,
}: {
  value: number;
  onChange: (pitch: number) => void;
  buttonClass: string;
}) {
  return (
    <div className="flex items-center gap-1.5">
      <button
        type="button"
        aria-label="Decrease pitch"
        disabled={value <= TTS_PITCH.min}
        onClick={() => onChange(clampPitch(value - TTS_PITCH.step))}
        className={buttonClass}
      >
        <Minus className="h-3 w-3" />
      </button>
      <span className="w-12 text-center text-[12.5px] font-medium tabular-nums">{value.toFixed(2)}×</span>
      <button
        type="button"
        aria-label="Increase pitch"
        disabled={value >= TTS_PITCH.max}
        onClick={() => onChange(clampPitch(value + TTS_PITCH.step))}
        className={buttonClass}
      >
        <Plus className="h-3 w-3" />
      </button>
    </div>
  );
}

export function PreviewButton({ active, onClick, name }: { active: boolean; onClick: () => void; name?: string }) {
  const text = active ? "Stop preview" : "Preview voice";
  return (
    <button
      type="button"
      onClick={onClick}
      aria-label={name ? `${text}: ${name}` : undefined}
      className="inline-flex h-8 shrink-0 items-center justify-center gap-1.5 rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-3 text-[12px] font-medium text-[var(--text-primary)] transition-colors hover:bg-[var(--bg-surface-hover)]"
    >
      {active ? <Square className="h-3 w-3 fill-current" /> : <Volume2 className="h-3.5 w-3.5" />}
      {text}
    </button>
  );
}
