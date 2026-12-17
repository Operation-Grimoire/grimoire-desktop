import { useEffect, useRef, useState } from "react";
import { useI18n } from "../i18n";
import { speechError } from "../utils/cloudSpeech";
import { useDesktopPrefs } from "../utils/desktopPrefs";
import { readAloud, refreshVoices, speechRpc } from "../utils/readAloudRuntime";
import { CLOUD_MODELS, type EnginePrefs } from "../utils/readAloudVoices";
import { OptionSelect } from "./OptionSelect";
import { Button } from "./ui/button";

export function SpeechSelect({ model = false }: { model?: boolean }) {
  const { t } = useI18n();
  const [prefs, update] = useDesktopPrefs();
  const label = model ? t("readAloud.model") : t("readAloud.engine");
  return (
    <div className="flex items-center justify-between gap-2 px-4 py-3 text-body font-medium">
      <span>{label}</span>
      <OptionSelect
        label={label}
        className="w-[150px]"
        value={model ? prefs.cloudModel : prefs.ttsEngine}
        options={model ? Object.entries(CLOUD_MODELS).map(([value, label]) => ({ value, label })) : [
          { value: "system", label: t("theme.system") },
          { value: "elevenLabs", label: "ElevenLabs" },
        ]}
        onChange={value => update(model
          ? { cloudModel: value as EnginePrefs["cloudModel"] }
          : { ttsEngine: value as EnginePrefs["ttsEngine"] })}
      />
    </div>
  );
}

/** The draft lives only in the password field. The daemon never returns the stored key. */
export function SpeechKey() {
  const { t } = useI18n();
  const input = useRef<HTMLInputElement>(null);
  const [saved, setSaved] = useState(false);
  const [busy, setBusy] = useState(true);
  const [edited, setEdited] = useState(false);
  const [status, setStatus] = useState("");
  useEffect(() => {
    let mounted = true;
    void speechRpc("elevenLabsStatus").then(reply => {
      if (!mounted) return;
      setSaved(!!reply.hasElevenLabsApiKey);
      if (reply.error) setStatus(reply.error);
      setBusy(false);
    });
    return () => { mounted = false; };
  }, []);

  async function run(method: "elevenLabsSet" | "elevenLabsTest" | "elevenLabsClear") {
    const field = input.current;
    if (!field || busy) return;
    setBusy(true);
    setStatus("");
    if (method !== "elevenLabsTest") readAloud?.stop();
    const pending = speechRpc(method, method === "elevenLabsSet" ? { key: field.value.trim() } : {});
    field.value = "";
    setEdited(false);
    const reply = await pending;
    if (reply.error) setStatus(reply.error);
    else {
      if (method === "elevenLabsTest") setStatus("verified");
      else setSaved(!!reply.hasElevenLabsApiKey);
      refreshVoices(reply);
    }
    setBusy(false);
  }

  return (
    <div className="space-y-2 px-4 py-3">
      <div className="flex items-center justify-between gap-2 text-body font-medium">
        <label htmlFor="speech-key">{t("readAloud.apiKey")}</label>
        <span role="status" className="text-meta text-muted-foreground">
          {busy ? t("common.loading") : status === "verified" ? t("readAloud.verified")
            : status ? speechError(status) : saved ? t("sourceSettings.saved") : ""}
        </span>
      </div>
      <div className="flex flex-wrap items-center gap-2">
        <input id="speech-key" ref={input} type="password" autoComplete="off" spellCheck={false}
          className="h-8 min-w-24 flex-1 rounded-control border border-border bg-background px-3 text-body"
          maxLength={512} disabled={busy} placeholder={saved ? "••••••••" : ""}
          onChange={e => setEdited(!!e.target.value.trim())} />
        <Button variant="primary" disabled={busy || !edited} onClick={() => run("elevenLabsSet")}>{t("common.save")}</Button>
        <Button disabled={busy || !saved || edited} onClick={() => run("elevenLabsTest")}>{t("readAloud.test")}</Button>
        <Button variant="ghost" disabled={busy || !saved} onClick={() => run("elevenLabsClear")}>{t("common.remove")}</Button>
      </div>
    </div>
  );
}
