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
  const groups: { title: string; items: { keys: string[]; label: string }[] }[] = [
    {
      title: "Navigation",
      items: [
        { keys: [MOD_KEY, hasDownloads ? "1–7" : "1–6"], label: "Switch sidebar sections" },
        { keys: ["Esc"], label: "Close dialog or go back" },
        {
          keys: IS_MAC ? ["Cmd", "["] : ["Alt", "←"],
          label: IS_MAC
            ? "Go back (also Option+← or Mouse Back)"
            : "Go back (also Mouse Back button)",
        },
        { keys: [MOD_KEY, "F"], label: "Focus search in current view (or /)" },
        { keys: ["F11"], label: "Toggle fullscreen window" },
        { keys: ["?"], label: "Show or hide keyboard shortcuts" },
      ],
    },
    {
      title: "Reader",
      items: [
        { keys: ["←", "→"], label: "Previous / next chapter" },
        { keys: [MOD_KEY, "F"], label: "Find in chapter" },
        { keys: ["R"], label: "Toggle read-aloud controls" },
        { keys: ["P"], label: "Play / pause read-aloud (controls open)" },
        { keys: [",", "."], label: "Previous / next spoken paragraph (controls open)" },
        { keys: ["C"], label: "Toggle chapters drawer" },
        { keys: ["T"], label: "Toggle typography & reader settings" },
        { keys: ["M"], label: "Toggle distraction-free top bar" },
        { keys: ["J", "K"], label: "Scroll down / up smoothly" },
      ],
    },
  ];

  return (
    <ModalDialog
      title="Keyboard shortcuts"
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
