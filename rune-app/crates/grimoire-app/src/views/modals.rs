//! One root dialog at a time. Dismissal and the explicit cancel action share
//! the same path, including the privacy-preserving extension sync decision.
use super::{
    State,
    settings::{self, FileAction, save},
};
use grimoire_core::{Command, ReaderState, Route, SettingsTab};
use grimoire_theme::{BODY, DISPLAY, META, TITLE, Theme, components::*, icons};
use rune::{El, Key, KeyEvent, TextEdit, Tx, col, el, icon, row, text, text_input};
use std::{sync::Arc, time::Duration};

#[derive(Default)]
pub struct Modals {
    pub(crate) dialog: Option<Dialog>,
    pub(super) dismissed: Option<String>,
    pin: TextEdit,
    confirmation: TextEdit,
    pin_error: Option<String>,
    pending_pin: Option<(Pin, u64, u64)>,
    intro_decided: bool,
    welcome_shown: bool,
    answered: Option<String>,
    reader_tour: bool,
}

#[derive(Clone, Copy, PartialEq)]
pub(crate) enum Pin {
    Create,
    Unlock,
    Change,
    Remove,
}
pub(crate) enum Dialog {
    Welcome(usize),
    CloudIntro,
    Shortcuts,
    Pin(Pin),
    Extensions(String),
    Account(String, bool),
    Restore,
    Import,
    Cache,
    DeleteUpgrade,
    Partial,
    Cookies(String, String, String),
    Tour(usize, usize),
    Updates(settings::UpdateCheck),
}

impl Modals {
    pub(crate) fn interrupt_update(&mut self) {
        use settings::UpdateCheck::*;
        if matches!(
            self.dialog,
            Some(Dialog::Updates(Checking(_) | Downloading(_)))
        ) {
            self.dialog = Some(Dialog::Updates(Failed));
        }
    }
}

pub(crate) fn cloud_scene(s: &mut State) {
    s.scene("en", false);
    Arc::make_mut(s.startup.state.as_mut().unwrap()).cloud = Some(Default::default());
    s.modals.dialog = Some(Dialog::CloudIntro);
}

fn quiet(s: &State, m: &ReaderState) -> bool {
    s.route == Route::Library
        && !s.settings.prefs.cloud_intro_seen
        && !s.modals.welcome_shown
        && s.modals.dialog.is_none()
        && !s.error
        && !m.busy
        && !m.offline
        && m.error.is_none()
        && m.browser_challenge.is_none()
        && m.migration.is_none()
        && m.pending_repository.is_none()
        && m.backup_preview.is_none()
        && m.book_import_preview.is_none()
        && m.cloud
            .as_ref()
            .is_some_and(|a| a.email.is_none() && !a.signing_in && !a.loading && a.error.is_none())
}

pub(crate) fn receive(s: &mut State) {
    let Some(m) = s.startup.state.clone() else {
        return;
    };
    if m.partial_export && s.modals.dialog.is_none() {
        s.modals.dialog = Some(Dialog::Partial);
    }
    if let Some((kind, busy, failed)) = s.modals.pending_pin
        && !m.busy
    {
        if failed != s.startup.failure_seq {
            s.modals.pending_pin = None;
            if s.modals.dialog.is_none() {
                pin(s, kind);
                s.modals.pin_error = s.failure.take();
            }
        } else if busy != s.startup.busy_seq {
            s.modals.pending_pin = None;
        }
    }
    let cloud = m.cloud.as_ref();
    if s.route != Route::Library {
        s.modals.intro_decided = true
    }
    let prompt = cloud
        .filter(|a| {
            a.email.is_some()
                && a.extension_sync_available == Some(true)
                && a.extension_sync_upgrade_prompt == Some(true)
                && !matches!(s.route, Route::Reader { .. })
        })
        .and_then(|a| a.extension_prompt_id.as_ref());
    let mismatch = cloud.and_then(|a| a.account_mismatch.as_ref());
    if let Some(active) = &s.modals.dialog {
        let stale = match active {
            Dialog::Extensions(id) => prompt != Some(id),
            Dialog::Account(id, _) => mismatch.is_none_or(|v| v.id != *id),
            Dialog::CloudIntro => cloud.is_none_or(|a| a.email.is_some() || a.signing_in),
            Dialog::Pin(Pin::Change | Pin::Remove) => {
                !m.hidden_shelves_unlocked || !m.hidden_shelf_pin_configured
            }
            Dialog::Pin(Pin::Create | Pin::Unlock) => {
                m.hidden_shelves_unlocked && m.hidden_shelf_pin_configured
            }
            Dialog::Import => m.book_import_preview.is_none(),
            Dialog::Restore => m.backup_preview.is_none(),
            _ => false,
        };
        if !stale {
            return;
        }
        if let Dialog::Extensions(id) = active {
            s.send(Command::ExtensionPromptVisible {
                prompt_id: id.clone(),
                visible: false,
            });
        }
        reset(s);
    }
    if m.backup_preview.is_some() {
        s.modals.dialog = Some(Dialog::Restore)
    } else if m.book_import_preview.is_some() {
        s.modals.dialog = Some(Dialog::Import)
    } else if let Some(q) = mismatch
        && s.modals.dismissed.as_ref() != Some(&q.id)
    {
        s.modals.dialog = Some(Dialog::Account(q.id.clone(), false));
        if s.route != Route::Settings(SettingsTab::Account) {
            s.dispatch(ShellAction::Navigate(Route::Settings(SettingsTab::Account)));
        }
    } else if s.route == Route::Library
        && s.extensions.link.is_none()
        && !s.settings.prefs.onboarding_dismissed
        && !s.modals.welcome_shown
        && m.library.is_empty()
        && m.history.is_empty()
        && (!m.has_hidden_shelves || m.hidden_shelves_unlocked)
    {
        s.modals.welcome_shown = true;
        s.modals.dialog = Some(Dialog::Welcome(0));
        if cloud.is_some() {
            save(s, |p| p.cloud_intro_seen = true)
        }
    } else if let Some(id) = prompt
        && s.modals.answered.as_ref() != Some(id)
    {
        s.modals.dialog = Some(Dialog::Extensions(id.clone()));
        s.send(Command::ExtensionPromptVisible {
            prompt_id: id.clone(),
            visible: true,
        });
    } else if matches!(s.route, Route::Reader { .. }) && s.modals.reader_tour {
        s.modals.reader_tour = false;
        s.reader.model.chrome_visible = true;
        s.modals.dialog = Some(Dialog::Tour(3, 0));
    } else if !s.modals.intro_decided && cloud.is_some_and(|a| !a.loading) {
        s.modals.intro_decided = true;
        if quiet(s, &m) {
            s.background(
                async { tokio::time::sleep(Duration::from_millis(1200)).await },
                |s, ()| {
                    if s.startup.state.as_ref().is_some_and(|m| quiet(s, m)) {
                        s.modals.dialog = Some(Dialog::CloudIntro);
                        save(s, |p| p.cloud_intro_seen = true);
                    }
                },
            );
        }
    }
}

fn reset(s: &mut State) {
    s.settings.cancel_download();
    s.modals.dialog = None;
    s.modals.pin = TextEdit::default();
    s.modals.confirmation = TextEdit::default();
    s.modals.pin_error = None;
    s.settings.languages_open = false;
}

fn answer(s: &mut State, enabled: bool) {
    let Some(Dialog::Extensions(prompt_id)) = s.modals.dialog.take() else {
        return;
    };
    s.modals.answered = Some(prompt_id.clone());
    let Some(rpc) = s.rpc() else { return };
    s.background(
        async move {
            rpc.call(Command::AnswerExtensionSyncUpgrade {
                prompt_id: prompt_id.clone(),
                enabled,
            })
            .await?;
            rpc.call(Command::ExtensionPromptVisible {
                prompt_id,
                visible: false,
            })
            .await
        },
        |s, result| {
            if result.is_err() {
                s.error = true;
                s.modals.answered = None;
                receive(s);
            }
        },
    );
}

pub(super) fn close(s: &mut State) {
    match &s.modals.dialog {
        Some(Dialog::Extensions(_)) => return answer(s, false),
        Some(Dialog::Account(id, true)) => {
            s.modals.dialog = Some(Dialog::Account(id.clone(), false));
            return;
        }
        Some(Dialog::Account(id, false)) => s.modals.dismissed = Some(id.clone()),
        Some(Dialog::Welcome(_)) => save(s, |p| p.onboarding_dismissed = true),
        Some(Dialog::Partial) => s.send(Command::CancelPartial),
        Some(Dialog::Restore) => s.send(Command::CancelRestore),
        Some(Dialog::Import) => s.send(Command::CancelBookImport),
        _ => {}
    }
    reset(s);
}

pub(crate) fn key(s: &mut State, k: &KeyEvent, tx: &mut Tx) -> bool {
    if s.startup.state.is_none() {
        return false;
    }
    if s.modals.dialog.is_none()
        && matches!(s.route, Route::BookDetail(_))
        && k.key == Key::Escape
        && s.book_detail.dismiss_popover(tx)
    {
        return true;
    }
    if s.blocking_layer() && !matches!(s.modals.dialog, Some(Dialog::Shortcuts)) {
        return false;
    }
    if !tx.text_focused() && matches!(&k.key,Key::Text(value) if value=="?") {
        match s.modals.dialog {
            Some(Dialog::Shortcuts) => close(s),
            None => s.modals.dialog = Some(Dialog::Shortcuts),
            _ => return false,
        }
        return true;
    }
    if s.modals.dialog.is_some() {
        return false;
    }
    if k.key == Key::Function(11) {
        tx.toggle_full_screen();
        return true;
    }
    if (k.is_command('f')
        || (!tx.text_focused() && matches!(&k.key,Key::Text(value) if value=="/")))
        && let Some(target) = match s.route {
            Route::Library => Some("library-search"),
            Route::Browse => Some("browse-query"),
            Route::Extensions => Some("extensions-search"),
            Route::BookDetail(_) => Some("bd-chapter-search"),
            Route::History => Some("history-search"),
            Route::Settings(_) => Some("settings-search"),
            _ => None,
        }
    {
        tx.focus_in(target, "input", true);
        return true;
    }
    if k.is_command(',') {
        s.dispatch(ShellAction::Navigate(Route::Settings(
            SettingsTab::Appearance,
        )));
        return true;
    }
    if matches!(s.route, Route::BookDetail(_) | Route::Reader { .. })
        && (k.key == Key::Escape || (k.mods.alt && k.key == Key::Left) || k.is_command('['))
    {
        s.send(Command::Back);
        return true;
    }
    if let Key::Command(ch) = k.key
        && let Some(index) = ch.to_digit(10)
        && let Some((route, _, _)) = visible_navigation(s.settings.prefs.show_novel_updates)
            .nth(index.wrapping_sub(1) as usize)
    {
        s.dispatch(ShellAction::Navigate(route));
        return true;
    }
    false
}

pub(super) fn pin(s: &mut State, kind: Pin) {
    s.modals.pin = TextEdit::new("").secure();
    s.modals.confirmation = TextEdit::new("").secure();
    s.modals.pin_error = None;
    s.modals.dialog = Some(Dialog::Pin(kind));
}

#[cfg(test)]
pub(super) fn incorrect_pin_scene(s: &mut State) {
    super::library::grid_scene(s);
    s.modals.pending_pin = Some((Pin::Unlock, s.startup.busy_seq, s.startup.failure_seq));
    let mut snapshot = s.startup.clone();
    snapshot.failure_seq += 1;
    snapshot.last_failure = Some("Incorrect hidden categories PIN".into());
    let m = Arc::make_mut(snapshot.state.as_mut().unwrap());
    m.hidden_shelf_pin_configured = true;
    m.hidden_shelves_unlocked = false;
    s.receive(snapshot);
}

fn submit_pin(s: &mut State) {
    let Some(Dialog::Pin(kind)) = s.modals.dialog else {
        return;
    };
    if kind == Pin::Remove {
        reset(s);
        s.send(Command::RemoveHiddenShelfPin);
        return;
    }
    let value = &s.modals.pin.text;
    let max = if kind == Pin::Unlock { 12 } else { 8 };
    if !(4..=max).contains(&value.len()) || !value.bytes().all(|b| b.is_ascii_digit()) {
        s.modals.pin_error = Some(s.i18n.t(if kind == Pin::Unlock {
            "hidden.unlockDigits"
        } else {
            "library.pinDigits"
        }));
        return;
    }
    if kind != Pin::Unlock && value != &s.modals.confirmation.text {
        s.modals.pin_error = Some(s.i18n.t("hidden.pinMismatch"));
        return;
    }
    // Do not put PINs into Debug-printable commands, preferences or scene data.
    let params = grimoire_core::HiddenPinRequest {
        pin: value.clone(),
        create: (kind != Pin::Change).then_some(kind == Pin::Create),
    };
    let method = if kind == Pin::Change {
        "changeHiddenShelfPin"
    } else {
        "unlockHiddenShelves"
    };
    let Some(rpc) = s.rpc() else {
        s.modals.pin_error = Some(s.i18n.t("errors.engineUnavailable"));
        return;
    };
    reset(s);
    s.modals.pending_pin = Some((kind, s.startup.busy_seq, s.startup.failure_seq));
    s.background(
        async move { rpc.query::<()>(method, params).await },
        move |s, result| {
            if let Err(error) = result
                && s.modals.dialog.is_none()
            {
                s.modals.pending_pin = None;
                pin(s, kind);
                s.modals.pin_error = Some(s.action_failure(&error));
            }
        },
    );
}

pub(super) const TOURS: [(&str, &[&str]); 4] = [
    (
        "welcome",
        &[
            "intro",
            "library",
            "updates",
            "browse",
            "extensions",
            "settings",
            "done",
        ],
    ),
    (
        "library",
        &[
            "search",
            "filter",
            "update",
            "categories",
            "select",
            "import",
        ],
    ),
    ("browse", &["search", "sources", "pin", "extensions"]),
    (
        "reader",
        &["settings", "readAloud", "chapters", "markRead", "next"],
    ),
];

pub(super) fn tour(s: &mut State, index: usize) {
    match index {
        1 => s.dispatch(ShellAction::Navigate(Route::Library)),
        2 => s.dispatch(ShellAction::Navigate(Route::Browse)),
        3 if !matches!(s.route, Route::Reader { .. }) => {
            s.modals.reader_tour = true;
            return;
        }
        _ => {}
    }
    if index == 3 {
        s.reader.model.chrome_visible = true;
    }
    s.modals.dialog = Some(Dialog::Tour(index, 0));
}

fn actions() -> El {
    row().w_full().flex_wrap().center_y().gap(8.)
}
fn pin_dialog(s: &State, t: &Theme, kind: Pin) -> ModalDialog {
    let i = &s.i18n;
    let c = &t.colors;
    let (title, button) = match kind {
        Pin::Unlock => ("hidden.unlock", "hidden.unlockAction"),
        Pin::Create => ("hidden.setPinTitle", "hidden.setPinAndUnlock"),
        Pin::Change => ("hidden.changePin", "hidden.savePin"),
        Pin::Remove => ("hidden.removePinTitle", "hidden.removePin"),
    };
    let mut body = col().w_full().gap(10.);
    if kind == Pin::Remove {
        body = body.child(
            text(i.t("hidden.removePinMessage"))
                .font(BODY)
                .color(c.text_secondary)
                .wrap(),
        );
    } else {
        for confirm in [false, true] {
            if confirm && kind == Pin::Unlock {
                break;
            }
            let label = i.t(if confirm {
                "hidden.confirmPin"
            } else if kind == Pin::Unlock {
                "hidden.pin"
            } else {
                "hidden.pinRange"
            });
            body = body
                .child(text(label.clone()).font(BODY).color(c.text_primary))
                .child(
                    text_input(
                        if confirm {
                            &s.modals.confirmation
                        } else {
                            &s.modals.pin
                        },
                        BODY,
                    )
                    .key(if confirm { "confirm-pin" } else { "pin" })
                    .label(label)
                    .single_line()
                    .secure()
                    .border(1., c.text_secondary)
                    .fill(c.bg_surface)
                    .radius(6.)
                    .padding(10.)
                    .color(c.text_primary)
                    .w_full()
                    .on_edit(move |s: &mut State| {
                        if confirm {
                            &mut s.modals.confirmation
                        } else {
                            &mut s.modals.pin
                        }
                    })
                    .on_submit(|s: &mut State, _: &mut Tx| submit_pin(s)),
                );
        }
        if let Some(error) = &s.modals.pin_error {
            body = body.child(
                text(error.clone())
                    .font(BODY)
                    .role("alert")
                    .wrap()
                    .color(c.danger),
            );
        }
    }
    ModalDialog::new("hidden-pin", i.t(title))
        .width(400.)
        .child(body)
        .footer(
            actions()
                .child(
                    ActionButton::Secondary
                        .build(c, i.t("common.cancel"), close)
                        .key("cancel"),
                )
                .child(
                    (if kind == Pin::Remove {
                        ActionButton::Danger
                    } else {
                        ActionButton::Primary
                    })
                    .build(c, i.t(button), submit_pin)
                    .key("submit-pin"),
                ),
        )
}

fn cloud_intro(s: &State, t: &Theme) -> ModalDialog {
    let i = &s.i18n;
    let c = &t.colors;
    let mut content = col()
        .w_full()
        .gap(15.)
        .child(
            row()
                .w_full()
                .h(92.)
                .radius(12.)
                .center()
                .gap(18.)
                .fill(c.accent_soft)
                .child(icon(&icons::BOOK, 36.).color(c.accent))
                .child(icon(&settings::CLOUD, 62.).color(c.accent))
                .child(icon(&icons::LIBRARY, 36.).color(c.accent)),
        )
        .child(
            col()
                .gap(4.)
                .child(
                    text(i.t("cloud.introTitle"))
                        .font(DISPLAY)
                        .color(c.text_primary)
                        .wrap(),
                )
                .child(
                    text(i.t("cloud.introSubtitle"))
                        .font(BODY)
                        .color(c.text_secondary)
                        .wrap(),
                ),
        );
    for (key, glyph) in [
        ("cloud.introBenefitPlace", &settings::BOOK),
        ("cloud.introBenefitLibrary", &icons::LIBRARY),
        ("cloud.introBenefitLocker", &settings::CLOUD),
    ] {
        content = content.child(
            row()
                .key(key)
                .center_y()
                .w_full()
                .gap(12.)
                .child(
                    el().size(36., 36.)
                        .radius(9.)
                        .fill(c.accent_soft)
                        .center()
                        .child(icon(glyph, 19.).color(c.accent)),
                )
                .child(
                    text(i.t(key))
                        .font(BODY)
                        .color(c.text_primary)
                        .grow(1.)
                        .wrap(),
                ),
        );
    }
    let buttons = col()
        .gap(8.)
        .w_full()
        .child(
            ActionButton::Primary
                .build(c, i.t("cloud.signIn"), |s: &mut State| {
                    close(s);
                    s.dispatch(ShellAction::Navigate(Route::Settings(SettingsTab::Account)));
                    s.send(Command::StartCloudSignIn);
                })
                .key("intro-sign-in")
                .w_full(),
        )
        .child(
            ActionButton::Secondary
                .build(c, i.t("cloud.introNotNow"), close)
                .key("intro-dismiss")
                .w_full(),
        );
    ModalDialog::new("cloud-intro", i.t("cloud.introTitle"))
        .header(false)
        .width(452.)
        .child(
            content.child(buttons).child(
                text(i.t_args(
                    "cloud.introFindLater",
                    &[
                        ("settings", &i.t("settings.title")),
                        ("account", &i.t("cloud.title")),
                    ],
                ))
                .align(rune::Align::Center)
                .w_full()
                .font(META)
                .color(c.text_secondary)
                .wrap(),
            ),
        )
}

fn step_welcome(s: &mut State, forward: bool) {
    if let Some(Dialog::Welcome(index)) = s.modals.dialog {
        if forward && index == 2 {
            close(s)
        } else {
            s.modals.dialog = Some(Dialog::Welcome(if forward {
                index + 1
            } else {
                index.saturating_sub(1)
            }))
        }
    }
}

fn welcome(s: &State, m: &ReaderState, t: &Theme, index: usize) -> ModalDialog {
    let i = &s.i18n;
    let c = &t.colors;
    let mut body = col().key(format!("welcome-{index}")).w_full().gap(12.);
    match index {
        0 => {
            body = body.child(settings::languages(s, c, false));
            if let Some(a) = &m.cloud {
                let action = if a.email.is_some() {
                    ActionButton::Secondary.build(c, i.t("cloud.title"), |s: &mut State| {
                        close(s);
                        s.dispatch(ShellAction::Navigate(Route::Settings(SettingsTab::Account)));
                    })
                } else {
                    settings::sign_in(i, c, a, m.offline)
                };
                body = body.child(
                    row()
                        .w_full()
                        .gap(10.)
                        .center_y()
                        .padding(12.)
                        .radius(9.)
                        .fill(c.accent_soft)
                        .child(icon(&settings::CLOUD, 26.).color(c.accent))
                        .child(
                            col()
                                .grow(1.)
                                .min_w(0.)
                                .gap(3.)
                                .child(text("Grimoire Cloud").font(TITLE).color(c.text_primary))
                                .child(
                                    text(a.email.clone().unwrap_or_else(|| {
                                        i.t(if a.signing_in {
                                            "cloud.waiting"
                                        } else {
                                            "cloud.hint"
                                        })
                                    }))
                                    .wrap()
                                    .font(META)
                                    .color(c.text_secondary),
                                )
                                .children(a.error.as_deref().map(|err| {
                                    text(i.t(settings::account_error_key(err)))
                                        .key("welcome-account-error")
                                        .role("alert")
                                        .wrap()
                                        .font(BODY)
                                        .color(c.danger)
                                })),
                        )
                        .child(action),
                );
            }
            for (key, hint, action) in [
                (
                    "onboarding.restoreBackup",
                    "onboarding.restoreHint",
                    Some(FileAction::Restore),
                ),
                ("onboarding.addSources", "onboarding.addSourcesHint", None),
                (
                    "onboarding.importBook",
                    "onboarding.importHint",
                    Some(FileAction::Import),
                ),
            ] {
                body = body.child(
                    row()
                        .key(key)
                        .w_full()
                        .gap(10.)
                        .center_y()
                        .child(
                            text(i.t(hint))
                                .font(BODY)
                                .color(c.text_secondary)
                                .grow(1.)
                                .min_w(0.)
                                .wrap(),
                        )
                        .child(
                            ActionButton::Secondary
                                .build(c, i.t(key), move |s: &mut State, tx: &mut Tx| {
                                    if let Some(file) = action {
                                        settings::choose_file(s, tx, file)
                                    } else {
                                        close(s);
                                        s.dispatch(ShellAction::Navigate(Route::Extensions))
                                    }
                                })
                                .disabled(m.busy),
                        ),
                );
            }
        }
        1 => {
            body = body
                .child(
                    text(i.t("onboarding.languagesHelper"))
                        .wrap()
                        .color(c.text_secondary)
                        .font(BODY),
                )
                .child(settings::languages(s, c, true))
        }
        _ => body = body.child(settings::welcome_appearance(s, m, t)),
    }
    let mut footer = actions().child(
        text(i.t_args(
            "onboarding.stepProgress",
            &[("current", &(index + 1).to_string()), ("total", "3")],
        ))
        .font(META)
        .color(c.text_secondary)
        .grow(1.),
    );
    if index > 0 {
        footer = footer.child(
            ActionButton::Secondary
                .build(c, i.t("common.back"), |s: &mut State| {
                    step_welcome(s, false)
                })
                .key("back"),
        )
    }
    if index == 2 {
        footer = footer.child(
            ActionButton::Secondary
                .build(c, i.t("onboarding.takeTour"), |s: &mut State| {
                    close(s);
                    tour(s, 0)
                })
                .key("tour"),
        )
    }
    footer = footer.child(
        ActionButton::Primary
            .build(
                c,
                i.t(if index == 2 {
                    "onboarding.startReading"
                } else {
                    "common.next"
                }),
                |s: &mut State| step_welcome(s, true),
            )
            .key("next"),
    );
    ModalDialog::new(
        "welcome",
        i.t([
            "onboarding.welcomeTitle",
            "onboarding.languagesTitle",
            "onboarding.appearanceTitle",
        ][index]),
    )
    .width(560.)
    .child(body)
    .footer(footer)
    .on_key(|s: &mut State, k, _| match k.key {
        Key::Left | Key::Right if k.mods.alt => {
            step_welcome(s, k.key == Key::Right);
            true
        }
        _ => false,
    })
}

fn shortcuts(s: &State, t: &Theme) -> ModalDialog {
    let i = &s.i18n;
    let c = &t.colors;
    let mac = cfg!(target_os = "macos");
    let primary = if mac { "Cmd" } else { "Ctrl" };
    let group = |key: &str| text(i.t(key)).font(TITLE).color(c.text_primary);
    let entry = |key: &str, k: String| {
        row()
            .w_full()
            .key(key.to_string())
            .gap(8.)
            .center_y()
            .child(
                text(i.t(key))
                    .font(BODY)
                    .grow(1.)
                    .min_w(0.)
                    .color(c.text_secondary)
                    .wrap(),
            )
            .child(
                text(k)
                    .font(META)
                    .color(c.text_primary)
                    .fill(c.bg_surface_hover)
                    .radius(5.)
                    .px(8.)
                    .py(4.),
            )
    };
    let mut navigation = col()
        .gap(6.)
        .grow(1.)
        .min_w(0.)
        .child(group("shortcuts.switchSections"));
    for (idx, (_, key, _)) in visible_navigation(s.settings.prefs.show_novel_updates).enumerate() {
        navigation = navigation.child(entry(key, format!("{primary} + {}", idx + 1)))
    }
    navigation = navigation
        .child(el().h(10.))
        .child(group("shortcuts.navigation"));
    for (key, keys) in [
        ("closeOrBack", "Esc"),
        if mac {
            ("backMac", "Cmd + [")
        } else {
            ("back", "Alt + ←")
        },
        ("focusSearch", if mac { "Cmd + F" } else { "Ctrl + F" }),
        ("fullscreen", "F11"),
        ("toggleHelp", "?"),
    ] {
        navigation = navigation.child(entry(&format!("shortcuts.{key}"), keys.into()));
    }
    let mut reader = col()
        .gap(6.)
        .grow(1.)
        .min_w(0.)
        .child(group("shortcuts.reader"));
    for (key, keys) in [
        ("prevNextChapter", "← →"),
        ("findInChapter", if mac { "Cmd + F" } else { "Ctrl + F" }),
        ("toggleReadAloud", "R"),
        ("playPause", "P"),
        ("prevNextParagraph", ", ."),
        ("chaptersDrawer", "C"),
        ("readerSettings", "T"),
        ("distractionFree", "M"),
        ("scroll", "J K"),
    ] {
        reader = reader.child(entry(&format!("shortcuts.{key}"), keys.into()));
    }
    ModalDialog::new("shortcuts", i.t("shortcuts.title"))
        .width(760.)
        .child(row().w_full().gap(30.).child(navigation).child(reader))
        .on_key(|s: &mut State, k, _| {
            if matches!(&k.key,Key::Text(v) if v=="?") {
                close(s);
                true
            } else {
                false
            }
        })
}

pub(super) fn overlay(s: &State, m: &ReaderState, t: &Theme, root: El) -> El {
    let Some(active) = &s.modals.dialog else {
        return root;
    };
    let i = &s.i18n;
    let c = &t.colors;
    let paragraph = |value: String| {
        text(value)
            .font(BODY)
            .color(c.text_secondary)
            .w_full()
            .wrap()
    };
    let cancel = || {
        ActionButton::Secondary
            .build(c, i.t("common.cancel"), close)
            .key("cancel")
    };
    let dialog = match active {
        Dialog::CloudIntro => cloud_intro(s, t),
        Dialog::Welcome(step) => welcome(s, m, t, *step),
        Dialog::Pin(mode) => pin_dialog(s, t, *mode),
        Dialog::Shortcuts => shortcuts(s, t),
        Dialog::Extensions(_) => ModalDialog::new("extension-sync-prompt", i.t("extSync.question"))
            .width(448.)
            .child(col().w_full().gap(12.).children(
                ["extSync.intro", "extSync.controls", "extSync.privacy"].map(|k| paragraph(i.t(k))),
            ))
            .footer(
                actions()
                    .child(
                        ActionButton::Secondary
                            .build(c, i.t("extSync.off"), |s: &mut State| answer(s, false))
                            .key("keep-off"),
                    )
                    .child(
                        ActionButton::Secondary
                            .build(c, i.t("extSync.on"), |s: &mut State| answer(s, true))
                            .key("turn-on"),
                    ),
            ),
        Dialog::Account(id, replace) => {
            let Some(q) = m
                .cloud
                .as_ref()
                .and_then(|a| a.account_mismatch.as_ref())
                .filter(|q| q.id == *id)
            else {
                return root;
            };
            let mut body = col().w_full().gap(10.);
            let mut footer = actions();
            if *replace {
                body = body.child(paragraph(i.t_args(
                    "cloud.warning",
                    &[
                        ("novels", &q.novels.to_string()),
                        ("imported", &q.imported_books.to_string()),
                    ],
                )));
                footer = footer.child(cancel());
            } else {
                body = body.child(paragraph(i.t(if q.novels > 0 {
                    "cloud.choice"
                } else {
                    "cloud.emptyChoice"
                })));
                if q.local_extensions == Some(true) {
                    body = body.child(paragraph(i.t("extSync.switch")))
                }
                let id = id.clone();
                footer = footer
                    .child(
                        ActionButton::Secondary
                            .build(c, i.t("cloud.signOut"), |s: &mut State| {
                                reset(s);
                                s.send(Command::SignOutCloud)
                            })
                            .key("sign-out"),
                    )
                    .child(
                        ActionButton::Secondary
                            .build(c, i.t("cloud.replace"), move |s: &mut State| {
                                s.modals.dialog = Some(Dialog::Account(id.clone(), true))
                            })
                            .key("replace"),
                    );
            }
            let id = id.clone();
            let replace = *replace;
            let choice = if replace {
                "REPLACE_LOCAL_LIBRARY"
            } else {
                "MERGE_INTO_NEW_ACCOUNT"
            };
            ModalDialog::new(
                "account-choice",
                i.t(if replace {
                    "cloud.replace"
                } else {
                    "cloud.mismatch"
                }),
            )
            .width(570.)
            .child(body)
            .footer(
                footer.child(
                    (if replace {
                        ActionButton::Danger
                    } else {
                        ActionButton::Primary
                    })
                    .build(
                        c,
                        i.t(if replace {
                            "cloud.replace"
                        } else {
                            "cloud.merge"
                        }),
                        move |s: &mut State| {
                            reset(s);
                            s.send(Command::ResolveCloudAccountSwitch {
                                id: id.clone(),
                                choice,
                            })
                        },
                    )
                    .key("resolve"),
                ),
            )
        }
        Dialog::Restore => {
            let Some(preview) = &m.backup_preview else {
                return root;
            };
            let mut content = col().gap(8.).w_full();
            for (key, n) in [
                ("backup.restoreNovels", preview.novels),
                ("backup.restoreHidden", preview.hidden_shelves),
                ("backup.restoreReaderPrefs", preview.reader_preferences),
                ("backup.restoreLocalBooks", preview.local_books),
            ] {
                if n > 0 || key == "backup.restoreNovels" {
                    content = content.child(paragraph(i.t_args(
                        key,
                        &[("file", &preview.file_name), ("count", &n.to_string())],
                    )))
                }
            }
            ModalDialog::new("restore", i.t("backup.restoreTitle"))
                .child(content)
                .footer(
                    actions().child(cancel()).child(
                        ActionButton::Primary
                            .build(c, i.t("backup.restoreAction"), |s: &mut State| {
                                reset(s);
                                s.send(Command::ConfirmRestore)
                            })
                            .key("confirm-restore"),
                    ),
                )
        }
        Dialog::Import => {
            let Some(book) = &m.book_import_preview else {
                return root;
            };
            let mut description = vec![book.title.clone()];
            if let Some(author) = &book.author {
                description.push(i.t_args("library.byAuthor", &[("author", author)]));
            }
            if book.in_library {
                description.push(i.t("library.progressKept"));
            }
            ModalDialog::new(
                "import",
                i.t(if book.in_library {
                    "library.alreadyAdded"
                } else {
                    "onboarding.importTitle"
                }),
            )
            .child(paragraph(description.join("\n")))
            .child(paragraph(i.t_args(
                "common.chapterCount",
                &[("count", &book.chapter_count.to_string())],
            )))
            .footer(
                actions().child(cancel()).child(
                    ActionButton::Primary
                        .build(
                            c,
                            i.t(if book.in_library {
                                "bookLocker.openFile"
                            } else {
                                "library.import"
                            }),
                            |s: &mut State| {
                                reset(s);
                                s.send(Command::ConfirmBookImport)
                            },
                        )
                        .key("confirm-import"),
                ),
            )
        }
        Dialog::DeleteUpgrade => ModalDialog::new("delete-upgrade", i.t("review.upgrade"))
            .child(paragraph(i.t("review.remove")))
            .footer(
                actions().child(cancel()).child(
                    ActionButton::Danger
                        .build(c, i.t("common.delete"), |s: &mut State| {
                            close(s);
                            s.send(Command::DeleteUpgrade);
                        })
                        .key("delete-upgrade-confirm"),
                ),
            ),
        Dialog::Partial => ModalDialog::new("partial-export", i.t("backup.create"))
            .child(paragraph(i.t_args(
                "review.count",
                &[("count", &m.partial_omissions.to_string())],
            )))
            .child(paragraph(i.t("review.partial")))
            .footer(
                actions().child(cancel()).child(
                    ActionButton::Primary
                        .build(c, i.t("common.save"), |s: &mut State| {
                            reset(s);
                            s.send(Command::ConfirmPartial);
                        })
                        .key("partial-confirm"),
                ),
            ),
        Dialog::Cache => ModalDialog::new("clear-cache", i.t("settings.clearCoversTitle"))
            .child(paragraph(i.t("settings.clearCoversMessage")))
            .footer(
                actions().child(cancel()).child(
                    ActionButton::Danger
                        .build(c, i.t("settings.clearCache"), |s: &mut State| {
                            close(s);
                            settings::clear_cache(s)
                        })
                        .key("clear-cache"),
                ),
            ),
        Dialog::Cookies(source, name, site) => {
            let id = source.clone();
            ModalDialog::new(
                "cookies",
                i.t_args("webMenu.clearTitle", &[("source", name)]),
            )
            .child(paragraph(
                i.t_args("webMenu.clearMessage", &[("site", site)]),
            ))
            .footer(
                actions().child(cancel()).child(
                    ActionButton::Danger
                        .build(c, i.t("webMenu.clearCookies"), move |s: &mut State| {
                            close(s);
                            s.send(Command::ClearSourceCookies {
                                source_id: id.clone(),
                            })
                        })
                        .key("clear-cookies"),
                ),
            )
        }
        Dialog::Tour(idx, step) => {
            let (id, steps) = TOURS[*idx];
            let idx = *idx;
            let step = *step;
            let prefix = format!("tours.{id}.{}", steps[step]);
            let last = step + 1 == steps.len();
            let mut footer = actions().child(
                text(i.t_args(
                    "tours.progress",
                    &[
                        ("current", &(step + 1).to_string()),
                        ("total", &steps.len().to_string()),
                    ],
                ))
                .font(META)
                .color(c.text_secondary)
                .grow(1.),
            );
            if step > 0 {
                footer = footer.child(
                    ActionButton::Secondary
                        .build(c, i.t("common.back"), move |s: &mut State| {
                            s.modals.dialog = Some(Dialog::Tour(idx, step - 1))
                        })
                        .key("prev"),
                )
            }
            ModalDialog::new("tour", i.t(&format!("{prefix}.title")))
                .child(paragraph(i.t(&format!("{prefix}.body"))))
                .footer(
                    footer.child(
                        ActionButton::Primary
                            .build(
                                c,
                                i.t(if last { "common.done" } else { "common.next" }),
                                move |s: &mut State| {
                                    if last {
                                        save(s, |p| {
                                            if !p.completed_tours.iter().any(|k| k == id) {
                                                p.completed_tours.push(id.into())
                                            }
                                        });
                                        close(s);
                                    } else {
                                        s.modals.dialog = Some(Dialog::Tour(idx, step + 1))
                                    }
                                },
                            )
                            .key("next"),
                    ),
                )
        }
        Dialog::Updates(result) => {
            use settings::UpdateCheck;
            let d = ModalDialog::new("updates", i.t("settings.appUpdates"));
            match result {
                UpdateCheck::Downloading(_) => d.child(paragraph(i.t("appUpdate.downloading"))),
                UpdateCheck::Checking(_) => d.child(paragraph(i.t("settings.checkingUpdates"))),
                UpdateCheck::Failed => d.child(paragraph(i.t("errors.actionFailed"))).footer(
                    actions()
                        .child(settings::link(
                            c,
                            i.t("common.download"),
                            "https://github.com/Operation-Grimoire/grimoire-desktop/releases",
                            false,
                        ))
                        .child(
                            ActionButton::Primary
                                .build(c, i.t("common.retry"), settings::manual_check)
                                .disabled(m.offline),
                        ),
                ),
                UpdateCheck::Current(channel) => d.child(paragraph(i.t_args(
                    "settings.latestOnChannel",
                    &[(
                        "channel",
                        &i.t(match *channel {
                            "stable" => "settings.channelStable",
                            "beta" => "settings.channelBeta",
                            _ => "settings.channelAlpha",
                        }),
                    )],
                ))),
                UpdateCheck::Available(version, can_install) => {
                    let version = version.clone();
                    d.child(paragraph(
                        i.t_args("settings.versionNamed", &[("version", &version)]),
                    ))
                    .footer(
                        actions()
                            .child(settings::link(
                                c,
                                i.t(if *can_install {
                                    "settings.whatsNew"
                                } else {
                                    "common.download"
                                }),
                                "https://github.com/Operation-Grimoire/grimoire-desktop/releases",
                                true,
                            ))
                            .children(can_install.then(|| {
                                ActionButton::Primary
                                    .build(c, i.t("appUpdate.confirmAction"), settings::download)
                                    .disabled(m.offline || s.browser_active)
                            }))
                            .child(ActionButton::Secondary.build(
                                c,
                                i.t("appUpdate.skipVersion"),
                                move |s: &mut State| {
                                    s.settings.offer = None;
                                    save(s, |p| p.skipped_version = version.clone());
                                    close(s)
                                },
                            )),
                    )
                }
            }
        }
    };
    let mut layer = vec![];
    dialog
        .open(true)
        .fit()
        .body_scrollable(true)
        .body_padded(true)
        .close_label(i.t("common.close"))
        .on_close(close)
        .build(&t.kit, &mut layer);
    root.children(layer)
}

#[cfg(test)]
mod tests {
    use super::*;
    use rune::Env;

    #[test]
    fn welcome_account_errors() {
        for error in [
            "expired",
            "disconnected",
            "offline",
            "browser",
            "temporary",
            "storage",
            "restore",
            "clear",
            "timeout",
            "invalid_grant",
            "access_denied",
            "rate_limited",
            "unavailable",
            "other",
        ] {
            let mut s = State::default();
            s.scene("en", false);
            let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
            m.cloud = Some(grimoire_core::CloudAccountState {
                email: (error == "temporary").then(|| "reader@example.org".into()),
                error: Some(error.into()),
                ..Default::default()
            });
            s.modals.dialog = Some(Dialog::Welcome(0));
            let expected = s.i18n.t(settings::account_error_key(error));
            let nodes =
                crate::views::updates::tests::capture(&format!("welcome-{error}"), s, 960, false);
            assert!(
                nodes
                    .iter()
                    .any(|n| n["key"] == "welcome-account-error"
                        && n.to_string().contains(&expected)),
                "{error}"
            );
        }
    }

    #[test]
    fn extension_prompt_escape_keeps_sync_off_and_does_not_reprompt() {
        let mut rt = crate::desktop().headless_runtime((960., 720.), Env::new(true, 1.));
        rt.update(|s, _| {
            settings::locker_scene(s);
            let m = Arc::make_mut(s.startup.state.as_mut().unwrap());
            let a = m.cloud.as_mut().unwrap();
            a.extension_prompt_id = Some("upgrade".into());
            a.extension_sync_upgrade_prompt = Some(true);
            receive(s);
        });
        rt.frame(0.);
        assert!(rt.find("keep-off").is_some());
        rt.key(KeyEvent {
            key: Key::Escape,
            mods: Default::default(),
        });
        rt.frame(0.);
        assert!(rt.state.modals.dialog.is_none());
        assert_eq!(rt.state.modals.answered.as_deref(), Some("upgrade"));
        receive(&mut rt.state);
        assert!(rt.state.modals.dialog.is_none());
    }

    #[test]
    fn optional_navigation_and_search_follow_current_view() {
        for extra in [true, false] {
            let nav: Vec<_> = visible_navigation(extra).map(|(r, _, _)| r).collect();
            assert_eq!(nav.len(), if extra { 8 } else { 7 });
            assert!(matches!(nav.last(), Some(Route::Settings(_))));
            assert_eq!(nav.get(6) == Some(&Route::NovelUpdates), extra);
        }
        let mut rt = crate::desktop().headless_runtime((960., 720.), Env::new(false, 1.));
        rt.update(|s, _| super::super::browse::scene(s, "en"));
        rt.frame(0.);
        rt.key(KeyEvent {
            key: Key::Command('f'),
            mods: rune::Mods {
                cmd: true,
                ..Default::default()
            },
        });
        rt.frame(0.);
        assert!(rt.presented_focus_key() == Some("input"));
    }

    #[test]
    fn restart_retires_both_update_progress_dialogs() {
        use settings::UpdateCheck;
        for check in [UpdateCheck::Checking("alpha"), UpdateCheck::Downloading(3)] {
            let mut s = State::default();
            s.scene("en", false);
            s.modals.dialog = Some(Dialog::Updates(check));
            let mut snap = s.startup.clone();
            snap.generation += 1;
            s.receive(snap);
            assert!(matches!(
                s.modals.dialog,
                Some(Dialog::Updates(UpdateCheck::Failed))
            ));
        }
    }

    #[test]
    fn question_mark_toggles_shortcuts() {
        let mut rt = crate::desktop().headless_runtime((960., 720.), Env::new(true, 1.));
        rt.update(|s, _| s.scene("en", false));
        rt.frame(0.);
        for visible in [true, false] {
            rt.key(KeyEvent {
                key: Key::Text("?".into()),
                mods: Default::default(),
            });
            rt.frame(0.);
            assert_eq!(
                matches!(rt.state.modals.dialog, Some(Dialog::Shortcuts)),
                visible
            );
        }
    }

    #[test]
    fn welcome_prevents_a_second_intro_and_pin_dismissal_clears_fields() {
        let mut s = State::default();
        cloud_scene(&mut s);
        reset(&mut s);
        receive(&mut s);
        assert!(matches!(s.modals.dialog, Some(Dialog::Welcome(0))));
        close(&mut s);
        receive(&mut s);
        assert!(s.settings.prefs.onboarding_dismissed && s.settings.prefs.cloud_intro_seen);
        assert!(s.modals.dialog.is_none());
        pin(&mut s, Pin::Create);
        s.modals.pin.text = "1234".into();
        assert!(s.modals.pin.is_secure());
        submit_pin(&mut s);
        assert_eq!(s.modals.pin_error, Some(s.i18n.t("hidden.pinMismatch")));
        close(&mut s);
        assert!(s.modals.pin.text.is_empty() && s.modals.confirmation.text.is_empty());
    }
}
