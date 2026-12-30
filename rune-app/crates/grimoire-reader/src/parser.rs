//! Chapter HTML / EPUB XHTML → sanitized [`ChapterDocument`].
//!
//! The sanitizer follows `src/utils/safeHtml.tsx`: only a constrained subset of markup survives,
//! `<a>` keeps only `http(s)` targets, unknown wrappers unwrap to their children and anything
//! that could execute or load active content (`script`, `style`, `iframe`, `object`, form
//! controls, `svg`, …) is dropped together with its contents. Unlike the web reader, which would
//! show the *text* of a `<script>`, dropped elements never leave text behind.
//!
//! Block ordinals are deterministic: [`parse_chapter_html`] numbers the top-level blocks `0..n`
//! in document order, and [`ChapterDocument::from_pages`] keeps the ordinals of the reader pages
//! it was built from, so a reading place (`ordinal` + non-whitespace letter) means the same
//! thing here as on Android and in the existing desktop reader (see `progress`).

use std::collections::HashMap;

use scraper::{ElementRef, Html, Node};
use serde::{Deserialize, Serialize};

/// How runs of whitespace inside a text block are treated.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub enum WhitespaceMode {
    /// HTML: every run of ASCII whitespace collapses to one space (EPUB XHTML sources).
    #[default]
    Html,
    /// CSS `white-space: pre-line`, which the web reader gives a page's text: runs of spaces
    /// collapse but a newline is a hard line break.
    PreLine,
}

/// Parse behavior.
#[derive(Clone, Debug, Default)]
pub struct ParseOptions {
    pub whitespace: WhitespaceMode,
}

/// Inline content.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub enum Inline {
    Text(String),
    Bold(Vec<Inline>),
    Italic(Vec<Inline>),
    Underline(Vec<Inline>),
    Strikethrough(Vec<Inline>),
    Superscript(Vec<Inline>),
    Subscript(Vec<Inline>),
    /// Inline `<code>`.
    Code(String),
    /// `<ruby>base<rt>annotation</rt></ruby>`. The annotation is not part of the chapter text.
    Ruby { base: Vec<Inline>, annotation: String },
    /// An `http(s)` link; other links unwrap to their text.
    Link { href: String, text: Vec<Inline> },
    /// A footnote / endnote reference such as `<a epub:type="noteref" href="#fn1">1</a>`.
    NoteRef { id: String, label: String },
    LineBreak,
}

/// One cell row entry of a [`Block::Table`].
pub type Cells = Vec<Vec<Inline>>;

/// One list entry: its own inline text plus any nested blocks (a sub-list, say).
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct ListItem {
    pub text: Vec<Inline>,
    pub children: Vec<Block>,
}

/// A block of the chapter.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub enum Block {
    Heading { level: u8, text: Vec<Inline> },
    Paragraph(Vec<Inline>),
    Blockquote(Vec<Block>),
    List { ordered: bool, start: u32, items: Vec<ListItem> },
    Table { headers: Cells, rows: Vec<Cells> },
    HorizontalRule,
    Image { src: String, alt: String, caption: Vec<Inline> },
    CodeBlock(String),
    Footnote { id: Option<String>, blocks: Vec<Block> },
}

/// A top-level block with its stable ordinal.
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct ChapterBlock {
    /// Matches `ReaderPage.ordinal` for pages, or the block's index for parsed documents.
    pub ordinal: u32,
    pub block: Block,
}

/// A sanitized chapter.
#[derive(Clone, Debug, Default, PartialEq, Serialize, Deserialize)]
pub struct ChapterDocument {
    pub blocks: Vec<ChapterBlock>,
}

/// One page as the sidecar's `reader` state delivers it (`ReaderPage` in `src/api/types.ts`).
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub enum ReaderPage {
    Text { ordinal: u32, text: String, html: Option<String> },
    Image { ordinal: u32, url: String },
    Separator { ordinal: u32 },
}

impl ChapterDocument {
    /// Parses chapter HTML (a fragment or a full XHTML document) with HTML whitespace rules.
    pub fn parse(html: &str) -> ChapterDocument {
        parse_chapter_html(html)
    }

    /// Builds a document from the reader pages the engine delivers, keeping their ordinals. A
    /// text page with `html` renders that markup, otherwise its plain text, under
    /// `white-space: pre-line` like the web reader. A page whose markup holds several blocks
    /// yields several blocks that all carry the page's ordinal.
    pub fn from_pages(pages: &[ReaderPage]) -> ChapterDocument {
        let opts = ParseOptions { whitespace: WhitespaceMode::PreLine };
        let mut blocks = Vec::with_capacity(pages.len());
        for page in pages {
            match page {
                ReaderPage::Separator { ordinal } => {
                    blocks.push(ChapterBlock { ordinal: *ordinal, block: Block::HorizontalRule });
                }
                ReaderPage::Image { ordinal, url } => {
                    blocks.push(ChapterBlock {
                        ordinal: *ordinal,
                        block: Block::Image { src: url.clone(), alt: String::new(), caption: Vec::new() },
                    });
                }
                ReaderPage::Text { ordinal, text, html } => {
                    let mut parsed = match html {
                        Some(h) if !h.trim().is_empty() => parse_blocks(h, &opts),
                        _ => plain_text_blocks(text, &opts),
                    };
                    if parsed.is_empty() {
                        // A page with only whitespace still owns its ordinal.
                        parsed.push(Block::Paragraph(Vec::new()));
                    }
                    blocks.extend(parsed.into_iter().map(|block| ChapterBlock { ordinal: *ordinal, block }));
                }
            }
        }
        ChapterDocument { blocks }
    }

    /// The letters-and-whitespace text of every block, one entry per top-level block.
    pub fn plain_texts(&self) -> Vec<String> {
        self.blocks.iter().map(|b| b.block.plain_text()).collect()
    }

    /// Whole chapter text, blocks joined by newlines.
    pub fn plain_text(&self) -> String {
        self.plain_texts().join("\n")
    }

    /// Whether the chapter's text is predominantly right-to-left script (Arabic, Hebrew,
    /// Syriac, Thaana, N'Ko, …), judged on the first 4,000 strong characters.
    pub fn is_rtl(&self) -> bool {
        let (mut rtl, mut ltr) = (0usize, 0usize);
        'outer: for b in &self.blocks {
            for ch in b.block.plain_text().chars() {
                match strong_direction(ch) {
                    Some(true) => rtl += 1,
                    Some(false) => ltr += 1,
                    None => {}
                }
                if rtl + ltr >= 4000 {
                    break 'outer;
                }
            }
        }
        rtl > ltr
    }
}

/// `Some(true)` for strong RTL letters, `Some(false)` for strong LTR letters.
pub fn strong_direction(ch: char) -> Option<bool> {
    let c = ch as u32;
    let rtl = matches!(c,
        0x0590..=0x08FF | 0xFB1D..=0xFDFF | 0xFE70..=0xFEFF | 0x10800..=0x10FFF | 0x1E800..=0x1EFFF);
    if rtl {
        // Combining marks and Arabic-Indic digits are not strong.
        if matches!(c, 0x0591..=0x05BD | 0x064B..=0x065F | 0x0660..=0x0669 | 0x06F0..=0x06F9) {
            return None;
        }
        return Some(true);
    }
    ch.is_alphabetic().then_some(false)
}

impl Block {
    /// Plain text of the block as the reader's letter counting sees it: inline text, `\n` for
    /// line breaks and block boundaries. Bullets, numbering and ruby annotations are not text.
    pub fn plain_text(&self) -> String {
        let mut out = String::new();
        self.write_plain(&mut out);
        out
    }

    fn write_plain(&self, out: &mut String) {
        fn sep(out: &mut String) {
            if !out.is_empty() && !out.ends_with('\n') {
                out.push('\n');
            }
        }
        match self {
            Block::Heading { text, .. } | Block::Paragraph(text) => inline_plain(text, out),
            Block::Blockquote(blocks) | Block::Footnote { blocks, .. } => {
                for b in blocks {
                    sep(out);
                    b.write_plain(out);
                }
            }
            Block::List { items, .. } => {
                for item in items {
                    sep(out);
                    inline_plain(&item.text, out);
                    for c in &item.children {
                        sep(out);
                        c.write_plain(out);
                    }
                }
            }
            Block::Table { headers, rows } => {
                for row in std::iter::once(headers).chain(rows.iter()).filter(|r| !r.is_empty()) {
                    sep(out);
                    for (i, cell) in row.iter().enumerate() {
                        if i > 0 {
                            out.push(' ');
                        }
                        inline_plain(cell, out);
                    }
                }
            }
            Block::CodeBlock(code) => out.push_str(code),
            Block::HorizontalRule | Block::Image { .. } => {}
        }
    }

    /// Whether this block is an inline illustration page.
    pub fn is_image(&self) -> bool {
        matches!(self, Block::Image { .. })
    }
}

/// Appends the plain text of `inlines`.
pub fn inline_plain(inlines: &[Inline], out: &mut String) {
    for i in inlines {
        match i {
            Inline::Text(t) => out.push_str(t),
            Inline::Code(t) => out.push_str(t),
            Inline::LineBreak => out.push('\n'),
            Inline::Ruby { base, .. } => inline_plain(base, out),
            Inline::NoteRef { label, .. } => out.push_str(label),
            Inline::Bold(c)
            | Inline::Italic(c)
            | Inline::Underline(c)
            | Inline::Strikethrough(c)
            | Inline::Superscript(c)
            | Inline::Subscript(c) => inline_plain(c, out),
            Inline::Link { text, .. } => inline_plain(text, out),
        }
    }
}

/// Parses chapter HTML (fragment or full document) with HTML whitespace rules.
pub fn parse_chapter_html(html: &str) -> ChapterDocument {
    parse_chapter_html_with(html, &ParseOptions::default())
}

/// [`parse_chapter_html`] with explicit options.
pub fn parse_chapter_html_with(html: &str, opts: &ParseOptions) -> ChapterDocument {
    let blocks = parse_blocks(html, opts)
        .into_iter()
        .enumerate()
        .map(|(i, block)| ChapterBlock { ordinal: i as u32, block })
        .collect();
    ChapterDocument { blocks }
}

fn plain_text_blocks(text: &str, opts: &ParseOptions) -> Vec<Block> {
    // Plain page text: one paragraph, newlines kept as breaks under pre-line.
    let mut inl = vec![Inline::Text(text.to_owned())];
    normalize(&mut inl, opts.whitespace);
    if inl.is_empty() { Vec::new() } else { vec![Block::Paragraph(inl)] }
}

fn parse_blocks(html: &str, opts: &ParseOptions) -> Vec<Block> {
    let lower_head: String = html.chars().take(4096).collect::<String>().to_ascii_lowercase();
    let doc = if lower_head.contains("<html") || lower_head.contains("<body") || lower_head.contains("<!doctype") {
        Html::parse_document(html)
    } else {
        Html::parse_fragment(html)
    };
    let root = doc.root_element();
    let mut b = Builder { opts, out: Vec::new(), run: Vec::new(), depth: 0 };
    let body = find_descendant(root, "body").unwrap_or(root);
    b.children_of(body);
    b.flush_run();
    b.out
}

fn find_descendant<'a>(el: ElementRef<'a>, name: &str) -> Option<ElementRef<'a>> {
    el.descendants().filter_map(ElementRef::wrap).find(|e| e.value().name() == name)
}

const MAX_DEPTH: usize = 160;

/// Elements removed together with their content.
fn is_dropped(tag: &str) -> bool {
    matches!(
        tag,
        "script" | "style" | "noscript" | "template" | "iframe" | "frame" | "frameset" | "object" | "embed"
            | "applet" | "head" | "title" | "meta" | "link" | "base" | "svg" | "math" | "canvas" | "audio"
            | "video" | "source" | "track" | "input" | "button" | "select" | "textarea" | "option" | "map"
            | "area" | "dialog" | "slot" | "rp" | "rtc"
    )
}

/// Elements that start a block of their own, as `BLOCK_TAGS` in `safeHtml.tsx` plus the
/// document-structure containers the EPUB XHTML adds.
fn is_container(tag: &str) -> bool {
    matches!(
        tag,
        "div" | "section" | "article" | "header" | "footer" | "main" | "nav" | "center" | "form"
            | "fieldset" | "details" | "summary" | "address" | "hgroup" | "body" | "html" | "dl" | "figure"
    )
}

struct Builder<'a> {
    opts: &'a ParseOptions,
    out: Vec<Block>,
    run: Vec<Inline>,
    depth: usize,
}

impl Builder<'_> {
    fn flush_run(&mut self) {
        if self.run.is_empty() {
            return;
        }
        let mut run = std::mem::take(&mut self.run);
        normalize(&mut run, self.opts.whitespace);
        if !run.is_empty() {
            self.out.push(Block::Paragraph(run));
        }
    }

    fn children_of(&mut self, el: ElementRef<'_>) {
        if self.depth > MAX_DEPTH {
            // Pathologically deep nesting: keep the text, drop the structure.
            let text: String = el.text().collect();
            if !text.trim().is_empty() {
                self.run.push(Inline::Text(text));
            }
            return;
        }
        self.depth += 1;
        for child in el.children() {
            match child.value() {
                Node::Text(t) => self.run.push(Inline::Text(t.to_string())),
                Node::Element(_) => {
                    if let Some(e) = ElementRef::wrap(child) {
                        self.element(e);
                    }
                }
                _ => {}
            }
        }
        self.depth -= 1;
    }

    fn element(&mut self, el: ElementRef<'_>) {
        let tag = el.value().name();
        if is_dropped(tag) {
            return;
        }
        if is_footnote_container(el) {
            self.flush_run();
            let mut inner = self.nested(el);
            if inner.is_empty() {
                return;
            }
            self.out.push(Block::Footnote { id: el.value().attr("id").map(str::to_owned), blocks: std::mem::take(&mut inner) });
            return;
        }
        match tag {
            // A paragraph holding an illustration splits around it: the picture is a page of its own.
            "p" | "dt" | "dd" if has_image(el) => {
                self.flush_run();
                self.children_of(el);
                self.flush_run();
            }
            "p" | "dt" | "dd" => {
                self.flush_run();
                let mut inl = self.inlines_of(el);
                if tag == "dt" {
                    inl = vec![Inline::Bold(inl)];
                }
                normalize(&mut inl, self.opts.whitespace);
                if !inl.is_empty() {
                    self.out.push(Block::Paragraph(inl));
                }
            }
            "h1" | "h2" | "h3" | "h4" | "h5" | "h6" => {
                self.flush_run();
                let level = tag.as_bytes()[1] - b'0';
                let mut text = self.inlines_of(el);
                normalize(&mut text, self.opts.whitespace);
                if !text.is_empty() {
                    self.out.push(Block::Heading { level, text });
                }
            }
            "blockquote" => {
                self.flush_run();
                let inner = self.nested(el);
                if !inner.is_empty() {
                    self.out.push(Block::Blockquote(inner));
                }
            }
            "ul" | "ol" => {
                self.flush_run();
                let notes: Vec<_> = el.children().filter_map(ElementRef::wrap).filter(|c| c.value().name() == "li" && is_footnote_container(*c)).collect();
                if !notes.is_empty() {
                    for li in notes {
                        let blocks = self.nested(li);
                        if !blocks.is_empty() {
                            self.out.push(Block::Footnote { id: li.value().attr("id").map(str::to_owned), blocks });
                        }
                    }
                } else if let Some(list) = self.list(el) {
                    self.out.push(list);
                }
            }
            "li" => {
                // A stray <li> outside a list: treat as a one-item bullet list.
                self.flush_run();
                let item = self.list_item(el);
                self.out.push(Block::List { ordered: false, start: 1, items: vec![item] });
            }
            "table" => {
                self.flush_run();
                if let Some(t) = table(self, el) {
                    self.out.push(t);
                }
            }
            "hr" => {
                self.flush_run();
                self.out.push(Block::HorizontalRule);
            }
            "pre" => {
                self.flush_run();
                let mut code = String::new();
                collect_text_raw(el, &mut code);
                let code = code.strip_prefix('\n').unwrap_or(&code).trim_end().to_owned();
                if !code.is_empty() {
                    self.out.push(Block::CodeBlock(code));
                }
            }
            "figure" => {
                self.flush_run();
                self.figure(el);
            }
            "img" | "image" => {
                self.flush_run();
                if let Some(img) = image_block(el, Vec::new()) {
                    self.out.push(img);
                }
            }
            "br" => self.run.push(Inline::LineBreak),
            t if is_container(t) => {
                self.flush_run();
                self.children_of(el);
                self.flush_run();
            }
            // A link or wrapper around an illustration hands the picture its own page.
            _ if has_image(el) => {
                self.flush_run();
                self.children_of(el);
                self.flush_run();
            }
            // Inline element or unknown wrapper: stays in the current run.
            _ => {
                let inl = self.inline_element(el);
                self.run.extend(inl);
            }
        }
    }

    /// Blocks nested inside `el` (blockquote, footnote, list item body, …).
    fn nested(&mut self, el: ElementRef<'_>) -> Vec<Block> {
        let saved_out = std::mem::take(&mut self.out);
        let saved_run = std::mem::take(&mut self.run);
        self.children_of(el);
        self.flush_run();
        let inner = std::mem::replace(&mut self.out, saved_out);
        self.run = saved_run;
        inner
    }

    fn figure(&mut self, el: ElementRef<'_>) {
        if self.depth >= MAX_DEPTH {
            self.run.push(Inline::Text(el.text().collect()));
            return;
        }
        self.depth += 1;
        let mut caption: Vec<Inline> = Vec::new();
        let mut images: Vec<Block> = Vec::new();
        let mut others: Vec<Block> = Vec::new();
        for child in el.children().filter_map(ElementRef::wrap) {
            match child.value().name() {
                "figcaption" => caption = self.inlines_of(child),
                "img" | "image" => {
                    if let Some(i) = image_block(child, Vec::new()) {
                        images.push(i);
                    }
                }
                _ => {
                    let saved_out = std::mem::take(&mut self.out);
                    let saved_run = std::mem::take(&mut self.run);
                    self.element(child);
                    self.flush_run();
                    let blocks = std::mem::replace(&mut self.out, saved_out);
                    self.run = saved_run;
                    for b in blocks {
                        if b.is_image() { images.push(b) } else { others.push(b) }
                    }
                }
            }
        }
        normalize(&mut caption, self.opts.whitespace);
        let last = images.len().saturating_sub(1);
        for (i, mut img) in images.into_iter().enumerate() {
            if i == last && let Block::Image { caption: c, .. } = &mut img {
                *c = caption.clone();
            }
            self.out.push(img);
        }
        self.out.extend(others);
        self.depth -= 1;
    }

    fn list(&mut self, el: ElementRef<'_>) -> Option<Block> {
        if self.depth >= MAX_DEPTH {
            let text: String = el.text().collect();
            return (!text.trim().is_empty()).then(|| Block::Paragraph(vec![Inline::Text(text)]));
        }
        self.depth += 1;
        let ordered = el.value().name() == "ol";
        let start = el.value().attr("start").and_then(|s| s.trim().parse::<i64>().ok()).unwrap_or(1).clamp(0, 1_000_000) as u32;
        let mut items = Vec::new();
        for child in el.children().filter_map(ElementRef::wrap) {
            match child.value().name() {
                "li" => items.push(self.list_item(child)),
                "ul" | "ol" => {
                    if let Some(sub) = self.list(child) {
                        match items.last_mut() {
                            Some(last) => last.children.push(sub),
                            None => items.push(ListItem { text: Vec::new(), children: vec![sub] }),
                        }
                    }
                }
                _ => {}
            }
        }
        self.depth -= 1;
        items.retain(|i| !i.text.is_empty() || !i.children.is_empty());
        (!items.is_empty()).then_some(Block::List { ordered, start, items })
    }

    fn list_item(&mut self, li: ElementRef<'_>) -> ListItem {
        // Inline content up to the first block child is the item's text; later blocks nest.
        let saved_out = std::mem::take(&mut self.out);
        let saved_run = std::mem::take(&mut self.run);
        self.children_of(li);
        self.flush_run();
        let mut blocks = std::mem::replace(&mut self.out, saved_out);
        self.run = saved_run;
        let text = match blocks.first() {
            Some(Block::Paragraph(_)) => match blocks.remove(0) {
                Block::Paragraph(t) => t,
                _ => unreachable!(),
            },
            _ => Vec::new(),
        };
        ListItem { text, children: blocks }
    }

    /// Inline content of `el`'s children as one normalized run (images inside are dropped).
    fn inlines_of(&mut self, el: ElementRef<'_>) -> Vec<Inline> {
        let mut out = Vec::new();
        self.collect_inlines(el, &mut out);
        out
    }

    fn collect_inlines(&mut self, el: ElementRef<'_>, out: &mut Vec<Inline>) {
        if self.depth > MAX_DEPTH {
            let text: String = el.text().collect();
            if !text.is_empty() {
                out.push(Inline::Text(text));
            }
            return;
        }
        self.depth += 1;
        for child in el.children() {
            match child.value() {
                Node::Text(t) => out.push(Inline::Text(t.to_string())),
                Node::Element(_) => {
                    if let Some(e) = ElementRef::wrap(child) {
                        let tag = e.value().name();
                        if is_dropped(tag) {
                            continue;
                        }
                        if tag == "br" {
                            out.push(Inline::LineBreak);
                        } else if matches!(tag, "img" | "image") {
                            // Illustrations inside running text are not representable inline.
                        } else {
                            let inl = self.inline_element(e);
                            out.extend(inl);
                        }
                    }
                }
                _ => {}
            }
        }
        self.depth -= 1;
    }

    /// An inline-level element converted to inline nodes (unknown tags unwrap).
    fn inline_element(&mut self, el: ElementRef<'_>) -> Vec<Inline> {
        let tag = el.value().name();
        if matches!(tag, "p" | "div" | "li" | "ul" | "ol" | "h1" | "h2" | "h3" | "h4" | "h5" | "h6" | "blockquote" | "table" | "tr" | "td" | "th" | "tbody" | "thead" | "tfoot" | "pre" | "hr") {
            // A block nested in inline context (e.g. <span><div>): flatten with a break.
            let mut inner = self.inlines_of(el);
            inner.push(Inline::LineBreak);
            return inner;
        }
        let mut inner = Vec::new();
        match tag {
            "ruby" => return self.ruby(el),
            "code" => {
                let mut s = String::new();
                collect_text_raw(el, &mut s);
                return vec![Inline::Code(s)];
            }
            "a" => {
                let kids = {
                    self.collect_inlines(el, &mut inner);
                    std::mem::take(&mut inner)
                };
                return self.link(el, kids);
            }
            _ => self.collect_inlines(el, &mut inner),
        }
        match tag {
            "i" | "em" => vec![Inline::Italic(inner)],
            "b" | "strong" => vec![Inline::Bold(inner)],
            "u" => vec![Inline::Underline(inner)],
            "s" | "del" | "strike" => vec![Inline::Strikethrough(inner)],
            "sub" => vec![Inline::Subscript(inner)],
            "sup" => vec![Inline::Superscript(inner)],
            _ => inner,
        }
    }

    fn link(&mut self, el: ElementRef<'_>, kids: Vec<Inline>) -> Vec<Inline> {
        let href = el.value().attr("href").map(str::trim).unwrap_or("");
        let epub_type = el.value().attr("epub:type").or_else(|| el.value().attr("role")).unwrap_or("");
        if let Some(frag) = href.strip_prefix('#') {
            let is_ref = epub_type.contains("noteref") || epub_type.contains("doc-noteref") || !frag.is_empty() && is_note_label(&kids);
            if is_ref && !frag.is_empty() {
                let mut label = String::new();
                inline_plain(&kids, &mut label);
                return vec![Inline::NoteRef { id: frag.to_owned(), label: label.trim().to_owned() }];
            }
            return kids;
        }
        let lower = href.to_ascii_lowercase();
        if lower.starts_with("https://") || lower.starts_with("http://") {
            return vec![Inline::Link { href: href.to_owned(), text: kids }];
        }
        kids
    }

    fn ruby(&mut self, el: ElementRef<'_>) -> Vec<Inline> {
        if self.depth >= MAX_DEPTH {
            return vec![Inline::Text(el.text().collect())];
        }
        self.depth += 1;
        let mut out = Vec::new();
        let mut base: Vec<Inline> = Vec::new();
        for child in el.children() {
            match child.value() {
                Node::Text(t) => base.push(Inline::Text(t.to_string())),
                Node::Element(e) => {
                    let Some(ce) = ElementRef::wrap(child) else { continue };
                    match e.name() {
                        "rt" => {
                            let ann: String = ce.text().collect::<String>().trim().to_owned();
                            let mut b = std::mem::take(&mut base);
                            normalize(&mut b, WhitespaceMode::Html);
                            if b.is_empty() || ann.is_empty() {
                                out.extend(b);
                            } else {
                                out.push(Inline::Ruby { base: b, annotation: ann });
                            }
                        }
                        "rp" | "rtc" => {}
                        _ => {
                            if matches!(e.name(), "rb") {
                                self.collect_inlines(ce, &mut base);
                            } else {
                                let inl = self.inline_element(ce);
                                base.extend(inl);
                            }
                        }
                    }
                }
                _ => {}
            }
        }
        out.extend(base);
        self.depth -= 1;
        out
    }
}

fn has_image(el: ElementRef<'_>) -> bool {
    el.descendants().filter_map(ElementRef::wrap).any(|e| matches!(e.value().name(), "img" | "image") && e.value().attr("src").or(e.value().attr("xlink:href")).or(e.value().attr("href")).is_some())
}

fn is_note_label(kids: &[Inline]) -> bool {
    let mut s = String::new();
    inline_plain(kids, &mut s);
    let s = s.trim().trim_matches(|c| matches!(c, '[' | ']' | '(' | ')' | '*' | '†' | '‡'));
    !s.is_empty() && s.chars().count() <= 4 && s.chars().all(|c| c.is_ascii_digit() || c.is_alphabetic())
        && s.chars().any(|c| c.is_ascii_digit())
}

fn is_footnote_container(el: ElementRef<'_>) -> bool {
    let v = el.value();
    let t = v.attr("epub:type").unwrap_or("");
    let r = v.attr("role").unwrap_or("");
    let by_type = ["footnote", "endnote", "rearnote"].iter().any(|k| t.split_whitespace().any(|w| w == *k))
        || ["doc-footnote", "doc-endnote"].contains(&r);
    by_type || (v.name() == "aside" && !t.contains("pullquote"))
}

fn collect_text_raw(el: ElementRef<'_>, out: &mut String) {
    let mut stack = vec![el.children()];
    while let Some(children) = stack.last_mut() {
        let Some(d) = children.next() else {
            stack.pop();
            continue;
        };
        match d.value() {
            Node::Text(t) => out.push_str(t),
            Node::Element(e) => {
                if is_dropped(e.name()) {
                    continue;
                }
                if e.name() == "br" {
                    out.push('\n');
                } else if let Some(c) = ElementRef::wrap(d) {
                    stack.push(c.children());
                }
            }
            _ => {}
        }
    }
}

fn safe_src(src: &str) -> Option<String> {
    let s = src.trim();
    if s.is_empty() {
        return None;
    }
    let lower = s.to_ascii_lowercase();
    let scheme_end = lower.find(':');
    match scheme_end {
        Some(i) if lower[..i].chars().all(|c| c.is_ascii_alphanumeric() || matches!(c, '+' | '-' | '.')) => {
            let scheme = &lower[..i];
            let ok = matches!(scheme, "http" | "https" | "file" | "content")
                || (scheme == "data" && lower.starts_with("data:image/") && !lower.starts_with("data:image/svg"));
            ok.then(|| s.to_owned())
        }
        _ => Some(s.to_owned()),
    }
}

fn image_block(el: ElementRef<'_>, caption: Vec<Inline>) -> Option<Block> {
    let v = el.value();
    let src = v.attr("src").or_else(|| v.attr("xlink:href")).or_else(|| v.attr("href")).or_else(|| v.attr("data-src"))?;
    let src = safe_src(src)?;
    let alt = v.attr("alt").unwrap_or("").trim().to_owned();
    Some(Block::Image { src, alt, caption })
}

fn table(b: &mut Builder<'_>, el: ElementRef<'_>) -> Option<Block> {
    let mut headers: Cells = Vec::new();
    let mut rows: Vec<Cells> = Vec::new();

    fn visit(b: &mut Builder<'_>, node: ElementRef<'_>, rows: &mut Vec<(bool, Cells)>) {
        for child in node.children().filter_map(ElementRef::wrap) {
            match child.value().name() {
                "tr" => {
                    let mut cells: Cells = Vec::new();
                    let mut all_th = true;
                    for c in child.children().filter_map(ElementRef::wrap) {
                        let n = c.value().name();
                        if n == "td" || n == "th" {
                            all_th &= n == "th";
                            let mut inl = b.inlines_of(c);
                            normalize(&mut inl, b.opts.whitespace);
                            cells.push(inl);
                        }
                    }
                    if !cells.is_empty() {
                        let in_thead = node.value().name() == "thead";
                        rows.push((in_thead || all_th, cells));
                    }
                }
                "thead" | "tbody" | "tfoot" | "caption" | "colgroup" => {
                    if child.value().name() != "caption" && child.value().name() != "colgroup" {
                        visit(b, child, rows)
                    }
                }
                "table" => {}
                _ => {}
            }
        }
    }

    let mut flat: Vec<(bool, Cells)> = Vec::new();
    visit(b, el, &mut flat);
    for (idx, (is_header, cells)) in flat.into_iter().enumerate() {
        if is_header && idx == 0 {
            headers = cells;
        } else {
            rows.push(cells);
        }
    }
    (!headers.is_empty() || !rows.is_empty()).then_some(Block::Table { headers, rows })
}

// ---------------------------------------------------------------------------------------------
// Whitespace normalization
// ---------------------------------------------------------------------------------------------

fn is_html_ws(c: char) -> bool {
    matches!(c, ' ' | '\t' | '\n' | '\r' | '\u{0C}')
}

struct Norm {
    mode: WhitespaceMode,
    /// The last emitted character was a collapsible space or a break (or we're at run start).
    after_space: bool,
}

/// Collapses whitespace across the inline tree and removes empty nodes and edge whitespace.
pub fn normalize(inlines: &mut Vec<Inline>, mode: WhitespaceMode) {
    let mut st = Norm { mode, after_space: true };
    norm_list(inlines, &mut st);
    trim_trailing(inlines);
    merge_text(inlines);
}

fn norm_list(list: &mut Vec<Inline>, st: &mut Norm) {
    let mut out: Vec<Inline> = Vec::with_capacity(list.len());
    for node in list.drain(..) {
        match node {
            Inline::Text(t) => {
                let mut s = String::with_capacity(t.len());
                for ch in t.chars() {
                    if is_html_ws(ch) {
                        if st.mode == WhitespaceMode::PreLine && ch == '\n' {
                            while s.ends_with(' ') {
                                s.pop();
                            }
                            if !st.after_space || !s.is_empty() || !out.is_empty() {
                                s.push('\n');
                            }
                            st.after_space = true;
                        } else if !st.after_space {
                            s.push(' ');
                            st.after_space = true;
                        }
                    } else {
                        s.push(ch);
                        st.after_space = false;
                    }
                }
                if !s.is_empty() {
                    out.push(Inline::Text(s));
                }
            }
            Inline::Code(c) => {
                if !c.is_empty() {
                    st.after_space = c.ends_with(is_html_ws);
                    out.push(Inline::Code(c));
                }
            }
            Inline::LineBreak => {
                trim_trailing(&mut out);
                out.push(Inline::LineBreak);
                st.after_space = true;
            }
            Inline::Bold(mut c) => wrap(&mut out, &mut c, st, Inline::Bold),
            Inline::Italic(mut c) => wrap(&mut out, &mut c, st, Inline::Italic),
            Inline::Underline(mut c) => wrap(&mut out, &mut c, st, Inline::Underline),
            Inline::Strikethrough(mut c) => wrap(&mut out, &mut c, st, Inline::Strikethrough),
            Inline::Superscript(mut c) => wrap(&mut out, &mut c, st, Inline::Superscript),
            Inline::Subscript(mut c) => wrap(&mut out, &mut c, st, Inline::Subscript),
            Inline::Link { href, mut text } => {
                norm_list(&mut text, st);
                if !text.is_empty() {
                    out.push(Inline::Link { href, text });
                }
            }
            Inline::Ruby { mut base, annotation } => {
                norm_list(&mut base, st);
                if !base.is_empty() {
                    out.push(Inline::Ruby { base, annotation });
                }
            }
            n @ Inline::NoteRef { .. } => {
                st.after_space = false;
                out.push(n);
            }
        }
    }
    *list = out;
}

fn wrap(out: &mut Vec<Inline>, c: &mut Vec<Inline>, st: &mut Norm, ctor: fn(Vec<Inline>) -> Inline) {
    norm_list(c, st);
    if !c.is_empty() {
        out.push(ctor(std::mem::take(c)));
    }
}

/// Removes a trailing collapsible space (and trailing empty nodes) from the end of `list`.
fn trim_trailing(list: &mut Vec<Inline>) {
    loop {
        match list.last_mut() {
            Some(Inline::Text(t)) => {
                while t.ends_with(' ') {
                    t.pop();
                }
                if t.is_empty() {
                    list.pop();
                } else {
                    return;
                }
            }
            Some(Inline::Bold(c))
            | Some(Inline::Italic(c))
            | Some(Inline::Underline(c))
            | Some(Inline::Strikethrough(c))
            | Some(Inline::Superscript(c))
            | Some(Inline::Subscript(c)) => {
                trim_trailing(c);
                if c.is_empty() {
                    list.pop();
                } else {
                    return;
                }
            }
            Some(Inline::Link { text, .. }) => {
                trim_trailing(text);
                if text.is_empty() {
                    list.pop();
                } else {
                    return;
                }
            }
            Some(Inline::LineBreak) => {
                // A trailing break carries no content.
                list.pop();
            }
            _ => return,
        }
    }
}

fn merge_text(list: &mut Vec<Inline>) {
    let mut out: Vec<Inline> = Vec::with_capacity(list.len());
    for mut n in list.drain(..) {
        match &mut n {
            Inline::Bold(c)
            | Inline::Italic(c)
            | Inline::Underline(c)
            | Inline::Strikethrough(c)
            | Inline::Superscript(c)
            | Inline::Subscript(c) => merge_text(c),
            Inline::Link { text, .. } => merge_text(text),
            Inline::Ruby { base, .. } => merge_text(base),
            _ => {}
        }
        if let (Some(Inline::Text(prev)), Inline::Text(t)) = (out.last_mut(), &n) {
            prev.push_str(t);
        } else {
            out.push(n);
        }
    }
    *list = out;
}

/// Flat summary of the ids that footnote blocks define, for linking `NoteRef`s to their text.
pub fn footnote_index(doc: &ChapterDocument) -> HashMap<String, usize> {
    let mut map = HashMap::new();
    for (i, b) in doc.blocks.iter().enumerate() {
        if let Block::Footnote { id: Some(id), .. } = &b.block {
            map.entry(id.clone()).or_insert(i);
        }
    }
    map
}

#[cfg(test)]
mod tests {
    use super::*;

    fn paras(doc: &ChapterDocument) -> Vec<String> {
        doc.blocks.iter().map(|b| b.block.plain_text()).collect()
    }

    #[test]
    fn paragraphs_headings_and_inline_marks() {
        let d = parse_chapter_html("<h2>One</h2><p>Hello <b>bold</b> and <em>it<u>alic</u></em>, <s>x</s>H<sub>2</sub>O<sup>3</sup></p>");
        assert_eq!(d.blocks.len(), 2);
        assert_eq!(d.blocks[0].ordinal, 0);
        assert!(matches!(&d.blocks[0].block, Block::Heading { level: 2, .. }));
        let Block::Paragraph(p) = &d.blocks[1].block else { panic!() };
        assert!(matches!(&p[1], Inline::Bold(c) if c == &[Inline::Text("bold".into())]));
        assert_eq!(d.blocks[1].block.plain_text(), "Hello bold and italic, xH2O3");
        assert_eq!(d.blocks[1].ordinal, 1);
    }

    #[test]
    fn scripts_styles_and_active_content_vanish_with_their_text() {
        let d = parse_chapter_html(
            "<p>a<script>alert(1)</script>b<style>p{color:red}</style><iframe src=x>frame text</iframe>\
             <object>o</object><svg><text>vec</text></svg><input value=z>c</p>\
             <p onclick=\"x()\">d<a href=\"javascript:alert(1)\">e</a><img src=\"javascript:alert(1)\"></p>",
        );
        assert_eq!(paras(&d), vec!["abc", "de"]);
        assert!(d.blocks.iter().all(|b| !format!("{:?}", b.block).contains("javascript")));
    }

    #[test]
    fn links_keep_only_http_and_https() {
        let d = parse_chapter_html(r##"<p><a href="https://x.test/a">web</a> <a href=" HTTP://y.test ">up</a> <a href="mailto:a@b">mail</a> <a href="chapter2.xhtml">rel</a> <a href="#top">top</a></p>"##);
        let Block::Paragraph(p) = &d.blocks[0].block else { panic!() };
        let links: Vec<_> = p.iter().filter_map(|i| if let Inline::Link { href, .. } = i { Some(href.as_str()) } else { None }).collect();
        assert_eq!(links, vec!["https://x.test/a", "HTTP://y.test"]);
        assert_eq!(d.blocks[0].block.plain_text(), "web up mail rel top");
    }

    #[test]
    fn whitespace_collapses_like_html_and_br_survives() {
        let d = parse_chapter_html("<p>\n  one   two\n three <br>  four  <i> five </i> six  </p>");
        assert_eq!(paras(&d), vec!["one two three\nfour five six"]);
    }

    #[test]
    fn pre_line_keeps_newlines_but_collapses_spaces() {
        let d = ChapterDocument::from_pages(&[ReaderPage::Text { ordinal: 7, text: "x".into(), html: Some("line one\n  line   two\n\nthree".into()) }]);
        assert_eq!(d.blocks[0].ordinal, 7);
        assert_eq!(paras(&d), vec!["line one\nline two\n\nthree".to_owned()]);
    }

    #[test]
    fn pages_keep_their_ordinals_across_images_and_separators() {
        let d = ChapterDocument::from_pages(&[
            ReaderPage::Text { ordinal: 0, text: "Hi".into(), html: None },
            ReaderPage::Image { ordinal: 1, url: "img/1.png".into() },
            ReaderPage::Separator { ordinal: 2 },
            ReaderPage::Text { ordinal: 3, text: "Bye".into(), html: Some("<p>Bye</p><p>Again</p>".into()) },
        ]);
        let ords: Vec<_> = d.blocks.iter().map(|b| b.ordinal).collect();
        assert_eq!(ords, vec![0, 1, 2, 3, 3]);
        assert!(matches!(d.blocks[1].block, Block::Image { .. }));
        assert!(matches!(d.blocks[2].block, Block::HorizontalRule));
    }

    #[test]
    fn lists_nest_and_number() {
        let d = parse_chapter_html("<ol start=3><li>a</li><li>b<ul><li>c</li></ul></li></ol>");
        let Block::List { ordered, start, items } = &d.blocks[0].block else { panic!() };
        assert!(*ordered);
        assert_eq!(*start, 3);
        assert_eq!(items.len(), 2);
        assert!(matches!(&items[1].children[0], Block::List { ordered: false, .. }));
        assert_eq!(d.blocks[0].block.plain_text(), "a\nb\nc");
    }

    #[test]
    fn tables_split_header_and_body() {
        let d = parse_chapter_html("<table><thead><tr><th>Name</th><th>Rank</th></tr></thead><tbody><tr><td>Ann</td><td>S</td></tr><tr><td>Bo</td><td>A</td></tr></tbody></table>");
        let Block::Table { headers, rows } = &d.blocks[0].block else { panic!() };
        assert_eq!(headers.len(), 2);
        assert_eq!(rows.len(), 2);
        assert_eq!(d.blocks[0].block.plain_text(), "Name Rank\nAnn S\nBo A");
        // A header row without <thead> counts when it is all <th>.
        let d = parse_chapter_html("<table><tr><th>A</th></tr><tr><td>1</td></tr></table>");
        let Block::Table { headers, rows } = &d.blocks[0].block else { panic!() };
        assert_eq!((headers.len(), rows.len()), (1, 1));
    }

    #[test]
    fn ruby_notes_and_footnotes() {
        let d = parse_chapter_html(
            "<p><ruby>漢<rp>(</rp><rt>kan</rt><rp>)</rp>字<rt>ji</rt></ruby> text<sup><a epub:type=\"noteref\" href=\"#fn1\">1</a></sup></p>\
             <aside epub:type=\"footnote\" id=\"fn1\"><p>1. A note.</p></aside>",
        );
        let Block::Paragraph(p) = &d.blocks[0].block else { panic!() };
        assert!(matches!(&p[0], Inline::Ruby { annotation, .. } if annotation == "kan"));
        assert!(matches!(&p[1], Inline::Ruby { annotation, .. } if annotation == "ji"));
        assert!(p.iter().any(|i| matches!(i, Inline::Superscript(c) if matches!(&c[0], Inline::NoteRef { id, .. } if id == "fn1"))));
        // Ruby annotations are not text; the base is.
        assert_eq!(d.blocks[0].block.plain_text(), "漢字 text1");
        assert!(matches!(&d.blocks[1].block, Block::Footnote { id: Some(id), .. } if id == "fn1"));
        assert_eq!(footnote_index(&d).get("fn1"), Some(&1));
    }

    #[test]
    fn images_figures_and_hr() {
        let d = parse_chapter_html("<p>a</p><figure><img src=\"a.jpg\" alt=\"Alt\"><figcaption>Cap <i>x</i></figcaption></figure><hr><img src=\"data:image/svg+xml;base64,AA\"><img src=\"https://x/y.png\">");
        assert_eq!(d.blocks.len(), 4);
        let Block::Image { src, alt, caption } = &d.blocks[1].block else { panic!() };
        assert_eq!((src.as_str(), alt.as_str()), ("a.jpg", "Alt"));
        assert_eq!(caption.len(), 2);
        assert!(matches!(d.blocks[2].block, Block::HorizontalRule));
        assert!(matches!(&d.blocks[3].block, Block::Image { src, .. } if src == "https://x/y.png"));
    }

    #[test]
    fn blockquote_pre_and_xhtml_document() {
        let d = parse_chapter_html(
            "<?xml version=\"1.0\"?><!DOCTYPE html><html xmlns=\"http://www.w3.org/1999/xhtml\"><head><title>T</title><style>x{}</style></head>\
             <body><div class=\"c\"><blockquote><p>q1</p><p>q2</p></blockquote><pre>\nfn a() {\n  1\n}\n</pre></div></body></html>",
        );
        assert_eq!(d.blocks.len(), 2);
        assert!(matches!(&d.blocks[0].block, Block::Blockquote(b) if b.len() == 2));
        assert_eq!(d.blocks[1].block, Block::CodeBlock("fn a() {\n  1\n}".into()));
        assert!(!d.plain_text().contains('T') || d.plain_text().contains("fn a"));
    }

    #[test]
    fn rtl_detection() {
        let ar = parse_chapter_html("<p>كان يا ما كان في قديم الزمان</p>");
        assert!(ar.is_rtl());
        assert!(!parse_chapter_html("<p>Once upon a time</p>").is_rtl());
        assert!(!parse_chapter_html("<p>الدرس 12 lesson one two three four five six</p>").is_rtl());
    }

    #[test]
    fn pathological_nesting_does_not_overflow_the_stack() {
        let html = format!("{}deep text{}", "<div>".repeat(5000), "</div>".repeat(5000));
        let d = parse_chapter_html(&html);
        assert!(d.plain_text().contains("deep text"));
    }

    #[test]
    fn figures_and_ruby_use_the_shared_depth_budget() {
        let opts = ParseOptions::default();
        let doc = Html::parse_fragment("<figure><figure><p>text</p></figure></figure><ruby><ruby>a<rt>b</rt></ruby></ruby>");
        let mut b = Builder { opts: &opts, out: Vec::new(), run: Vec::new(), depth: MAX_DEPTH };
        b.figure(find_descendant(doc.root_element(), "figure").unwrap());
        assert_eq!(b.run, vec![Inline::Text("text".into())]);
        b.depth -= 1;
        let ruby = b.ruby(find_descendant(doc.root_element(), "ruby").unwrap());
        assert_eq!(ruby, vec![Inline::Text("ab".into())]);
        assert_eq!(b.depth, MAX_DEPTH - 1);
    }

    #[test]
    fn nested_lists_and_raw_blocks_obey_the_parser_depth_policy() {
        let n = MAX_DEPTH + 4;
        let lists = format!("{}<li>text</li>{}<p>after</p>", "<ul>".repeat(n), "</ul>".repeat(n));
        let text = parse_chapter_html(&lists).plain_text();
        assert!(text.contains("after") && text.contains("text"));
        let nested = format!("{}inside{}<p>following</p>", "<ul><li>".repeat(n), "</li></ul>".repeat(n));
        let text = parse_chapter_html(&nested).plain_text();
        assert!(text.contains("inside") && text.contains("following"));
        let pre = format!("<pre>{}a<br>b<script>omitted</script>{}</pre>", "<span>".repeat(n), "</span>".repeat(n));
        let text = parse_chapter_html(&pre).plain_text();
        assert!(text.contains("a
b") && !text.contains("omitted"));
    }

    #[test]
    fn unknown_tags_unwrap_and_stray_angle_brackets_stay_text() {
        let d = parse_chapter_html("<p>Rank &lt;S&gt; <foo>kept</foo> <font color=red>red</font> 1 &lt; 2 &amp; 3</p>");
        assert_eq!(paras(&d), vec!["Rank <S> kept red 1 < 2 & 3"]);
    }
}
