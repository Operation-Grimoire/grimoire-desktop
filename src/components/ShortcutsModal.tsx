import { useI18n } from "../i18n";
import { ModalDialog } from "./ModalDialog";

const IS_MAC =
  typeof navigator !== "undefined" && /Mac|iPhone|iPad|iPod/i.test(navigator.platform || navigator.userAgent);
const MOD_KEY = IS_MAC ? "Cmd" : "Ctrl";

export function ShortcutsModal({
  hasDownloads,
  onClose,
}: {
  hasDownloads: boolean;
  onClose: () => void;
}) {
  const { t } = useI18n();
  const groups: { title: string; items: { keys: string[]; label: string }[] }[] = [
    {
      title: t("shortcuts.navigation"),
      items: [
        { keys: [MOD_KEY, hasDownloads ? "1–7" : "1–6"], label: t("shortcuts.switchSections") },
        { keys: ["Esc"], label: t("shortcuts.closeOrBack") },
        {
          keys: IS_MAC ? ["Cmd", "["] : ["Alt", "←"],
          label: IS_MAC ? t("shortcuts.backMac") : t("shortcuts.back"),
        },
        { keys: [MOD_KEY, "F"], label: t("shortcuts.focusSearch") },
        { keys: ["F11"], label: t("shortcuts.fullscreen") },
        { keys: ["?"], label: t("shortcuts.toggleHelp") },
      ],
    },
    {
      title: t("shortcuts.reader"),
      items: [
        { keys: ["←", "→"], label: t("shortcuts.prevNextChapter") },
        { keys: [MOD_KEY, "F"], label: t("shortcuts.findInChapter") },
        { keys: ["R"], label: t("shortcuts.toggleReadAloud") },
        { keys: ["P"], label: t("shortcuts.playPause") },
        { keys: [",", "."], label: t("shortcuts.prevNextParagraph") },
        { keys: ["C"], label: t("shortcuts.chaptersDrawer") },
        { keys: ["T"], label: t("shortcuts.readerSettings") },
        { keys: ["M"], label: t("shortcuts.distractionFree") },
        { keys: ["J", "K"], label: t("shortcuts.scroll") },
      ],
    },
  ];

  return (
    <ModalDialog
      title={t("shortcuts.title")}

      onClose={onClose}
      widthClass="w-[460px] max-w-[calc(100vw-32px)]"
    >
      <div className="flex flex-col gap-5">
        {groups.map((group) => (
          <section key={group.title}>
            <h4 className="mb-2 text-[11px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">
              {group.title}
            </h4>
            <div className="divide-y divide-[var(--border-hairline)] rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/50">
              {group.items.map((item) => (
                <div
                  key={item.label}
                  className="flex items-center justify-between gap-4 px-3.5 py-2.5 text-[12.5px]"
                >
                  <span className="text-[var(--text-secondary)]">{item.label}</span>
                  <span className="flex shrink-0 items-center gap-1">
                    {item.keys.map((k) => (
                      <kbd
                        key={k}
                        className="rounded-md border border-[var(--border-strong)] bg-[var(--bg-elevated)] px-1.5 py-0.5 font-mono text-[11px] font-medium text-[var(--text-primary)]"
                      >
                        {k}
                      </kbd>
                    ))}
                  </span>
                </div>
              ))}
            </div>
          </section>
        ))}
      </div>
    </ModalDialog>
  );
}
