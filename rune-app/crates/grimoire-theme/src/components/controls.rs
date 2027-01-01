//! Buttons, fields, switches, checkboxes, segmented tabs and filter controls.
use crate::icons;
use crate::{BODY, CAPTION, Colors, META, radius};
use rune::{Color, El, Icon, IntoPressHandler, LoopSpec, Shadow, TextEdit, TextStyle, el, icon, row, text};
use rune_headless::{Button as HeadlessButton, Checkbox as HeadlessCheckbox, Switch as HeadlessSwitch};
use rune_kit::TextInput;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ToggleTone {
    Accent,
    Warn,
}

impl ToggleTone {
    fn color(self, c: &Colors) -> Color {
        match self {
            Self::Accent => c.accent,
            Self::Warn => c.warn,
        }
    }
    fn soft(self, c: &Colors) -> Color {
        match self {
            Self::Accent => c.accent_soft,
            Self::Warn => c.warn_soft,
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ActionSize {
    Sm,
    Md,
    Lg,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum ActionVariant {
    Primary,
    Secondary,
    Ghost,
    Danger,
    Control,
}

#[derive(Clone, Copy)]
pub struct ActionButton {
    variant: ActionVariant,
    size: ActionSize,
    leading: Option<&'static Icon>,
    trailing: Option<&'static Icon>,
    loading: bool,
    disabled: bool,
    selected: bool,
    key: Option<&'static str>,
}

impl ActionButton {
    const fn new(variant: ActionVariant) -> Self {
        Self {
            variant,
            size: ActionSize::Md,
            leading: None,
            trailing: None,
            loading: false,
            disabled: false,
            selected: false,
            key: None,
        }
    }
    #[allow(non_upper_case_globals)]
    pub const Primary: Self = Self::new(ActionVariant::Primary);
    #[allow(non_upper_case_globals)]
    pub const Secondary: Self = Self::new(ActionVariant::Secondary);
    #[allow(non_upper_case_globals)]
    pub const Ghost: Self = Self::new(ActionVariant::Ghost);
    #[allow(non_upper_case_globals)]
    pub const Danger: Self = Self::new(ActionVariant::Danger);
    #[allow(non_upper_case_globals)]
    pub const Control: Self = Self::new(ActionVariant::Control);

    pub fn size(mut self, size: ActionSize) -> Self {
        self.size = size;
        self
    }
    pub fn sm(mut self) -> Self {
        self.size = ActionSize::Sm;
        self
    }
    pub fn md(mut self) -> Self {
        self.size = ActionSize::Md;
        self
    }
    pub fn lg(mut self) -> Self {
        self.size = ActionSize::Lg;
        self
    }
    pub fn leading_icon(mut self, glyph: &'static Icon) -> Self {
        self.leading = Some(glyph);
        self
    }
    pub fn trailing_icon(mut self, glyph: &'static Icon) -> Self {
        self.trailing = Some(glyph);
        self
    }
    pub fn loading(mut self, on: bool) -> Self {
        self.loading = on;
        self
    }
    pub fn disabled(mut self, on: bool) -> Self {
        self.disabled = on;
        self
    }
    pub fn selected(mut self, on: bool) -> Self {
        self.selected = on;
        self
    }
    pub fn key(mut self, key: &'static str) -> Self {
        self.key = Some(key);
        self
    }

    pub fn build<M>(
        self,
        c: &Colors,
        label: String,
        action: impl IntoPressHandler<M>,
    ) -> El {
        let (height, padding_x, font, icon_size) = match self.size {
            ActionSize::Sm => (28., 10., META, 14.),
            ActionSize::Md => (32., 12., META, 14.),
            ActionSize::Lg => (36., 16., BODY, 16.),
        };
        let label_font = TextStyle {
            weight: 500.,
            ..font
        };
        let (fill, ink, hover, border, hover_border, hover_ink, shadow) = match self.variant {
            ActionVariant::Primary => (
                c.accent,
                c.accent_fg,
                c.accent_strong,
                Color::TRANSPARENT,
                Color::TRANSPARENT,
                c.accent_fg,
                None,
            ),
            ActionVariant::Secondary => (
                c.bg_surface,
                c.text_primary,
                c.bg_surface_hover,
                c.border_hairline,
                c.border_strong,
                c.text_primary,
                None,
            ),
            ActionVariant::Ghost => (
                if self.selected {
                    c.accent_soft
                } else {
                    Color::TRANSPARENT
                },
                if self.selected {
                    c.accent
                } else {
                    c.text_secondary
                },
                if self.selected {
                    c.accent_soft
                } else {
                    c.row_hover
                },
                Color::TRANSPARENT,
                Color::TRANSPARENT,
                if self.selected {
                    c.accent
                } else {
                    c.text_primary
                },
                None,
            ),
            ActionVariant::Danger => (
                c.danger,
                c.danger_fg,
                c.danger.brightness(0.9),
                Color::TRANSPARENT,
                Color::TRANSPARENT,
                c.danger_fg,
                None,
            ),
            ActionVariant::Control => (
                if self.selected { c.accent_soft } else { c.control_bg },
                if self.selected { c.accent } else { c.text_primary },
                if self.selected {
                    c.accent_soft
                } else {
                    c.control_bg_hover
                },
                if self.selected {
                    c.accent.alpha(0.5)
                } else {
                    c.control_border
                },
                if self.selected {
                    c.accent.alpha(0.5)
                } else {
                    c.control_border_hover
                },
                if self.selected { c.accent } else { c.text_primary },
                Some(c.control_shadow),
            ),
        };
        let ghost = matches!(self.variant, ActionVariant::Ghost);
        let mut face = row()
            .h(height)
            .px(padding_x)
            .gap(6.)
            .center()
            .radius(radius::CONTROL)
            .fill(fill)
            .hover_fill(hover)
            .focus_ring(2., 1., c.focus_ring);
        if border.a > 0. || matches!(self.variant, ActionVariant::Secondary | ActionVariant::Control) {
            face = face.border(1., border).hover_border(hover_border);
        }
        if let Some(shadow) = shadow {
            face = face.box_shadow(shadow);
        }
        if ghost {
            face = face.hover_group();
        }
        let ink_el = |glyph: &'static Icon| {
            let e = icon(glyph, icon_size).color(ink).a11y_hidden();
            if ghost {
                e.group_color(hover_ink)
            } else {
                e
            }
        };
        if self.loading {
            face = face.child(
                icon(&icons::LOADER, icon_size)
                    .color(ink)
                    .looping(LoopSpec::rotation(0.9))
                    .a11y_hidden(),
            );
        } else if let Some(glyph) = self.leading {
            face = face.child(ink_el(glyph));
        }
        let label_el = text(label.clone())
            .truncate()
            .font(label_font)
            .color(ink);
        face = face.child(if ghost { label_el.group_color(hover_ink) } else { label_el });
        if let Some(glyph) = self.trailing {
            face = face.child(ink_el(glyph));
        }
        if self.disabled {
            face = face.opacity(0.5);
        }
        let mut builder = HeadlessButton::new(face)
            .label(label)
            .disabled(self.disabled)
            .on_press(action);
        if self.selected {
            builder = builder.pressed(true);
        }
        let mut built = builder.build();
        if let Some(key) = self.key {
            built = built.key(key);
        }
        built
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum IconButtonKind {
    Ghost,
    Control,
    Secondary,
    Primary,
    Danger,
}

pub struct IconButton {
    icon: &'static Icon,
    label: String,
    kind: IconButtonKind,
    size: ActionSize,
    tooltip: Option<String>,
    mirror_rtl: bool,
    disabled: bool,
    key: Option<String>,
}

impl IconButton {
    pub fn new(icon: &'static Icon, label: impl Into<String>) -> Self {
        Self {
            icon,
            label: label.into(),
            kind: IconButtonKind::Ghost,
            size: ActionSize::Md,
            tooltip: None,
            mirror_rtl: false,
            disabled: false,
            key: None,
        }
    }
    pub fn variant(mut self, kind: IconButtonKind) -> Self {
        self.kind = kind;
        self
    }
    pub fn size(mut self, size: ActionSize) -> Self {
        self.size = size;
        self
    }
    pub fn tooltip(mut self, text: impl Into<String>) -> Self {
        self.tooltip = Some(text.into());
        self
    }
    pub fn mirror_in_rtl(mut self, on: bool) -> Self {
        self.mirror_rtl = on;
        self
    }
    pub fn disabled(mut self, on: bool) -> Self {
        self.disabled = on;
        self
    }
    pub fn key(mut self, key: impl Into<String>) -> Self {
        self.key = Some(key.into());
        self
    }

    pub fn build<M>(self, c: &Colors, action: impl IntoPressHandler<M>) -> El {
        let (side, icon_size) = match self.size {
            ActionSize::Sm => (28., 16.),
            ActionSize::Md => (32., 16.),
            ActionSize::Lg => (36., 18.),
        };
        let (fill, ink, hover, border, hover_border, shadow) = match self.kind {
            IconButtonKind::Ghost => (
                Color::TRANSPARENT,
                c.text_secondary,
                c.row_hover,
                Color::TRANSPARENT,
                Color::TRANSPARENT,
                None,
            ),
            IconButtonKind::Control => (
                c.control_bg,
                c.text_primary,
                c.control_bg_hover,
                c.control_border,
                c.control_border_hover,
                Some(c.control_shadow),
            ),
            IconButtonKind::Secondary => (
                c.bg_surface,
                c.text_primary,
                c.bg_surface_hover,
                c.border_hairline,
                c.border_strong,
                None,
            ),
            IconButtonKind::Primary => (
                c.accent,
                c.accent_fg,
                c.accent_strong,
                Color::TRANSPARENT,
                Color::TRANSPARENT,
                None,
            ),
            IconButtonKind::Danger => (
                c.danger_soft,
                c.danger,
                c.danger_soft,
                Color::TRANSPARENT,
                Color::TRANSPARENT,
                None,
            ),
        };
        let mut face = el()
            .size(side, side)
            .center()
            .radius(radius::CONTROL)
            .fill(fill)
            .hover_fill(hover)
            .focus_ring(2., 1., c.focus_ring)
            .child(icon(self.icon, icon_size).color(ink).a11y_hidden());
        if border.a > 0. || matches!(self.kind, IconButtonKind::Control | IconButtonKind::Secondary) {
            face = face.border(1., border).hover_border(hover_border);
        }
        if let Some(shadow) = shadow {
            face = face.box_shadow(shadow);
        }
        if self.mirror_rtl {
            face = face.mirror_in_rtl();
        }
        if self.disabled {
            face = face.opacity(0.5);
        }
        let help = self.tooltip.unwrap_or_else(|| self.label.clone());
        let mut built = HeadlessButton::new(face)
            .label(self.label)
            .disabled(self.disabled)
            .on_press(action)
            .build()
            .help(help);
        if let Some(key) = self.key {
            built = built.key(key);
        }
        built
    }
}

/// Shared text field form (a configured `rune_kit::TextInput`). Use `TextFieldExt` for
/// helper/error copy, or `rune_kit::Field` around it for a visible label.
pub type TextField = TextInput;

pub trait TextFieldExt {
    fn helper(self, text: impl Into<String>) -> Self;
    fn error_text(self, text: impl Into<String>) -> Self;
}

impl TextFieldExt for TextInput {
    fn helper(self, text: impl Into<String>) -> Self {
        self.description(text)
    }
    fn error_text(self, text: impl Into<String>) -> Self {
        self.invalid(true).description(text)
    }
}

/// Secure PIN field with the lock glyph and the consistent 32px field chrome.
pub struct PinInput;
impl PinInput {
    pub fn field(edit: &TextEdit, label: &str, max_len: usize) -> TextInput {
        SearchInput::secure(edit, label)
            .leading_icon(&icons::LOCK)
            .max_len(max_len)
    }
}

pub struct SearchInput;
impl SearchInput {
    /// Search field with the search glyph and a clear button by default.
    pub fn field(edit: &TextEdit, label: &str) -> TextInput {
        TextInput::new(edit)
            .leading_icon(&rune_kit::glyphs::SEARCH)
            .placeholder(label)
            .label(label)
            .height(32.)
            .clear_button()
    }
    pub fn search(edit: &TextEdit, label: &str) -> TextInput {
        Self::field(edit, label)
    }
    /// Labelled form field, consistent with search fields but without the clear glyph.
    pub fn text(edit: &TextEdit, label: &str) -> TextInput {
        TextInput::new(edit)
            .placeholder(label)
            .label(label)
            .height(32.)
    }
    pub fn secure(edit: &TextEdit, label: &str) -> TextInput {
        Self::text(edit, label).secure()
    }
}

fn switch_track(c: &Colors, checked: bool, tone: ToggleTone) -> El {
    let track_fill = if checked {
        tone.color(c)
    } else {
        c.control_border_hover
    };
    let track = row()
        .size(32., 18.)
        .padding(2.)
        .radius(9.)
        .center_y()
        .fill(track_fill);
    let track = if checked {
        track.justify_end()
    } else {
        track.justify_start()
    };
    track.child(
        el().size(14., 14.)
            .radius(7.)
            .fill(Color::WHITE)
            .box_shadow(Shadow {
                y: 1.,
                blur: 2.,
                spread: 0.,
                color: Color::BLACK.alpha(0.22),
                ..Default::default()
            }),
    )
}

/// The one shared 32×18 switch (14pt thumb, quiet `control_border_hover` off track).
pub struct Switch {
    checked: bool,
    tone: ToggleTone,
    disabled: bool,
}
impl Switch {
    pub fn new(checked: bool) -> Self {
        Self {
            checked,
            tone: ToggleTone::Accent,
            disabled: false,
        }
    }
    pub fn tone(mut self, tone: ToggleTone) -> Self {
        self.tone = tone;
        self
    }
    pub fn disabled(mut self, on: bool) -> Self {
        self.disabled = on;
        self
    }
    pub fn build<S: 'static>(
        self,
        c: &Colors,
        label: impl Into<String>,
        toggle: impl Fn(&mut S) + 'static,
    ) -> El {
        let label = label.into();
        let face = switch_track(c, self.checked, self.tone).focus_ring(2., 2., c.focus_ring);
        let face = if self.disabled { face.opacity(0.5) } else { face };
        HeadlessSwitch::new(self.checked, face)
            .label(label)
            .disabled(self.disabled)
            .on_toggle(toggle)
            .build()
    }
}

pub struct ToggleRow {
    pub label: String,
    pub checked: bool,
    pub glyph: &'static Icon,
    pub compact: bool,
}
impl ToggleRow {
    pub fn build<S: 'static>(self, c: &Colors, toggle: impl Fn(&mut S) + 'static) -> El {
        self.build_with_tone(c, ToggleTone::Accent, toggle)
    }
    pub fn build_with_tone<S: 'static>(
        self,
        c: &Colors,
        tone: ToggleTone,
        toggle: impl Fn(&mut S) + 'static,
    ) -> El {
        let face = toggle_row_face(
            c,
            &self.label,
            self.checked,
            self.glyph,
            self.compact,
            tone,
        );
        HeadlessSwitch::new(self.checked, face)
            .label(self.label)
            .on_toggle(toggle)
            .build()
    }
}

pub struct StatusToggle {
    pub label: String,
    pub checked: bool,
    pub glyph: &'static Icon,
    pub compact: bool,
    pub tone: ToggleTone,
    pub tooltip: String,
}
impl StatusToggle {
    pub fn build<S: 'static>(self, c: &Colors, toggle: impl Fn(&mut S) + 'static) -> El {
        let face = toggle_row_face(c, &self.label, self.checked, self.glyph, self.compact, self.tone)
            .help(self.tooltip.clone());
        HeadlessSwitch::new(self.checked, face)
            .label(self.label)
            .description(self.tooltip)
            .on_toggle(toggle)
            .build()
    }
}

fn toggle_row_face(
    c: &Colors,
    label: &str,
    checked: bool,
    glyph: &'static Icon,
    compact: bool,
    tone: ToggleTone,
) -> El {
    let active = tone.color(c);
    let icon_color = if checked { active } else { c.text_secondary };
    let mut face = row()
        .w_full()
        .h(32.)
        .gap(10.)
        .center_y()
        .radius(radius::CONTROL)
        .hover_fill(c.row_hover)
        .focus_ring(2., 1., c.focus_ring);
    if compact {
        face = face.center();
    } else {
        face = face.px(10.);
    }
    if checked {
        face = face.fill(tone.soft(c));
    }
    face = face.hover_group().child(
        icon(glyph, 17.)
            .color(icon_color)
            .group_color(if checked { active } else { c.text_primary })
            .a11y_hidden(),
    );
    if compact && checked {
        face = face.child(
            el().key("checked-marker")
                .size(7., 7.)
                .radius(3.5)
                .fill(if tone == ToggleTone::Warn { c.warn } else { c.text_primary })
                .absolute(3., 4.),
        );
    }
    if !compact {
        face = face
            .child(
                text(label.to_owned())
                    .grow(1.)
                    .min_w(0.)
                    .truncate()
                    .font(BODY)
                    .color(if checked { active } else { c.text_secondary })
                    .group_color(if checked { active } else { c.text_primary }),
            )
            .child(switch_track(c, checked, tone));
    }
    face
}

fn checkbox_box(c: &Colors, checked: bool, indeterminate: bool) -> El {
    let on = checked || indeterminate;
    let mut box_el = el().size(16., 16.).radius(4.).center();
    if on {
        box_el = box_el.fill(c.accent).border(1., c.accent);
    } else {
        box_el = box_el.fill(c.bg_surface).border(1., c.border_strong);
    }
    if indeterminate {
        box_el = box_el.child(icon(&icons::MINUS, 12.).color(c.accent_fg).a11y_hidden());
    } else if checked {
        box_el = box_el.child(icon(&icons::CHECK, 12.).color(c.accent_fg).a11y_hidden());
    }
    box_el
}

pub struct Checkbox {
    checked: bool,
    indeterminate: bool,
    label: Option<String>,
    description: Option<String>,
    disabled: bool,
}
impl Checkbox {
    pub fn new(checked: bool) -> Self {
        Self {
            checked,
            indeterminate: false,
            label: None,
            description: None,
            disabled: false,
        }
    }
    pub fn indeterminate(mut self, on: bool) -> Self {
        self.indeterminate = on;
        self
    }
    pub fn label(mut self, label: impl Into<String>) -> Self {
        self.label = Some(label.into());
        self
    }
    pub fn description(mut self, description: impl Into<String>) -> Self {
        self.description = Some(description.into());
        self
    }
    pub fn disabled(mut self, on: bool) -> Self {
        self.disabled = on;
        self
    }
    pub fn build<S: 'static>(self, c: &Colors, toggle: impl Fn(&mut S) + 'static) -> El {
        let mut root = row().min_h(24.).gap(8.).center_y().focus_ring(2., 1., c.focus_ring);
        root = root.child(checkbox_box(c, self.checked, self.indeterminate));
        if let Some(label) = self.label.clone() {
            root = root.child(col_labels(label, self.description.clone(), c, META));
        }
        if self.disabled {
            root = root.opacity(0.5);
        }
        let mut cb = HeadlessCheckbox::new(self.checked, root)
            .indeterminate(self.indeterminate)
            .disabled(self.disabled)
            .on_toggle(toggle)
            .build();
        if let Some(label) = self.label {
            cb = cb.label(label);
        }
        cb
    }
}

fn col_labels(label: String, description: Option<String>, c: &Colors, font: TextStyle) -> El {
    let mut body = rune::col().min_w(0.).gap(2.).child(
        text(label)
            .font(font)
            .color(c.text_primary)
            .wrap(),
    );
    if let Some(description) = description.filter(|d| !d.trim().is_empty()) {
        body = body.child(text(description).font(META).color(c.text_secondary).wrap());
    }
    body
}

/// A full-row checkbox with label, optional description, hover fill and whole-row click.
pub struct CheckboxRow {
    checked: bool,
    indeterminate: bool,
    label: String,
    description: Option<String>,
    disabled: bool,
    key: Option<String>,
}
impl CheckboxRow {
    pub fn new(label: impl Into<String>, checked: bool) -> Self {
        Self {
            checked,
            indeterminate: false,
            label: label.into(),
            description: None,
            disabled: false,
            key: None,
        }
    }
    pub fn indeterminate(mut self, on: bool) -> Self {
        self.indeterminate = on;
        self
    }
    pub fn description(mut self, description: impl Into<String>) -> Self {
        self.description = Some(description.into());
        self
    }
    pub fn disabled(mut self, on: bool) -> Self {
        self.disabled = on;
        self
    }
    pub fn key(mut self, key: impl Into<String>) -> Self {
        self.key = Some(key.into());
        self
    }
    pub fn build<S: 'static>(self, c: &Colors, toggle: impl Fn(&mut S) + 'static) -> El {
        let mut face = row()
            .w_full()
            .min_h(36.)
            .px(8.)
            .py(6.)
            .gap(10.)
            .center_y()
            .radius(radius::CONTROL)
            .hover_fill(c.row_hover)
            .focus_ring(2., 1., c.focus_ring)
            .child(checkbox_box(c, self.checked, self.indeterminate))
            .child(col_labels(self.label.clone(), self.description, c, BODY));
        if self.disabled {
            face = face.opacity(0.5);
        }
        let mut cb = HeadlessCheckbox::new(self.checked, face)
            .indeterminate(self.indeterminate)
            .label(self.label)
            .disabled(self.disabled)
            .on_toggle(toggle)
            .build();
        if let Some(key) = self.key {
            cb = cb.key(key);
        }
        cb
    }
}

pub struct SegmentedTabs {
    labels: Vec<String>,
    selected: Option<usize>,
    key: Option<String>,
}
impl SegmentedTabs {
    pub fn new<S: AsRef<str>>(labels: &[S], selected: Option<usize>) -> Self {
        Self {
            labels: labels.iter().map(|l| l.as_ref().to_owned()).collect(),
            selected,
            key: None,
        }
    }
    pub fn key(mut self, key: impl Into<String>) -> Self {
        self.key = Some(key.into());
        self
    }
    pub fn build<S: 'static>(
        self,
        c: &Colors,
        on_select: impl Fn(&mut S, usize) + 'static,
    ) -> El {
        let on_select: SegmentPick<S> = std::rc::Rc::new(on_select);
        let mut track = row()
            .h(32.)
            .padding(2.)
            .gap(2.)
            .center_y()
            .radius(radius::SURFACE)
            .fill(c.bg_surface);
        for (index, label) in self.labels.iter().enumerate() {
            let active = self.selected == Some(index);
            let face = row()
                .h(28.)
                .px(10.)
                .center()
                .radius(radius::CONTROL)
                .fill(if active {
                    c.bg_elevated
                } else {
                    Color::TRANSPARENT
                })
                .hover_fill(if active {
                    c.bg_elevated
                } else {
                    c.row_hover
                })
                .focus_ring(2., -2., c.focus_ring)
                .child(
                    text(label.clone())
                        .font(META)
                        .color(if active {
                            c.text_primary
                        } else {
                            c.text_secondary
                        }),
                );
            let pick = on_select.clone();
            let mut button = HeadlessButton::new(face)
                .label(label.clone())
                .pressed(active)
                .on_press(move |s: &mut S| pick(s, index))
                .build();
            if active {
                button = button.box_shadow(Shadow {
                    y: 1.,
                    blur: 2.,
                    spread: 0.,
                    color: Color::BLACK.alpha(0.18),
                    ..Default::default()
                });
            }
            track = track.child(button);
        }
        if let Some(key) = self.key {
            track = track.key(key);
        }
        track
    }
}

type SegmentPick<S> = std::rc::Rc<dyn Fn(&mut S, usize)>;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum FilterChipState {
    Off,
    On,
    Exclude,
}

pub struct FilterChip {
    label: String,
    state: FilterChipState,
    key: Option<String>,
}
impl FilterChip {
    pub fn new(label: impl Into<String>) -> Self {
        Self {
            label: label.into(),
            state: FilterChipState::Off,
            key: None,
        }
    }
    pub fn active(self, on: bool) -> Self {
        self.state(if on {
            FilterChipState::On
        } else {
            FilterChipState::Off
        })
    }
    pub fn state(mut self, state: FilterChipState) -> Self {
        self.state = state;
        self
    }
    pub fn key(mut self, key: impl Into<String>) -> Self {
        self.key = Some(key.into());
        self
    }
    pub fn build<M>(self, c: &Colors, action: impl IntoPressHandler<M>) -> El {
        let (fill, ink, border, hover) = match self.state {
            FilterChipState::Off => (c.row_hover, c.text_secondary, Color::TRANSPARENT, c.row_active),
            FilterChipState::On => (c.accent_soft, c.accent, c.accent.alpha(0.5), c.accent_soft),
            FilterChipState::Exclude => (c.danger_soft, c.danger, c.danger.alpha(0.35), c.danger_soft),
        };
        let mut label = text(self.label.clone())
            .font(META)
            .color(ink)
            .truncate();
        if self.state == FilterChipState::Exclude {
            label = label.strike(0, self.label.len(), None);
        }
        let face = row()
            .h(28.)
            .px(10.)
            .center()
            .radius(radius::CONTROL)
            .fill(fill)
            .hover_fill(hover)
            .border(1., border)
            .focus_ring(2., 1., c.focus_ring)
            .child(label);
        let mut built = HeadlessButton::new(face)
            .label(self.label)
            .pressed(self.state != FilterChipState::Off)
            .on_press(action)
            .build();
        if let Some(key) = self.key {
            built = built.key(key);
        }
        built
    }
}

pub struct FiltersButton {
    label: String,
    count: usize,
    key: Option<String>,
    show_label: bool,
}
impl FiltersButton {
    pub fn new(label: impl Into<String>) -> Self {
        Self {
            label: label.into(),
            count: 0,
            key: None,
            show_label: true,
        }
    }
    pub fn count(mut self, count: usize) -> Self {
        self.count = count;
        self
    }
    pub fn key(mut self, key: impl Into<String>) -> Self {
        self.key = Some(key.into());
        self
    }
    pub fn hide_label(mut self) -> Self {
        self.show_label = false;
        self
    }
    pub fn build<M>(self, c: &Colors, action: impl IntoPressHandler<M>) -> El {
        let active = self.count > 0;
        let face = row()
            .h(32.)
            .px(if self.show_label { 12. } else { 8. })
            .gap(6.)
            .center()
            .radius(radius::CONTROL)
            .fill(if active { c.accent_soft } else { c.control_bg })
            .hover_fill(if active {
                c.accent_soft
            } else {
                c.control_bg_hover
            })
            .border(
                1.,
                if active {
                    c.accent.alpha(0.5)
                } else {
                    c.control_border
                },
            )
            .hover_border(if active {
                c.accent.alpha(0.5)
            } else {
                c.control_border_hover
            })
            .box_shadow(c.control_shadow)
            .focus_ring(2., 1., c.focus_ring)
            .child(el().size(16., 16.).center().child(if active {
                el().size(16., 16.)
                    .radius(8.)
                    .fill(c.accent)
                    .center()
                    .child(
                        text(if self.count > 99 {
                            "99+".to_owned()
                        } else {
                            self.count.to_string()
                        })
                        .font(CAPTION)
                        .color(c.accent_fg),
                    )
            } else {
                icon(&icons::SLIDERS_HORIZONTAL, 16.)
                    .color(c.text_secondary)
                    .a11y_hidden()
            }));
        let face = if self.show_label {
            face.child(
                text(self.label.clone())
                    .font(TextStyle {
                        weight: 500.,
                        ..META
                    })
                    .color(if active { c.accent } else { c.text_primary }),
            )
        } else {
            face
        };
        let label = if active {
            format!("{}: {}", self.label, self.count)
        } else {
            self.label
        };
        let mut built = HeadlessButton::new(face)
            .label(label)
            .on_press(action)
            .build();
        if let Some(key) = self.key {
            built = built.key(key);
        }
        built
    }
}

pub struct Stepper {
    key: String,
    label: String,
    value: i64,
    min: i64,
    max: i64,
    step: i64,
    decrease_label: Option<String>,
    increase_label: Option<String>,
}
impl Stepper {
    pub fn new(
        key: impl Into<String>,
        label: impl Into<String>,
        value: i64,
        min: i64,
        max: i64,
        step: i64,
    ) -> Self {
        Self {
            key: key.into(),
            label: label.into(),
            value,
            min,
            max,
            step: step.max(1),
            decrease_label: None,
            increase_label: None,
        }
    }
    pub fn labels(mut self, decrease: impl Into<String>, increase: impl Into<String>) -> Self {
        self.decrease_label = Some(decrease.into());
        self.increase_label = Some(increase.into());
        self
    }
    pub fn build<S: 'static>(
        self,
        c: &Colors,
        set: impl Fn(&mut S, i64) + Copy + 'static,
    ) -> El {
        let dec_value = (self.value - self.step).clamp(self.min, self.max);
        let inc_value = (self.value + self.step).clamp(self.min, self.max);
        let dec_label = self
            .decrease_label
            .unwrap_or_else(|| format!("{} -", self.label));
        let inc_label = self
            .increase_label
            .unwrap_or_else(|| format!("{} +", self.label));
        row()
            .key(self.key)
            .gap(4.)
            .center_y()
            .child(
                IconButton::new(&icons::MINUS, dec_label)
                    .variant(IconButtonKind::Ghost)
                    .size(ActionSize::Sm)
                    .disabled(self.value <= self.min)
                    .build(c, move |s: &mut S| set(s, dec_value)),
            )
            .child(
                el().w(40.).center().child(
                    text(self.value.to_string())
                        .font(TextStyle {
                            weight: 500.,
                            ..BODY
                        })
                        .color(c.text_primary),
                ),
            )
            .child(
                IconButton::new(&icons::PLUS, inc_label)
                    .variant(IconButtonKind::Ghost)
                    .size(ActionSize::Sm)
                    .disabled(self.value >= self.max)
                    .build(c, move |s: &mut S| set(s, inc_value)),
            )
    }
}
