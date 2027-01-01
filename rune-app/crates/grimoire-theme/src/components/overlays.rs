//! Dialog, confirmation, side sheet, select and toast-stack primitives.
use super::{ActionButton, ActionSize, IconButton, IconButtonKind};
use crate::icons;
use crate::{BODY, CAPTION, Colors, META, TITLE, radius};
use rune::{Color, El, Icon, ScrollSpec, Shadow, Tx, TxHandler, col, el, icon, row, text};
use rune_kit::{ControlSize, Dialog, Kit, Select, SelectOption};
use std::rc::Rc;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ConfirmTone {
    Primary,
    Danger,
}

/// A destructive or safe confirmation dialog: `role="alertdialog"`, width 400 (or 440 with an
/// extra action), focus starts on Cancel, Cancel is Secondary and Confirm is Primary/Danger.
pub struct ConfirmDialog {
    key: String,
    title: String,
    message: String,
    confirm_label: String,
    cancel_label: Option<String>,
    extra: Option<El>,
    width: f32,
    tone: ConfirmTone,
}
impl ConfirmDialog {
    pub fn new(
        key: impl Into<String>,
        title: impl Into<String>,
        message: impl Into<String>,
        confirm_label: impl Into<String>,
    ) -> Self {
        Self {
            key: key.into(),
            title: title.into(),
            message: message.into(),
            confirm_label: confirm_label.into(),
            cancel_label: None,
            extra: None,
            width: 400.,
            tone: ConfirmTone::Primary,
        }
    }
    pub fn cancel_label(mut self, label: impl Into<String>) -> Self {
        self.cancel_label = Some(label.into());
        self
    }
    pub fn extra_action(mut self, action: El) -> Self {
        self.extra = Some(action);
        self.width = 440.;
        self
    }
    pub fn width(mut self, width: f32) -> Self {
        self.width = width;
        self
    }
    pub fn danger(mut self) -> Self {
        self.tone = ConfirmTone::Danger;
        self
    }
    pub fn tone(mut self, tone: ConfirmTone) -> Self {
        self.tone = tone;
        self
    }
    pub fn build<S: 'static>(
        self,
        c: &Colors,
        kit: &Kit,
        on_confirm: impl Fn(&mut S) + 'static,
        on_cancel: impl Fn(&mut S) + 'static,
        layer: &mut Vec<El>,
    ) {
        let cancel: Rc<dyn Fn(&mut S)> = Rc::new(on_cancel);
        let confirm: Rc<dyn Fn(&mut S)> = Rc::new(on_confirm);
        let cancel_button = cancel.clone();
        let confirm_button = confirm.clone();
        let cancel_close = cancel.clone();
        let cancel_label = self
            .cancel_label
            .unwrap_or_else(|| rune::labels::label(rune::Label::Cancel));
        let cancel_el = ActionButton::Secondary
            .build(c, cancel_label, move |s: &mut S| cancel_button(s))
            .key("cancel")
            .on_mount(|_: &mut S, tx: &mut Tx| tx.focus("cancel", true));
        let confirm_el = (if self.tone == ConfirmTone::Danger {
            ActionButton::Danger
        } else {
            ActionButton::Primary
        })
        .build(c, self.confirm_label, move |s: &mut S| confirm_button(s))
        .key("confirm");
        let mut footer = row().w_full().flex_wrap().center_y().gap(8.);
        if let Some(extra) = self.extra {
            footer = footer.child(extra);
        }
        footer = footer
            .child(el().grow(1.))
            .child(cancel_el)
            .child(confirm_el);
        let dialog = Dialog::alert(self.key, self.title)
            .width(self.width)
            .body_padded(true)
            .body_scrollable(true)
            .fit()
            .close_label(rune::labels::label(rune::Label::Close))
            .on_close(move |s: &mut S| cancel_close(s))
            .child(
                text(self.message)
                    .font(BODY)
                    .color(c.text_secondary)
                    .w_full()
                    .wrap()
                    .wrap_anywhere(),
            )
            .footer(footer);
        dialog.open(true).build(kit, layer);
    }
}

/// Right-hand drawer with the legacy 50% overlay scrim, `bg_elevated`, strong border and
/// shadow-popover.
pub struct Sheet {
    key: String,
    title: String,
    width: f32,
    children: Vec<El>,
    footer: Option<El>,
    close_label: Option<String>,
    rtl: bool,
    on_close: Option<TxHandler>,
}
impl Sheet {
    pub fn new(key: impl Into<String>, title: impl Into<String>) -> Self {
        Self {
            key: key.into(),
            title: title.into(),
            width: 380.,
            children: Vec::new(),
            footer: None,
            close_label: None,
            rtl: false,
            on_close: None,
        }
    }
    pub fn width(mut self, width: f32) -> Self {
        self.width = width;
        self
    }
    pub fn child(mut self, child: El) -> Self {
        self.children.push(child);
        self
    }
    pub fn children(mut self, children: impl IntoIterator<Item = El>) -> Self {
        self.children.extend(children);
        self
    }
    pub fn footer(mut self, footer: El) -> Self {
        self.footer = Some(footer);
        self
    }
    pub fn close_label(mut self, label: impl Into<String>) -> Self {
        self.close_label = Some(label.into());
        self
    }
    pub fn rtl(mut self, rtl: bool) -> Self {
        self.rtl = rtl;
        self
    }
    pub fn on_close(mut self, close: TxHandler) -> Self {
        self.on_close = Some(close);
        self
    }
    pub fn on_close_fn<S: 'static>(mut self, f: impl Fn(&mut S) + 'static) -> Self {
        let f = Rc::new(f);
        self.on_close = Some(TxHandler::new(move |s: &mut S, _: &mut Tx| f(s)));
        self
    }
    pub fn build(self, c: &Colors, layer: &mut Vec<El>) {
        let close = self.on_close.clone();
        let mut panel = col()
            .key(format!("{}-panel", self.key))
            .w(self.width)
            .max_w_full()
            .h_full()
            .fill(c.bg_elevated)
            .border_sides(
                if self.rtl {
                    [0., 0., 0., 1.]
                } else {
                    [1., 0., 0., 0.]
                },
                c.border_strong,
            )
            .box_shadow(Shadow {
                y: 10.,
                blur: 30.,
                spread: -8.,
                color: Color::BLACK.alpha(0.45),
                ..Default::default()
            })
            .box_shadow(Shadow {
                y: 2.,
                blur: 6.,
                spread: -2.,
                color: Color::BLACK.alpha(0.30),
                ..Default::default()
            })
            .role("dialog")
            .label(self.title.clone());
        let (chrome_left, chrome_right) = super::content_chrome_padding();
        let mut header = row()
            .w_full()
            .h(52.)
            .pl(20. + chrome_left)
            .pr(20. + chrome_right)
            .gap(12.)
            .center_y()
            .window_drag()
            .border_sides([0., 0., 1., 0.], c.border_hairline)
            .child(
                text(self.title)
                    .font(TITLE)
                    .color(c.text_primary)
                    .grow(1.)
                    .min_w(0.)
                    .truncate(),
            );
        if let Some(button_close) = close.clone() {
            header = header.child(
                IconButton::new(
                    &icons::CLOSE,
                    self.close_label
                        .unwrap_or_else(|| rune::labels::label(rune::Label::Close)),
                )
                .variant(IconButtonKind::Ghost)
                .size(ActionSize::Sm)
                .key(format!("{}-close", self.key))
                .build(c, button_close),
            );
        }
        let body = col()
            .key("body")
            .grow(1.)
            .min_h(0.)
            .px(20.)
            .py(16.)
            .gap(12.)
            .scroll(ScrollSpec::default())
            .children(self.children);
        panel = panel.child(header).child(body);
        if let Some(footer) = self.footer {
            panel = panel.child(
                row()
                    .w_full()
                    .px(20.)
                    .py(16.)
                    .gap(8.)
                    .center_y()
                    .justify_end()
                    .border_sides([1., 0., 0., 0.], c.border_hairline)
                    .child(footer),
            );
        }
        let mut scrim = el()
            .key("scrim")
            .grow(1.)
            .h_full()
            .fill(c.overlay);
        if let Some(close) = close.clone() {
            scrim = scrim.on_press(close);
        }
        let mut overlay = row()
            .key(format!("{}-layer", self.key))
            .absolute(0., 0.)
            .w_full()
            .h_full()
            .justify_end()
            .modal_trap();
        if let Some(close) = close {
            overlay = overlay.on_escape_handler(close);
        }
        layer.push(overlay.child(scrim).child(panel));
    }
}

/// Builder for the themed select trigger (`rune_kit::Select` configured with Grimoire field
/// metrics and a chevron).
pub struct OptionSelect {
    key: String,
    label: String,
    options: Vec<SelectOption>,
    current: Option<String>,
}
impl OptionSelect {
    pub fn new(key: impl Into<String>, label: impl Into<String>) -> Self {
        Self {
            key: key.into(),
            label: label.into(),
            options: Vec::new(),
            current: None,
        }
    }
    pub fn option(mut self, value: impl Into<String>, label: impl Into<String>) -> Self {
        self.options.push(SelectOption::new(value, label));
        self
    }
    pub fn options(mut self, options: &[(&str, &str)]) -> Self {
        self.options.extend(
            options
                .iter()
                .map(|(value, text)| SelectOption::new((*value).to_owned(), (*text).to_owned())),
        );
        self
    }
    pub fn with_select_options(mut self, options: &[SelectOption]) -> Self {
        self.options.extend(options.iter().cloned());
        self
    }
    pub fn current(mut self, current: Option<&str>) -> Self {
        self.current = current.map(str::to_owned);
        self
    }
    pub fn build(self) -> Select {
        Select::options(self.key, &self.options)
            .label(self.label)
            .current(self.current.as_deref())
            .control_size(ControlSize::Regular)
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ToastTone {
    Success,
    Info,
    Error,
}

/// One toast card. Optional action and close elements are built by the app so they can carry
/// callbacks, while the card owns the surface, tone icon and layout.
pub struct ToastCard {
    pub key: String,
    pub message: String,
    pub tone: ToastTone,
    pub action: Option<El>,
    pub close: Option<El>,
}
impl ToastCard {
    pub fn new(key: impl Into<String>, message: impl Into<String>, tone: ToastTone) -> Self {
        Self {
            key: key.into(),
            message: message.into(),
            tone,
            action: None,
            close: None,
        }
    }
    pub fn action(mut self, action: El) -> Self {
        self.action = Some(action);
        self
    }
    pub fn close(mut self, close: El) -> Self {
        self.close = Some(close);
        self
    }
    pub fn build(self, c: &Colors) -> El {
        let composite = |tint: Color| {
            let a = tint.a.clamp(0., 1.);
            Color {
                r: tint.r * a + c.bg_elevated.r * (1. - a),
                g: tint.g * a + c.bg_elevated.g * (1. - a),
                b: tint.b * a + c.bg_elevated.b * (1. - a),
                a: 1.,
            }
        };
        let (fill, ink, glyph, role) = match self.tone {
            ToastTone::Success => (
                composite(c.success_soft),
                c.success,
                &icons::CHECK_CIRCLE,
                "status",
            ),
            ToastTone::Info => (c.bg_elevated, c.text_secondary, &icons::INFO, "status"),
            ToastTone::Error => (
                composite(c.danger_soft),
                c.danger,
                &icons::ALERT_CIRCLE,
                "alert",
            ),
        };
        let mut card = row()
            .key(self.key)
            .w_full()
            .max_w(420.)
            .min_h(40.)
            .pl(12.)
            .pr(6.)
            .py(8.)
            .gap(10.)
            .center_y()
            .radius(radius::SURFACE)
            .fill(fill)
            .border(1., c.border_strong)
            .box_shadow(Shadow {
                y: 10.,
                blur: 30.,
                spread: -8.,
                color: Color::BLACK.alpha(0.45),
                ..Default::default()
            })
            .box_shadow(Shadow {
                y: 2.,
                blur: 6.,
                spread: -2.,
                color: Color::BLACK.alpha(0.30),
                ..Default::default()
            })
            .role(role)
            .child(icon(glyph, 16.).color(ink).a11y_hidden())
            .child(
                text(self.message)
                    .font(BODY)
                    .color(c.text_primary)
                    .grow(1.)
                    .min_w(0.)
                    .wrap()
                    .wrap_anywhere(),
            );
        if let Some(action) = self.action {
            card = card.child(action);
        }
        if let Some(close) = self.close {
            card = card.child(close);
        }
        card
    }
}

pub type Toast = ToastCard;

/// Bottom-end toast stack: max 420px wide, 8px gap, above dialogs because it is mounted last.
pub struct ToastHost {
    cards: Vec<ToastCard>,
}
impl Default for ToastHost {
    fn default() -> Self {
        Self::new()
    }
}
impl ToastHost {
    pub fn new() -> Self {
        Self { cards: Vec::new() }
    }
    pub fn card(mut self, card: ToastCard) -> Self {
        self.cards.push(card);
        self
    }
    pub fn build(self, c: &Colors, rtl: bool) -> El {
        if self.cards.is_empty() {
            return el();
        }
        let mut stack = col()
            .key("toast-host")
            .w(420.)
            .max_w_full()
            .gap(8.)
            .items_end()
            .px(2.);
        if rtl {
            stack = stack.pin(Some(20.), None, None, Some(16.));
        } else {
            stack = stack.pin(None, None, Some(20.), Some(16.));
        }
        stack.children(self.cards.into_iter().map(|card| card.build(c)))
    }
}

/// Small helper to build a plain icon close button for banners/toasts with a label.
pub fn close_icon_button<S: 'static>(
    c: &Colors,
    key: impl Into<String>,
    label: impl Into<String>,
    close: impl Fn(&mut S) + 'static,
) -> El {
    IconButton::new(&icons::CLOSE, label)
        .variant(IconButtonKind::Ghost)
        .size(ActionSize::Sm)
        .tooltip(rune::labels::label(rune::Label::Close))
        .key(key)
        .build(c, close)
}

#[allow(dead_code)]
fn muted_label(c: &Colors, value: String) -> El {
    text(value).font(META).color(c.text_secondary)
}

#[allow(dead_code)]
fn caption_icon(glyph: &'static Icon, color: Color) -> El {
    row()
        .gap(4.)
        .center_y()
        .child(icon(glyph, 12.).color(color).a11y_hidden())
        .child(text("").font(CAPTION).color(color))
}
