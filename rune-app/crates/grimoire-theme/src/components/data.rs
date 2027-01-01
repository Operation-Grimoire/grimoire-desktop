//! Rows, day headers, selection bars and settings layout primitives.
use crate::components::{PAGE_HEADER_HEIGHT, ProgressBar};
use crate::icons;
use crate::{BODY, CAPTION, Colors, META, TITLE, radius};
use rune::{Color, El, Icon, IntoPressHandler, ScrollSpec, TextStyle, col, el, icon, row, text};
use rune_headless::Button as HeadlessButton;

/// A full-row clickable list row with leading, body and fixed trailing columns, optional hairline
/// divider and hover-reveal trailing actions.
pub struct ListRow {
    key: Option<String>,
    title: String,
    subtitle: Option<String>,
    leading: Vec<El>,
    trailing: Vec<El>,
    actions: Vec<El>,
    selected: bool,
    divider: bool,
    height: f32,
    role: Option<&'static str>,
}
impl ListRow {
    pub fn new(title: impl Into<String>) -> Self {
        Self {
            key: None,
            title: title.into(),
            subtitle: None,
            leading: Vec::new(),
            trailing: Vec::new(),
            actions: Vec::new(),
            selected: false,
            divider: false,
            height: 44.,
            role: None,
        }
    }
    pub fn key(mut self, key: impl Into<String>) -> Self {
        self.key = Some(key.into());
        self
    }
    pub fn subtitle(mut self, subtitle: impl Into<String>) -> Self {
        self.subtitle = Some(subtitle.into());
        self
    }
    pub fn leading(mut self, leading: El) -> Self {
        self.leading.push(leading);
        self
    }
    pub fn trailing(mut self, trailing: El) -> Self {
        self.trailing.push(trailing);
        self
    }
    pub fn action(mut self, action: El) -> Self {
        self.actions.push(action);
        self
    }
    pub fn selected(mut self, selected: bool) -> Self {
        self.selected = selected;
        self
    }
    pub fn divider(mut self, divider: bool) -> Self {
        self.divider = divider;
        self
    }
    pub fn height(mut self, height: f32) -> Self {
        self.height = height;
        self
    }
    pub fn role(mut self, role: &'static str) -> Self {
        self.role = Some(role);
        self
    }

    fn body(&self, c: &Colors) -> El {
        let mut text_col = col().grow(1.).min_w(0.).gap(2.).child(
            text(self.title.clone())
                .font(TextStyle {
                    weight: 500.,
                    ..BODY
                })
                .color(c.text_primary)
                .wrap(),
        );
        if let Some(subtitle) = &self.subtitle {
            text_col = text_col.child(
                text(subtitle.clone())
                    .font(META)
                    .color(c.text_secondary)
                    .wrap(),
            );
        }
        let mut content = row().grow(1.).min_w(0.).gap(12.).center_y();
        content = content.children(self.leading.iter().cloned());
        content = content.child(text_col);
        if !self.trailing.is_empty() {
            content = content.child(
                row()
                    .shrink()
                    .gap(12.)
                    .center_y()
                    .children(self.trailing.iter().cloned()),
            );
        }
        content
    }

    fn outer(&self, c: &Colors) -> El {
        let mut outer = row()
            .w_full()
            .min_h(self.height)
            .center_y()
            .fill(if self.selected {
                c.row_active
            } else {
                Color::TRANSPARENT
            })
            .hover_fill(c.row_hover)
            .hover_group();
        if self.divider {
            outer = outer.border_sides([0., 0., 1., 0.], c.border_hairline);
        }
        if let Some(key) = &self.key {
            outer = outer.key(key.clone());
        }
        if let Some(role) = self.role {
            outer = outer.role(role);
        }
        outer
    }

    pub fn build(self, c: &Colors) -> El {
        let body = self.body(c);
        let mut outer = self.outer(c);
        if self.actions.is_empty() {
            outer = outer.child(el().grow(1.).min_w(0.).px(14.).child(body));
        } else {
            outer = outer
                .child(el().grow(1.).min_w(0.).px(14.).child(body))
                .child(
                    row()
                        .shrink()
                        .gap(4.)
                        .pr(12.)
                        .center_y()
                        .group_opacity(0.0, 1.0)
                        .children(self.actions),
                );
        }
        if self.selected {
            outer = outer.a11y_selected(true);
        }
        outer
    }

    pub fn build_button<M>(self, c: &Colors, action: impl IntoPressHandler<M>) -> El {
        let body = self.body(c);
        let mut main_face = row().h_full().px(14.).gap(12.).center_y().grow(1.).min_w(0.);
        main_face = main_face.child(body);
        let main = HeadlessButton::new(main_face)
            .label(self.title.clone())
            .pressed(self.selected)
            .on_press(action)
            .build();
        let mut outer = self.outer(c);
        outer = outer.child(el().grow(1.).min_w(0.).h_full().child(main));
        if !self.actions.is_empty() {
            outer = outer.child(
                row()
                    .shrink()
                    .gap(4.)
                    .pr(12.)
                    .center_y()
                    .group_opacity(0.0, 1.0)
                    .children(self.actions),
            );
        }
        if self.selected {
            outer = outer.a11y_selected(true);
        }
        outer
    }
}

/// Day group heading with optional collapsible chevron and `aria-expanded`.
pub struct DayGroupHeader {
    label: String,
    key: Option<String>,
    collapsible: bool,
    expanded: bool,
    trailing: Option<El>,
    rule: bool,
}
impl DayGroupHeader {
    pub fn new(label: impl Into<String>) -> Self {
        Self {
            label: label.into(),
            key: None,
            collapsible: false,
            expanded: true,
            trailing: None,
            rule: false,
        }
    }
    pub fn key(mut self, key: impl Into<String>) -> Self {
        self.key = Some(key.into());
        self
    }
    pub fn collapsible(mut self, collapsible: bool) -> Self {
        self.collapsible = collapsible;
        self
    }
    pub fn expanded(mut self, expanded: bool) -> Self {
        self.expanded = expanded;
        self
    }
    pub fn trailing(mut self, trailing: El) -> Self {
        self.trailing = Some(trailing);
        self
    }
    pub fn rule(mut self, rule: bool) -> Self {
        self.rule = rule;
        self
    }
    fn face(&self, c: &Colors) -> El {
        let mut face = row().w_full().h(36.).gap(6.).center_y();
        if self.rule {
            face = face.border_sides([0., 0., 1., 0.], c.border_hairline);
        }
        if self.collapsible {
            let glyph = if self.expanded {
                &icons::CHEVRON_DOWN
            } else {
                &icons::CHEVRON_RIGHT
            };
            let mut chevron = icon(glyph, 14.).color(c.text_secondary).a11y_hidden();
            if !self.expanded {
                chevron = chevron.mirror_in_rtl();
            }
            face = face.child(chevron);
        }
        face = face.child(
            text(self.label.clone())
                .font(TextStyle {
                    weight: 600.,
                    ..BODY
                })
                .color(c.text_primary)
                .grow(1.)
                .min_w(0.)
                .truncate(),
        );
        if let Some(trailing) = self.trailing.clone() {
            face = face.child(trailing);
        }
        face
    }
    pub fn build(self, c: &Colors) -> El {
        let face = self.face(c);
        let mut root = el().w_full().child(face);
        if let Some(key) = self.key {
            root = root.key(key);
        }
        root
    }
    pub fn build_toggle<S: 'static>(
        self,
        c: &Colors,
        toggle: impl Fn(&mut S) + 'static,
    ) -> El {
        let face = self
            .face(c)
            .px(4.)
            .radius(radius::CONTROL)
            .hover_fill(c.row_hover)
            .hover_group()
            .focus_ring(2., 1., c.focus_ring);
        let mut built = HeadlessButton::new(face)
            .label(self.label)
            .expanded(self.expanded)
            .on_press(toggle)
            .build();
        if let Some(key) = self.key {
            built = built.key(key);
        }
        built
    }
}

/// Selection bar with the same 52px height as the page header, so swapping it in never shifts the
/// content below.
pub struct SelectionBar {
    key: Option<String>,
    title: String,
    count: Option<usize>,
    leading: Vec<El>,
    actions: Vec<El>,
    trailing: Vec<El>,
    window_chrome: bool,
}
impl Default for SelectionBar {
    fn default() -> Self {
        Self::new()
    }
}
impl SelectionBar {
    pub fn new() -> Self {
        Self {
            key: None,
            title: String::new(),
            count: None,
            leading: Vec::new(),
            actions: Vec::new(),
            trailing: Vec::new(),
            window_chrome: false,
        }
    }
    pub fn key(mut self, key: impl Into<String>) -> Self {
        self.key = Some(key.into());
        self
    }
    pub fn title(mut self, title: impl Into<String>) -> Self {
        self.title = title.into();
        self
    }
    pub fn count(mut self, count: usize) -> Self {
        self.count = Some(count);
        self
    }
    pub fn leading(mut self, leading: El) -> Self {
        self.leading.push(leading);
        self
    }
    pub fn action(mut self, action: El) -> Self {
        self.actions.push(action);
        self
    }
    pub fn trailing(mut self, trailing: El) -> Self {
        self.trailing.push(trailing);
        self
    }
    /// Mark this as a top-of-content bar: reserves the OS window-button insets and drags the
    /// window from its empty areas.
    pub fn window_chrome(mut self) -> Self {
        self.window_chrome = true;
        self
    }
    pub fn build(self, c: &Colors) -> El {
        let (chrome_left, chrome_right) = if self.window_chrome {
            super::content_chrome_padding()
        } else {
            (0., 0.)
        };
        let mut bar = row()
            .w_full()
            .h(PAGE_HEADER_HEIGHT)
            .pl(crate::space::PAGE + chrome_left)
            .pr(crate::space::PAGE + chrome_right)
            .gap(8.)
            .center_y()
            .fill(c.header_glass)
            .border_sides([0., 0., 1., 0.], c.border_hairline);
        if self.window_chrome {
            bar = bar.window_drag();
        }
        if let Some(key) = self.key {
            bar = bar.key(key);
        }
        bar = bar.children(self.leading);
        let label = if let Some(count) = self.count {
            format!("{} ({count})", self.title)
        } else {
            self.title.clone()
        };
        bar = bar.child(
            text(label)
                .font(TITLE)
                .color(c.text_primary)
                .grow(1.)
                .min_w(0.)
                .truncate(),
        );
        if !self.actions.is_empty() {
            bar = bar.child(
                row()
                    .shrink()
                    .gap(6.)
                    .center_y()
                    .children(self.actions),
            );
        }
        if !self.trailing.is_empty() {
            bar = bar.child(
                row()
                    .shrink()
                    .gap(6.)
                    .center_y()
                    .children(self.trailing),
            );
        }
        bar
    }
}

/// Settings rail + pane layout (legacy 252px rail, 680px pane cap).
pub struct SettingsLayout {
    header: Option<El>,
    rail: Option<El>,
    pane: Option<El>,
    rail_width: f32,
    pane_width: f32,
}
impl Default for SettingsLayout {
    fn default() -> Self {
        Self::new()
    }
}
impl SettingsLayout {
    pub fn new() -> Self {
        Self {
            header: None,
            rail: None,
            pane: None,
            rail_width: 252.,
            pane_width: 680.,
        }
    }
    pub fn header(mut self, header: El) -> Self {
        self.header = Some(header);
        self
    }
    pub fn rail(mut self, rail: El) -> Self {
        self.rail = Some(rail);
        self
    }
    pub fn pane(mut self, pane: El) -> Self {
        self.pane = Some(pane);
        self
    }
    pub fn rail_width(mut self, width: f32) -> Self {
        self.rail_width = width;
        self
    }
    pub fn pane_width(mut self, width: f32) -> Self {
        self.pane_width = width;
        self
    }
    pub fn build(self, c: &Colors) -> El {
        let mut root = col().w_full().h_full();
        if let Some(header) = self.header {
            root = root.child(header);
        }
        let rail = self.rail.unwrap_or_else(|| {
            col()
                .h_full()
                .px(12.)
                .py(12.)
                .gap(2.)
                .scroll(ScrollSpec::default())
        });
        let pane = self.pane.unwrap_or_else(|| {
            col()
                .min_h(0.)
                .h_full()
                .px(32.)
                .pt(24.)
                .pb(40.)
                .scroll(ScrollSpec::default())
        });
        root.child(
            row()
                .grow(1.)
                .min_h(0.)
                .child(el().w(self.rail_width).h_full().shrink().child(rail))
                .child(el().w(1.).h_full().fill(c.border_hairline))
                .child(
                    col()
                        .grow(1.)
                        .min_w(0.)
                        .min_h(0.)
                        .h_full()
                        .child(
                            el()
                                .w_full()
                                .max_w(self.pane_width)
                                .self_center()
                                .grow(1.)
                                .min_h(0.)
                                .child(pane),
                        ),
                ),
        )
    }
}

/// Settings group heading with optional action, separated by spacing (not a rule).
#[derive(Default)]
pub struct SettingGroup {
    title: Option<String>,
    action: Option<El>,
    children: Vec<El>,
    first: bool,
    key: Option<String>,
}
impl SettingGroup {
    pub fn new() -> Self {
        Self::default()
    }
    pub fn title(mut self, title: impl Into<String>) -> Self {
        self.title = Some(title.into());
        self
    }
    pub fn action(mut self, action: El) -> Self {
        self.action = Some(action);
        self
    }
    pub fn child(mut self, child: El) -> Self {
        self.children.push(child);
        self
    }
    pub fn first(mut self, first: bool) -> Self {
        self.first = first;
        self
    }
    pub fn key(mut self, key: impl Into<String>) -> Self {
        self.key = Some(key.into());
        self
    }
    pub fn build(self, c: &Colors) -> El {
        let mut group = col().w_full().gap(2.).mt(if self.first { 16. } else { 24. });
        if let Some(key) = self.key {
            group = group.key(key);
        }
        if self.title.is_some() || self.action.is_some() {
            let mut heading = row().w_full().min_h(32.).gap(8.).center_y();
            if let Some(title) = self.title {
                heading = heading.child(
                    text(title)
                        .role("heading")
                        .font(TITLE)
                        .color(c.text_primary)
                        .grow(1.)
                        .min_w(0.)
                        .wrap(),
                );
            }
            if let Some(action) = self.action {
                heading = heading.child(action);
            }
            group = group.child(heading);
        }
        group.children(self.children)
    }
}

/// Small info affordance with a tooltip, replacing walls of permanent explanatory copy.
pub struct InfoTip {
    text: String,
}
impl InfoTip {
    pub fn new(text: impl Into<String>) -> Self {
        Self { text: text.into() }
    }
    pub fn build(self, c: &Colors) -> El {
        el().size(16., 16.)
            .center()
            .child(icon(&icons::INFO, 14.).color(c.text_muted).a11y_hidden())
            .help(self.text)
    }
}

/// Legacy settings row rhythm: title on the start side, live state subtitle and hint tooltip;
/// hover highlight, no per-row hairline, control stacks below on narrow widths.
pub struct SettingRow {
    key: Option<String>,
    title: String,
    subtitle: Option<String>,
    hint: Option<String>,
    leading: Option<El>,
    control: Option<El>,
}
impl SettingRow {
    pub fn new(title: impl Into<String>) -> Self {
        Self {
            key: None,
            title: title.into(),
            subtitle: None,
            hint: None,
            leading: None,
            control: None,
        }
    }
    pub fn key(mut self, key: impl Into<String>) -> Self {
        self.key = Some(key.into());
        self
    }
    pub fn subtitle(mut self, subtitle: impl Into<String>) -> Self {
        self.subtitle = Some(subtitle.into());
        self
    }
    pub fn hint(mut self, hint: impl Into<String>) -> Self {
        self.hint = Some(hint.into());
        self
    }
    pub fn leading(mut self, leading: El) -> Self {
        self.leading = Some(leading);
        self
    }
    pub fn control(mut self, control: El) -> Self {
        self.control = Some(control);
        self
    }
    pub fn build(self, c: &Colors) -> El {
        let mut text_body = col().min_w(0.).grow(1.).gap(2.);
        let mut title_row = row().gap(4.).center_y().child(
            text(self.title)
                .font(TextStyle {
                    weight: 500.,
                    ..BODY
                })
                .color(c.text_primary)
                .wrap(),
        );
        if let Some(hint) = self.hint {
            title_row = title_row.child(InfoTip::new(hint).build(c));
        }
        text_body = text_body.child(title_row);
        if let Some(subtitle) = self.subtitle {
            text_body = text_body.child(
                text(subtitle)
                    .font(META)
                    .color(c.text_secondary)
                    .wrap(),
            );
        }
        let text_body = if let Some(leading) = self.leading {
            row()
                .min_w(0.)
                .grow(1.)
                .gap(12.)
                .center_y()
                .child(leading)
                .child(text_body)
        } else {
            text_body
        };
        let mut row_el = row()
            .w_full()
            .min_h(44.)
            .px(12.)
            .py(6.)
            .gap(24.)
            .flex_wrap()
            .center_y()
            .radius(radius::CONTROL)
            .hover_fill(c.row_hover);
        if let Some(key) = self.key {
            row_el = row_el.key(key);
        }
        row_el = row_el.child(el().min_w(140.).grow(1.).child(text_body));
        if let Some(control) = self.control {
            row_el = row_el.child(
                row()
                    .shrink()
                    .max_w_full()
                    .gap(8.)
                    .center_y()
                    .child(control),
            );
        }
        row_el
    }
}

/// A compact progress-like value line for settings status summaries.
pub fn usage_bar(c: &Colors, used: i64, total: i64) -> El {
    let fraction = if total > 0 {
        (used as f32 / total as f32).clamp(0., 1.)
    } else {
        0.
    };
    ProgressBar::determinate(fraction).build(c)
}

/// A tiny metadata value with an icon (never a literal separator character).
pub struct MetaRow {
    children: Vec<El>,
    gap: f32,
}
impl MetaRow {
    pub fn new() -> Self {
        Self {
            children: Vec::new(),
            gap: 4.,
        }
    }
    pub fn gap(mut self, gap: f32) -> Self {
        self.gap = gap;
        self
    }
    pub fn item(mut self, child: El) -> Self {
        self.children.push(child);
        self
    }
    pub fn text(self, c: &Colors, value: impl Into<String>) -> Self {
        self.item(text(value.into()).font(CAPTION).color(c.text_secondary))
    }
    pub fn icon_text(self, c: &Colors, glyph: &'static Icon, value: impl Into<String>) -> Self {
        let label = value.into();
        self.item(
            row()
                .gap(4.)
                .center_y()
                .child(icon(glyph, 12.).color(c.text_secondary).a11y_hidden())
                .child(text(label).font(CAPTION).color(c.text_secondary)),
        )
    }
    pub fn build(self) -> El {
        row()
            .gap(self.gap)
            .center_y()
            .flex_wrap()
            .children(self.children)
    }
}
impl Default for MetaRow {
    fn default() -> Self {
        Self::new()
    }
}
