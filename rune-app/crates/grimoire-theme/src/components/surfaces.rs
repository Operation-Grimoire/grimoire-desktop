//! Headers, layout columns, empty states, badges, banners, progress, covers and book cards.
use super::chrome_state;
use crate::icons;
use crate::{BODY, CAPTION, Colors, META, TITLE, radius, space};
use rune::{
    Color, Direction, El, Icon, IntoPressHandler, LoopSpec, Shadow, TextStyle, Tx, TxHandler,
    col, el, icon, row, text,
};
use rune_headless::Button as HeadlessButton;
use rune_kit::{Callout, CalloutAppearance, CalloutVariant, Kit};
use std::rc::Rc;

pub const PAGE_HEADER_HEIGHT: f32 = 52.;

/// The one 52px translucent header bar with title, search, actions and overflow slots.
pub struct PageHeader {
    key: Option<String>,
    title: String,
    leading: Option<El>,
    search: Option<El>,
    actions: Option<El>,
    overflow: Option<El>,
    glass: bool,
}
impl PageHeader {
    pub fn new(title: impl Into<String>) -> Self {
        Self {
            key: None,
            title: title.into(),
            leading: None,
            search: None,
            actions: None,
            overflow: None,
            glass: true,
        }
    }
    pub fn key(mut self, key: impl Into<String>) -> Self {
        self.key = Some(key.into());
        self
    }
    pub fn leading(mut self, leading: El) -> Self {
        self.leading = Some(leading);
        self
    }
    pub fn search(mut self, search: El) -> Self {
        self.search = Some(search);
        self
    }
    pub fn actions(mut self, actions: El) -> Self {
        self.actions = Some(actions);
        self
    }
    pub fn overflow(mut self, overflow: El) -> Self {
        self.overflow = Some(overflow);
        self
    }
    pub fn glass(mut self, on: bool) -> Self {
        self.glass = on;
        self
    }
    pub fn build(self, c: &Colors) -> El {
        let (insets, rtl) = chrome_state();
        let (left, right) = if rtl {
            (space::PAGE + insets.leading, space::PAGE)
        } else {
            (space::PAGE, space::PAGE + insets.trailing)
        };
        let mut bar = row()
            .w_full()
            .h(PAGE_HEADER_HEIGHT)
            .pl(left)
            .pr(right)
            .gap(10.)
            .center_y()
            .window_drag()
            .border_sides([0., 0., 1., 0.], c.border_hairline);
        if self.glass {
            bar = bar.fill(c.header_glass);
        } else {
            bar = bar.fill(c.bg_canvas);
        }
        if let Some(key) = self.key {
            bar = bar.key(key);
        }
        if let Some(leading) = self.leading {
            bar = bar.child(leading);
        }
        bar = bar.child(
            text(self.title)
                .role("heading")
                .font(TextStyle {
                    tracking: -0.225,
                    ..TITLE
                })
                .color(c.text_primary)
                .grow(1.)
                .min_w(0.)
                .truncate(),
        );
        if let Some(search) = self.search {
            bar = bar.child(el().max_w(220.).shrink().min_w(0.).child(search));
        }
        if self.actions.is_some() || self.overflow.is_some() {
            let mut slots = row().shrink().gap(6.).center_y();
            if let Some(actions) = self.actions {
                slots = slots.child(actions);
            }
            if let Some(overflow) = self.overflow {
                slots = slots.child(overflow);
            }
            bar = bar.child(slots);
        }
        bar
    }
}

/// Backwards-compatible section heading: same 52px glass chrome as `PageHeader`.
pub struct SectionHeader;
impl SectionHeader {
    pub fn build(c: &Colors, title: String, actions: El) -> El {
        PageHeader::new(title).actions(actions).build(c)
    }
}

/// Wrapped toolbar above a `PageColumn`, centered within 960px.
#[derive(Default)]
pub struct PageToolbar {
    children: Vec<El>,
}
impl PageToolbar {
    pub fn new() -> Self {
        Self::default()
    }
    pub fn child(mut self, child: El) -> Self {
        self.children.push(child);
        self
    }
    pub fn build(self) -> El {
        row()
            .w_full()
            .max_w(960.)
            .self_center()
            .flex_wrap()
            .items_center()
            .gap(8.)
            .px(space::PAGE)
            .pt(12.)
            .pb(8.)
            .children(self.children)
    }
}

/// Centered 960px content column with 24px gutters.
#[derive(Default)]
pub struct PageColumn {
    children: Vec<El>,
}
impl PageColumn {
    pub fn new() -> Self {
        Self::default()
    }
    pub fn child(mut self, child: El) -> Self {
        self.children.push(child);
        self
    }
    pub fn build(self) -> El {
        col()
            .w_full()
            .max_w(960.)
            .self_center()
            .px(space::PAGE)
            .pt(16.)
            .pb(40.)
            .children(self.children)
    }
}

/// Quiet empty state: a 24px muted icon by default, optional subtitle and optional secondary
/// action. A blank detail never leaves an empty gap.
pub struct EmptyState {
    pub illustration: El,
    pub title: String,
    pub detail: Option<String>,
    pub actions: El,
    pub secondary: Option<El>,
}
impl EmptyState {
    pub fn new(glyph: &'static Icon, c: &Colors, title: impl Into<String>) -> Self {
        Self {
            illustration: icon(glyph, 24.).color(c.text_muted),
            title: title.into(),
            detail: None,
            actions: el(),
            secondary: None,
        }
    }
    pub fn detail(mut self, detail: impl Into<String>) -> Self {
        let detail = detail.into();
        self.detail = (!detail.trim().is_empty()).then_some(detail);
        self
    }
    pub fn detail_opt(mut self, detail: Option<String>) -> Self {
        self.detail = detail.filter(|d| !d.trim().is_empty());
        self
    }
    pub fn actions(mut self, actions: El) -> Self {
        self.actions = actions;
        self
    }
    pub fn secondary(mut self, action: El) -> Self {
        self.secondary = Some(action);
        self
    }
    pub fn build(self, c: &Colors) -> El {
        let mut layout = col()
            .grow(1.)
            .min_h(360.)
            .center()
            .gap(12.)
            .px(space::PAGE)
            .child(self.illustration);
        let mut labels = col().items_center().gap(6.).max_w_full().child(
            text(self.title)
                .role("heading")
                .font(TITLE)
                .color(c.text_primary)
                .align(rune::Align::Center)
                .wrap(),
        );
        if let Some(detail) = self.detail {
            labels = labels.child(
                text(detail)
                    .font(BODY)
                    .color(c.text_secondary)
                    .max_w(380.)
                    .align(rune::Align::Center)
                    .wrap()
                    .wrap_anywhere(),
            );
        }
        layout = layout.child(labels);
        let mut actions: Vec<El> = vec![self.actions];
        if let Some(secondary) = self.secondary {
            actions.push(secondary);
        }
        layout.child(row().gap(8.).flex_wrap().justify_center().children(actions))
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum BadgeTone {
    Neutral,
    Accent,
    Warn,
    Danger,
    Gold,
    Success,
    Outline,
}

pub struct Badge {
    label: String,
    tone: BadgeTone,
    icon: Option<&'static Icon>,
    dot: bool,
}
impl Badge {
    pub fn new(label: impl Into<String>) -> Self {
        Self {
            label: label.into(),
            tone: BadgeTone::Neutral,
            icon: None,
            dot: false,
        }
    }
    pub fn tone(mut self, tone: BadgeTone) -> Self {
        self.tone = tone;
        self
    }
    pub fn variant(self, tone: BadgeTone) -> Self {
        self.tone(tone)
    }
    pub fn icon(mut self, icon: &'static Icon) -> Self {
        self.icon = Some(icon);
        self
    }
    pub fn dot(mut self) -> Self {
        self.dot = true;
        self
    }
    pub fn build(self, c: &Colors) -> El {
        let (fill, ink) = match self.tone {
            BadgeTone::Neutral => (c.row_hover, c.text_secondary),
            BadgeTone::Accent => (c.accent_soft, c.accent),
            BadgeTone::Warn => (c.warn_soft, c.warn),
            BadgeTone::Danger => (c.danger_soft, c.danger),
            BadgeTone::Gold => (c.premium_gold_soft, c.premium_gold),
            BadgeTone::Success => (c.success_soft, c.success),
            BadgeTone::Outline => (Color::TRANSPARENT, c.text_secondary),
        };
        let mut face = row()
            .h(18.)
            .px(6.)
            .gap(4.)
            .center()
            .radius(radius::CONTROL)
            .fill(fill)
            .child(text(self.label).font(CAPTION).color(ink));
        if self.tone == BadgeTone::Outline {
            face = face.border(1., c.border_hairline);
        }
        if let Some(glyph) = self.icon {
            face = face.child(icon(glyph, 12.).color(ink).a11y_hidden());
        } else if self.dot {
            face = face.child(el().size(6., 6.).radius(3.).fill(ink));
        }
        face
    }
}

/// A cover overlay badge: readable on any artwork with a `bg-black/75 text-white` scrim.
pub struct CoverOverlayBadge {
    label: String,
    icon: Option<&'static Icon>,
    accent: bool,
}
impl CoverOverlayBadge {
    pub fn new(label: impl Into<String>) -> Self {
        Self {
            label: label.into(),
            icon: None,
            accent: false,
        }
    }
    pub fn icon(mut self, icon: &'static Icon) -> Self {
        self.icon = Some(icon);
        self
    }
    pub fn accent(mut self, on: bool) -> Self {
        self.accent = on;
        self
    }
    pub fn build(self, c: &Colors) -> El {
        let (fill, ink) = if self.accent {
            (c.accent, c.accent_fg)
        } else {
            (Color::BLACK.alpha(0.75), Color::srgb(0xffffff))
        };
        let mut face = row()
            .h(20.)
            .px(6.)
            .gap(4.)
            .center()
            .radius(radius::CONTROL)
            .fill(fill)
            .child(text(self.label).font(CAPTION).color(ink));
        if let Some(glyph) = self.icon {
            face = face.child(icon(glyph, 12.).color(ink).a11y_hidden());
        }
        face
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum BannerTone {
    Info,
    Accent,
    Warn,
    Danger,
    Success,
    Neutral,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum BannerAppearance {
    Banner,
    Card,
}

/// Shared global or inline status banner wrapping `InlineAlert` (`rune_kit::Callout`) with
/// Grimoire tones and an optional compact close button.
pub struct StatusBanner {
    key: Option<String>,
    tone: BannerTone,
    appearance: BannerAppearance,
    title: Option<String>,
    message: Option<String>,
    icon: Option<&'static Icon>,
    action: Option<El>,
    trailing: Option<El>,
    close: Option<TxHandler>,
    close_label: Option<String>,
    role: Option<&'static str>,
    window_chrome: bool,
}
impl StatusBanner {
    pub fn new(tone: BannerTone) -> Self {
        Self {
            key: None,
            tone,
            appearance: BannerAppearance::Banner,
            title: None,
            message: None,
            icon: None,
            action: None,
            trailing: None,
            close: None,
            close_label: None,
            role: None,
            window_chrome: false,
        }
    }
    pub fn info() -> Self {
        Self::new(BannerTone::Info)
    }
    pub fn accent() -> Self {
        Self::new(BannerTone::Accent)
    }
    pub fn warn() -> Self {
        Self::new(BannerTone::Warn)
    }
    pub fn danger() -> Self {
        Self::new(BannerTone::Danger)
    }
    pub fn success() -> Self {
        Self::new(BannerTone::Success)
    }
    pub fn neutral() -> Self {
        Self::new(BannerTone::Neutral)
    }
    pub fn key(mut self, key: impl Into<String>) -> Self {
        self.key = Some(key.into());
        self
    }
    pub fn card(mut self) -> Self {
        self.appearance = BannerAppearance::Card;
        self
    }
    pub fn title(mut self, title: impl Into<String>) -> Self {
        self.title = Some(title.into());
        self
    }
    pub fn message(mut self, message: impl Into<String>) -> Self {
        self.message = Some(message.into());
        self
    }
    pub fn icon(mut self, icon: &'static Icon) -> Self {
        self.icon = Some(icon);
        self
    }
    pub fn action(mut self, action: El) -> Self {
        self.action = Some(action);
        self
    }
    pub fn trailing(mut self, trailing: El) -> Self {
        self.trailing = Some(trailing);
        self
    }
    pub fn role(mut self, role: &'static str) -> Self {
        self.role = Some(role);
        self
    }
    pub fn on_close<S: 'static>(mut self, f: impl Fn(&mut S) + 'static) -> Self {
        let f = Rc::new(f);
        self.close = Some(TxHandler::new(move |s: &mut S, _: &mut Tx| f(s)));
        self
    }
    pub fn close_label(mut self, label: impl Into<String>) -> Self {
        self.close_label = Some(label.into());
        self
    }
    /// Mark this as a top-of-window banner: reserves the OS window-button inset and drags the
    /// window from its empty areas.
    pub fn window_chrome(mut self) -> Self {
        self.window_chrome = true;
        self
    }
    pub fn build(self, c: &Colors, kit: &Kit) -> El {
        let variant = match self.tone {
            BannerTone::Info | BannerTone::Accent => CalloutVariant::Info,
            BannerTone::Warn => CalloutVariant::Warning,
            BannerTone::Danger => CalloutVariant::Danger,
            BannerTone::Success => CalloutVariant::Success,
            BannerTone::Neutral => CalloutVariant::Neutral,
        };
        let appearance = if self.appearance == BannerAppearance::Card {
            CalloutAppearance::Card
        } else {
            CalloutAppearance::Banner
        };
        let role = self.role.unwrap_or(if self.tone == BannerTone::Danger {
            "alert"
        } else {
            "status"
        });
        let mut alert = Callout::new()
            .variant(variant)
            .appearance(appearance)
            .role(role)
            .wrap_anywhere();
        if let Some(title) = self.title {
            alert = alert.title(title);
        }
        if let Some(message) = self.message {
            alert = alert.description(message);
        }
        if let Some(icon) = self.icon {
            alert = alert.icon(icon);
        }
        let mut trailing = row().gap(6.).center_y();
        let mut any_trailing = false;
        if let Some(action) = self.action {
            trailing = trailing.child(action);
            any_trailing = true;
        }
        if let Some(el) = self.trailing {
            trailing = trailing.child(el);
            any_trailing = true;
        }
        if let Some(close) = self.close {
            let label = self
                .close_label
                .unwrap_or_else(|| rune::labels::label(rune::Label::Close));
            let face = el()
                .size(20., 20.)
                .center()
                .radius(radius::CONTROL)
                .hover_fill(c.row_hover)
                .focus_ring(2., 0., c.focus_ring)
                .child(icon(&icons::CLOSE, 14.).color(c.text_secondary).a11y_hidden());
            let button = HeadlessButton::new(face).label(label).on_press(close).build();
            trailing = trailing.child(button);
            any_trailing = true;
        }
        if any_trailing {
            alert = alert.trailing(trailing);
        }
        let mut built = alert.build(kit);
        if appearance == CalloutAppearance::Banner {
            built = built.min_h(32.);
        }
        if self.window_chrome && appearance == CalloutAppearance::Banner {
            let (left, right) = super::content_chrome_padding();
            built = built
                .pl(12. + left)
                .pr(12. + right)
                .window_drag();
        }
        if let Some(key) = self.key {
            built = built.key(key);
        }
        built
    }
}

/// Determinate or indeterminate progress bar with `role="progressbar"`.
pub struct ProgressBar {
    value: Option<f32>,
    label: Option<String>,
    height: f32,
    color: Option<Color>,
    essential: bool,
}
impl ProgressBar {
    pub fn new(value: Option<f32>) -> Self {
        Self {
            value,
            label: None,
            height: 4.,
            color: None,
            essential: false,
        }
    }
    pub fn determinate(value: f32) -> Self {
        Self::new(Some(value))
    }
    pub fn indeterminate() -> Self {
        Self::new(None)
    }
    pub fn label(mut self, label: impl Into<String>) -> Self {
        self.label = Some(label.into());
        self
    }
    pub fn height(mut self, height: f32) -> Self {
        self.height = height;
        self
    }
    pub fn color(mut self, color: Color) -> Self {
        self.color = Some(color);
        self
    }
    pub fn essential(mut self, on: bool) -> Self {
        self.essential = on;
        self
    }
    pub fn build(self, c: &Colors) -> El {
        let value = self.value.map(|v| if v.is_nan() { 0. } else { v.clamp(0., 1.) });
        let mut root = col().role("progressbar").w_full().gap(4.);
        if let Some(label) = &self.label {
            root = root.label(label.clone());
        }
        root = match value {
            Some(v) => root
                .range_value((f64::from(v) * 1e4).round() / 1e4, 0.0, 1.0)
                .a11y_value(format!("{}%", (v * 100.).round())),
            None => root,
        };
        let fill = self.color.unwrap_or(c.accent);
        let mut track = row()
            .w_full()
            .h(self.height)
            .radius(self.height / 2.)
            .fill(c.control_bg_hover)
            .clip_rounded(self.height / 2.);
        let bar = el()
            .h_full()
            .radius(self.height / 2.)
            .fill(fill);
        track = track.child(match value {
            Some(v) => bar.w_frac(v),
            None => bar.w_frac(0.25).looping(
                LoopSpec::slide(1.4, [-1.0, 0.0], [4.0, 0.0])
                    .fps(30.)
                    .essential(self.essential),
            ),
        });
        root.child(track.a11y_hidden())
    }
}

/// A cover frame with optional image content and a quiet fallback glyph.
pub struct BookCover {
    width: f32,
    height: f32,
    radius: f32,
    content: Option<El>,
}
impl BookCover {
    pub fn new(width: f32, height: f32) -> Self {
        Self {
            width,
            height,
            radius: radius::SURFACE,
            content: None,
        }
    }
    pub fn radius(mut self, radius: f32) -> Self {
        self.radius = radius;
        self
    }
    pub fn content(mut self, content: El) -> Self {
        self.content = Some(content);
        self
    }
    pub fn build(self, c: &Colors) -> El {
        let mut face = el()
            .size(self.width, self.height)
            .radius(self.radius)
            .clip_rounded(self.radius)
            .fill(c.bg_surface)
            .center();
        face = face.child(self.content.unwrap_or_else(|| {
            let glyph = (self.width.min(self.height) * 0.22).clamp(16., 32.);
            icon(&icons::BOOK_OPEN, glyph)
                .color(c.text_muted)
                .a11y_hidden()
        }));
        face
    }
}

/// 36×48 list thumbnail, the one list cover size across Activity, History and Downloads.
pub struct CoverThumb {
    width: f32,
    height: f32,
    content: Option<El>,
}
impl CoverThumb {
    pub fn new(content: Option<El>) -> Self {
        Self {
            width: 36.,
            height: 48.,
            content,
        }
    }
    pub fn image(content: El) -> Self {
        Self::new(Some(content))
    }
    pub fn width(mut self, width: f32) -> Self {
        self.width = width;
        self
    }
    pub fn height(mut self, height: f32) -> Self {
        self.height = height;
        self
    }
    pub fn build(self, c: &Colors) -> El {
        let mut face = el()
            .size(self.width, self.height)
            .radius(radius::CONTROL)
            .clip_rounded(radius::CONTROL)
            .fill(c.bg_surface)
            .center();
        face = face.child(self.content.unwrap_or_else(|| {
            icon(&icons::BOOK_OPEN, 14.)
                .color(c.text_muted)
                .a11y_hidden()
        }));
        face
    }
}

/// The shared grid cover card: 2:3 cover, 2-line title clamp, hover brightness, hover-only
/// quick-play accent circle, bottom progress bar, overlay badges and a layout-stable ring.
pub struct BookCard {
    pub title: String,
    pub cover: El,
    pub width: f32,
    pub subtitle: Option<String>,
    pub progress: Option<f32>,
    pub badges: Vec<El>,
    pub end_badges: Vec<El>,
    pub selected: bool,
    pub key: Option<String>,
    quick_play: Option<(String, TxHandler)>,
}
impl BookCard {
    pub fn new(title: impl Into<String>, cover: El) -> Self {
        Self {
            title: title.into(),
            cover,
            width: 164.,
            subtitle: None,
            progress: None,
            badges: Vec::new(),
            end_badges: Vec::new(),
            selected: false,
            key: None,
            quick_play: None,
        }
    }
    pub fn width(mut self, width: f32) -> Self {
        self.width = width;
        self
    }
    pub fn subtitle(mut self, subtitle: impl Into<String>) -> Self {
        self.subtitle = Some(subtitle.into());
        self
    }
    pub fn progress(mut self, progress: f32) -> Self {
        self.progress = Some(progress.clamp(0., 1.));
        self
    }
    pub fn badge(mut self, badge: El) -> Self {
        self.badges.push(badge);
        self
    }
    pub fn end_badge(mut self, badge: El) -> Self {
        self.end_badges.push(badge);
        self
    }
    pub fn selected(mut self, selected: bool) -> Self {
        self.selected = selected;
        self
    }
    pub fn key(mut self, key: impl Into<String>) -> Self {
        self.key = Some(key.into());
        self
    }
    pub fn quick_play<M>(
        mut self,
        label: impl Into<String>,
        action: impl IntoPressHandler<M>,
    ) -> Self {
        self.quick_play = Some((label.into(), action.into_tx_handler()));
        self
    }
    pub fn build<M>(self, c: &Colors, open: impl IntoPressHandler<M>) -> El {
        let width = self.width;
        let cover_h = (width * 1.5).round();
        let mut cover = el()
            .w(width)
            .h(cover_h)
            .radius(radius::SURFACE)
            .clip_rounded(radius::SURFACE)
            .fill(c.bg_surface)
            .center()
            .hover_brightness(1.1)
            .child(self.cover);
        if self.selected {
            cover = cover.box_shadow(Shadow {
                spread: 2.,
                color: c.accent,
                ..Default::default()
            });
        }
        if !self.badges.is_empty() {
            cover = cover.child(
                row()
                    .absolute(8., 8.)
                    .gap(4.)
                    .max_w(width - 16.)
                    .flex_wrap()
                    .children(self.badges),
            );
        }
        if !self.end_badges.is_empty() {
            cover = cover.child(
                row()
                    .absolute(0., 8.)
                    .w(width)
                    .justify_end()
                    .pr(8.)
                    .gap(4.)
                    .children(self.end_badges),
            );
        }
        if let Some(progress) = self.progress {
            cover = cover.child(
                el().absolute(0., cover_h - 3.)
                    .w(width)
                    .h(3.)
                    .fill(Color::BLACK.alpha(0.45))
                    .child(el().h_full().w_frac(progress).fill(c.accent)),
            );
        }
        let mut face = col().w(width).gap(8.);
        face = face.child(cover);
        face = face.child(
            text(self.title.clone())
                .dir(Direction::Auto)
                .font(TextStyle {
                    weight: 500.,
                    ..META
                })
                .color(c.text_primary)
                .max_lines(2)
                .wrap()
                .wrap_anywhere()
                .w_full(),
        );
        if let Some(subtitle) = self.subtitle {
            face = face.child(
                text(subtitle)
                    .dir(Direction::Auto)
                    .font(CAPTION)
                    .color(c.text_secondary)
                    .truncate()
                    .w_full(),
            );
        }
        let mut card = col().w(width).hover_group().focus_within_ring(2., 2., c.focus_ring);
        let mut main = HeadlessButton::new(face)
            .label(self.title)
            .on_press(open)
            .build();
        if let Some(key) = &self.key {
            main = main.key(format!("{key}-open"));
        }
        card = card.child(main);
        if let Some((label, handler)) = self.quick_play {
            let face = el()
                .size(32., 32.)
                .radius(16.)
                .center()
                .fill(c.accent)
                .hover_fill(c.accent_strong)
                .group_opacity(0.0, 1.0)
                .focus_ring(2., 2., c.focus_ring)
                .child(icon(&icons::PLAY, 14.).color(c.accent_fg).a11y_hidden());
            let button = HeadlessButton::new(face)
                .label(label)
                .on_press(handler)
                .build()
                .absolute(width - 40., cover_h - 40.);
            card = card.child(button);
        }
        if let Some(key) = self.key {
            card = card.key(key);
        }
        card
    }
}

/// A quiet surface panel: 10px radius, `bg_surface`, padding, no border unless outlined.
pub struct Card {
    child: Option<El>,
    padding: f32,
    outlined: bool,
    key: Option<String>,
}
impl Default for Card {
    fn default() -> Self {
        Self::new()
    }
}
impl Card {
    pub fn new() -> Self {
        Self {
            child: None,
            padding: 16.,
            outlined: false,
            key: None,
        }
    }
    pub fn padding(mut self, padding: f32) -> Self {
        self.padding = padding;
        self
    }
    pub fn outlined(mut self, outlined: bool) -> Self {
        self.outlined = outlined;
        self
    }
    pub fn key(mut self, key: impl Into<String>) -> Self {
        self.key = Some(key.into());
        self
    }
    pub fn child(mut self, child: El) -> Self {
        self.child = Some(child);
        self
    }
    pub fn build(self, c: &Colors) -> El {
        let mut card = col()
            .w_full()
            .radius(radius::SURFACE)
            .fill(c.bg_surface)
            .padding(self.padding);
        if self.outlined {
            card = card.border(1., c.border_hairline);
        }
        if let Some(key) = self.key {
            card = card.key(key);
        }
        if let Some(child) = self.child {
            card = card.child(child);
        }
        card
    }
}

/// A reader theme preview swatch: sample background/foreground with an accent selection ring.
pub struct ThemeSwatch {
    label: String,
    background: Color,
    foreground: Color,
    selected: bool,
    key: Option<String>,
}
impl ThemeSwatch {
    pub fn new(label: impl Into<String>, background: Color, foreground: Color) -> Self {
        Self {
            label: label.into(),
            background,
            foreground,
            selected: false,
            key: None,
        }
    }
    pub fn selected(mut self, selected: bool) -> Self {
        self.selected = selected;
        self
    }
    pub fn key(mut self, key: impl Into<String>) -> Self {
        self.key = Some(key.into());
        self
    }
    pub fn build<M>(self, c: &Colors, action: impl IntoPressHandler<M>) -> El {
        let sample = el()
            .w(56.)
            .h(38.)
            .radius(radius::CONTROL)
            .fill(self.background)
            .center()
            .border(
                if self.selected { 2. } else { 1. },
                if self.selected {
                    c.accent
                } else {
                    c.border_hairline
                },
            )
            .child(
                text("Aa")
                    .font(TextStyle {
                        weight: 600.,
                        ..BODY
                    })
                    .color(self.foreground),
            );
        let face = col()
            .items_center()
            .gap(6.)
            .px(6.)
            .py(6.)
            .radius(radius::SURFACE)
            .hover_fill(c.row_hover)
            .focus_ring(2., 2., c.focus_ring)
            .child(sample)
            .child(
                text(self.label.clone())
                    .font(META)
                    .color(c.text_primary),
            );
        let mut built = HeadlessButton::new(face)
            .label(self.label)
            .pressed(self.selected)
            .on_press(action)
            .build();
        if let Some(key) = self.key {
            built = built.key(key);
        }
        built
    }
}
