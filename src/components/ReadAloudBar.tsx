import { speechError } from "../utils/cloudSpeech";
import { SpeechSelect } from "./SpeechControls";
import { useEffect, useRef, useState, type ReactNode } from "react";
import { Headphones, Minus, Pause, Play, Plus, Settings2, SkipBack, SkipForward, Square, Volume2, X } from "lucide-react";
import { useDesktopPrefs } from "../utils/desktopPrefs";
import { readAloud, toggleVoicePreview, useReadAloud, useSpeechVoices } from "../utils/readAloudRuntime";
import { clampPitch, TTS_PITCH, CLOUD_RATES, TTS_RATES, voicePatch } from "../utils/readAloudVoices";
import { ToggleSwitch } from "./ToggleSwitch";
import { useToast } from "./Toast";
import { VoiceSelect } from "./VoiceSelect";
import { IconButton } from "@/components/ui/icon-button";
import { Popover, PopoverContent, PopoverTrigger } from "@/components/ui/popover";
import { Slider } from "@/components/ui/slider";
import { Tooltip, TooltipContent, TooltipTrigger } from "@/components/ui/tooltip";
import { cn } from "@/lib/utils";
import { useI18n } from "../i18n";

const RATE_MIN = TTS_RATES[0];
const RATE_MAX = TTS_RATES[TTS_RATES.length - 1];

/** Floating read-aloud player. App renders it, so it stays up while the next chapter loads. */
export function ReadAloudBar({ lang }: { lang: string }) {
  const { t } = useI18n();
  const snapshot = useReadAloud();
  const [prefs, updatePrefs] = useDesktopPrefs();
  const cloud = prefs.ttsEngine === "elevenLabs";
  const { voices = [], error: voiceError } = useSpeechVoices(cloud, !!snapshot?.open);

  const { showToast } = useToast();
  const [draftRate, setDraftRate] = useState<number | null>(null);
  const [showOptions, setShowOptions] = useState(false);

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

  useEffect(() => { setDraftRate(null); }, [showOptions, cloud]);

  if (!readAloud || !snapshot?.open) return null;
  const controller = readAloud;
  const { phase, index, chapter, previewKey } = snapshot;
  const count = chapter?.utterances.length ?? 0;
  const loading = phase === "loading" || !chapter;
  const active = phase === "playing" || phase === "loading";
  const previewing = previewKey === "reader";
  const rate = cloud ? draftRate ?? prefs.cloudRate : Math.min(RATE_MAX, Math.max(RATE_MIN, prefs.ttsRate));

  return (
    <div
      role="region"
      aria-label={t("readAloud.controls")}
      className="fixed bottom-5 start-1/2 z-30 flex -translate-x-1/2 items-center gap-2 rounded-dialog border border-border-strong bg-popover py-1.5 ps-3.5 pe-2 text-meta text-popover-foreground shadow-popover animate-pop-in rtl:translate-x-1/2"
    >
      <Headphones className="size-4 shrink-0 text-accent" />
      <div className="flex items-center gap-0.5">
        <IconButton
          size="sm"
          side="top"
          disabled={loading || index <= 0}
          label={t("readAloud.previousParagraph")}
          tooltip={t("readAloud.previousParagraphKey")}
          onClick={() => controller.step(-1)}
          className="rounded-full"
        >
          <SkipBack className="rtl:-scale-x-100" />
        </IconButton>
        <Tooltip>
          <TooltipTrigger asChild>
            <button
              type="button"
              disabled={!loading && count === 0}
              aria-label={active ? t("readAloud.pause") : phase === "paused" ? t("readAloud.resume") : t("readAloud.start")}
              onClick={() => controller.toggle()}
              className="flex size-8 items-center justify-center rounded-full bg-primary text-primary-foreground transition-opacity hover:opacity-90 disabled:opacity-40"
            >
              {active ? <Pause className="size-3.5" /> : <Play className="size-3.5 fill-current ps-0.5" />}
            </button>
          </TooltipTrigger>
          <TooltipContent side="top">
            {active ? t("readAloud.pauseKey") : phase === "paused" ? t("readAloud.resumeKey") : t("readAloud.playKey")}
          </TooltipContent>
        </Tooltip>
        <IconButton
          size="sm"
          side="top"
          disabled={loading || index + 1 >= count}
          label={t("readAloud.nextParagraph")}
          tooltip={t("readAloud.nextParagraphKey")}
          onClick={() => controller.step(1)}
          className="rounded-full"
        >
          <SkipForward className="rtl:-scale-x-100" />
        </IconButton>
        <IconButton
          size="sm"
          side="top"
          disabled={phase === "idle"}
          label={t("readAloud.stopAria")}
          tooltip={t("readAloud.stop")}
          onClick={() => controller.stop()}
          className="rounded-full"
        >
          <Square className="size-3 fill-current" />
        </IconButton>
      </div>

      <span role="status" className="whitespace-nowrap text-caption tabular-nums text-muted-foreground">
        {loading ? t("common.loading") : count > 0 ? t("readAloud.paragraphProgress", { current: index + 1, total: count }) : t("readAloud.noText")}
      </span>

      {voices.length > 0 && (
        <VoiceSelect
          label={t("readAloud.voice")}
          voices={voices}
          lang={lang}
          prefs={prefs}
          onSelect={(uri) => updatePrefs(voicePatch(lang, uri, prefs))}
          className="max-w-[170px]"
        />
      )}

      <Popover open={showOptions} onOpenChange={setShowOptions}>
        <Tooltip>
          <TooltipTrigger asChild>
            <PopoverTrigger asChild>
              <button
                type="button"
                aria-label={t("readAloud.options")}
                className={cn(
                  "flex size-7 items-center justify-center rounded-full text-muted-foreground transition-colors hover:bg-highlight hover:text-foreground",
                  showOptions && "bg-accent-soft text-accent hover:bg-accent-soft hover:text-accent",
                )}
              >
                <Settings2 className="size-3.5" />
              </button>
            </PopoverTrigger>
          </TooltipTrigger>
          <TooltipContent side="top">{t("readAloud.optionsHint")}</TooltipContent>
        </Tooltip>
        <PopoverContent
          side="top"
          align="end"
          sideOffset={10}
          aria-label={t("readAloud.options")}
          className="flex max-h-[var(--radix-popover-content-available-height)] w-[300px] flex-col gap-4 overflow-y-auto p-4"
        >
          <div className="-mx-4 -my-2">
            <SpeechSelect />
            {cloud && <SpeechSelect model />}
          </div>
          {cloud && <p className="text-caption text-muted-foreground">{t("readAloud.cloudSummary")}</p>}
          {voiceError && <p className="text-meta text-muted-foreground">{speechError(voiceError)}</p>}
          <SliderRow
            label={t("readAloud.speed")}
            value={`${rate.toFixed(2)}×`}
            slider={
              <Slider
                aria-label={t("readAloud.speed")}
                min={cloud ? CLOUD_RATES[0] : RATE_MIN}
                max={cloud ? CLOUD_RATES[CLOUD_RATES.length - 1] : RATE_MAX}
                step={cloud ? 0.05 : 0.25}
                value={[rate]}
                onValueChange={([ttsRate]) => cloud ? setDraftRate(ttsRate) : updatePrefs({ ttsRate })}
                // Only the final speed should trigger a billable synthesis.
                onValueCommit={([cloudRate]) => {
                  setDraftRate(null);
                  if (cloud) updatePrefs({ cloudRate });
                }}
              />
            }
          />
          {!cloud && <SliderRow
            label={t("readAloud.pitch")}
            value={`${prefs.ttsPitch.toFixed(2)}×`}
            slider={
              <Slider
                aria-label={t("readAloud.pitch")}
                min={TTS_PITCH.min}
                max={TTS_PITCH.max}
                step={TTS_PITCH.step}
                value={[prefs.ttsPitch]}
                onValueChange={([pitch]) => updatePrefs({ ttsPitch: clampPitch(pitch) })}
              />
            }
          />}
          <div className="flex items-center justify-between gap-3">
            <span className="text-meta text-muted-foreground">{t("readAloud.autoAdvance")}</span>
            <ToggleSwitch
              label={t("readAloud.autoAdvance")}
              checked={prefs.ttsAutoAdvance}
              onChange={(ttsAutoAdvance) => updatePrefs({ ttsAutoAdvance })}
            />
          </div>
          <PreviewButton active={previewing} onClick={() => toggleVoicePreview("reader", lang)} />
        </PopoverContent>
      </Popover>

      <IconButton
        size="sm"
        side="top"
        label={t("readAloud.close")}
        tooltip={t("readAloud.closeKey")}
        onClick={() => controller.close()}
        className="rounded-full text-faint"
      >
        <X />
      </IconButton>
    </div>
  );
}

function SliderRow({ label, value, slider }: { label: string; value: string; slider: ReactNode }) {
  return (
    <div className="flex flex-col gap-2">
      <div className="flex items-center justify-between text-meta">
        <span className="text-muted-foreground">{label}</span>
        <span className="font-medium tabular-nums text-foreground">{value}</span>
      </div>
      {slider}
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
  const { t } = useI18n();
  return (
    <div className="flex items-center gap-1.5">
      <button
        type="button"
        aria-label={t("readAloud.decreasePitch")}
        disabled={value <= TTS_PITCH.min}
        onClick={() => onChange(clampPitch(value - TTS_PITCH.step))}
        className={buttonClass}
      >
        <Minus className="h-3 w-3" />
      </button>
      <span className="w-12 text-center text-[12.5px] font-medium tabular-nums">{value.toFixed(2)}×</span>
      <button
        type="button"
        aria-label={t("readAloud.increasePitch")}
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
  const { t } = useI18n();
  const text = active ? t("readAloud.stopPreview") : t("readAloud.previewVoice");
  return (
    <button
      type="button"
      onClick={onClick}
      aria-label={name ? t("readAloud.namedAction", { action: text, name }) : undefined}

      className="inline-flex h-8 shrink-0 items-center justify-center gap-1.5 rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-3 text-[12px] font-medium text-[var(--text-primary)] transition-colors hover:bg-[var(--bg-surface-hover)]"
    >
      {active ? <Square className="h-3 w-3 fill-current" /> : <Volume2 className="h-3.5 w-3.5" />}
      {text}
    </button>
  );
}
