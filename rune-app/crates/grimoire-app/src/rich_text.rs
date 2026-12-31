//! A synopsis as plain text, by the same rule as the window's `src/utils/safeHtml.tsx`: only known tags are
//! markup. Text such as `Book 1 <The Beginning>` or `<I am a cat>` stays text, and each entity is read once.

/// Inline tags, and one-letter ones, count as markup only bare or with `name=value` attributes.
const STRICT: &[&str] = &[
    "br", "p", "i", "em", "b", "strong", "u", "s", "del", "strike", "sub", "sup", "code", "a", "q",
    "small", "big", "mark", "cite", "abbr", "ins", "font", "img",
];
/// Structural tags may also carry bare lowercase attributes, such as `<div hidden>`.
#[rustfmt::skip]
const LOOSE: &[&str] = &[
    "div", "span", "blockquote", "hr", "h1", "h2", "h3", "h4", "h5", "h6", "ul", "ol", "li",
    "center", "table", "thead", "tbody", "tr", "td", "th", "pre", "section", "article", "header",
    "footer", "figure", "figcaption", "dl", "dt", "dd",
];
/// Tags that start and end a paragraph of their own.
#[rustfmt::skip]
const PARAGRAPHS: &[&str] = &[
    "p", "blockquote", "h1", "h2", "h3", "h4", "h5", "h6", "ul", "ol", "table", "pre", "section",
    "article", "header", "footer", "figure",
];
/// Tags that start and end a line of their own.
#[rustfmt::skip]
const LINES: &[&str] = &[
    "br", "div", "li", "hr", "tr", "center", "dl", "dt", "dd", "figcaption", "thead", "tbody",
];

/// `raw` as plain text: line breaks where the markup breaks lines (`<br>`, `<p>`, ...), a blank line between
/// paragraphs, the text of every other known tag, and each entity decoded once. Text with no known tag keeps
/// its own line breaks.
pub fn plain_text(raw: &str) -> String {
    let markup = has_tag(raw);
    let mut out = String::with_capacity(raw.len());
    let mut rest = raw;
    while let Some(at) = rest.find(['<', '&']) {
        push_text(&mut out, &rest[..at], markup);
        rest = &rest[at..];
        if rest.starts_with('&') {
            let (text, used) = entity(rest);
            out.push_str(&text);
            rest = &rest[used..];
        } else if let Some(end) = rest.starts_with("<!--").then(|| rest.find("-->")).flatten() {
            rest = &rest[end + 3..];
        } else if let Some((name, used)) = tag(rest) {
            if PARAGRAPHS.contains(&name.as_str()) {
                out.push_str("\n\n");
            } else if LINES.contains(&name.as_str()) {
                out.push('\n');
            } else if matches!(name.as_str(), "td" | "th") {
                out.push(' ');
            }
            rest = &rest[used..];
        } else {
            out.push('<');
            rest = &rest[1..];
        }
    }
    push_text(&mut out, rest, markup);
    tidy(&out)
}

/// In markup, a line break of the source is a space like any other.
fn push_text(out: &mut String, text: &str, markup: bool) {
    if markup {
        out.extend(
            text.chars()
                .map(|c| if c == '\n' || c == '\r' { ' ' } else { c }),
        );
    } else {
        out.push_str(text);
    }
}

/// One space between words, no space at either end of a line, and at most one blank line in a row.
fn tidy(text: &str) -> String {
    let mut lines = Vec::new();
    let mut blank = 0;
    for line in text.replace("\r\n", "\n").split('\n') {
        let words = line
            .split([' ', '\t', '\u{a0}'])
            .filter(|w| !w.is_empty())
            .collect::<Vec<_>>()
            .join(" ");
        if words.is_empty() {
            blank += 1;
            continue;
        }
        if !lines.is_empty() && blank > 0 {
            lines.push(String::new());
        }
        blank = 0;
        lines.push(words);
    }
    lines.join("\n")
}

fn has_tag(text: &str) -> bool {
    text.match_indices('<')
        .any(|(at, _)| tag(&text[at..]).is_some())
}

/// The lowercase name of the known tag that `text` starts with, and its length, or `None` when the `<` is text.
fn tag(text: &str) -> Option<(String, usize)> {
    let bytes = text.as_bytes();
    let mut i = 1;
    if bytes.get(i) == Some(&b'/') {
        i += 1;
    }
    let start = i;
    while bytes.get(i).is_some_and(u8::is_ascii_alphanumeric) {
        i += 1;
    }
    let written = &text[start..i];
    // One-letter names stay lowercase: "Rank <S>" or "<A>-grade" is a grade, not markup.
    if written.len() == 1 && written.bytes().any(|b| b.is_ascii_uppercase()) {
        return None;
    }
    let name = written.to_ascii_lowercase();
    let loose = LOOSE.contains(&name.as_str());
    if !loose && !STRICT.contains(&name.as_str()) {
        return None;
    }
    loop {
        let spaced = i;
        while bytes.get(i).is_some_and(u8::is_ascii_whitespace) {
            i += 1;
        }
        match bytes.get(i) {
            Some(b'>') => return Some((name, i + 1)),
            Some(b'/') if bytes.get(i + 1) == Some(&b'>') => return Some((name, i + 2)),
            Some(_) if i > spaced => i = attribute(bytes, i, loose)?,
            _ => return None,
        }
    }
}

/// Where the attribute at `i` ends: `name=value`, or a bare lowercase name in a `loose` tag.
fn attribute(bytes: &[u8], mut i: usize, loose: bool) -> Option<usize> {
    let start = i;
    while bytes
        .get(i)
        .is_some_and(|&b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b':' | b'-'))
    {
        i += 1;
    }
    if i == start {
        return None;
    }
    let name = &bytes[start..i];
    let mut j = i;
    while bytes.get(j).is_some_and(u8::is_ascii_whitespace) {
        j += 1;
    }
    if bytes.get(j) != Some(&b'=') {
        let bare = name[0].is_ascii_lowercase()
            && name
                .iter()
                .all(|&b| b.is_ascii_lowercase() || b.is_ascii_digit() || matches!(b, b':' | b'-'));
        return (loose && bare).then_some(i);
    }
    j += 1;
    while bytes.get(j).is_some_and(u8::is_ascii_whitespace) {
        j += 1;
    }
    match bytes.get(j)? {
        &quote @ (b'"' | b'\'') => {
            let close = bytes[j + 1..].iter().position(|&b| b == quote)?;
            Some(j + close + 2)
        }
        _ => {
            let from = j;
            while bytes.get(j).is_some_and(|&b| {
                !b.is_ascii_whitespace() && !matches!(b, b'"' | b'\'' | b'<' | b'>' | b'=' | b'`')
            }) {
                j += 1;
            }
            (j > from).then_some(j)
        }
    }
}

/// The entity that `text` starts with, decoded, and its length; a lone `&` is itself.
fn entity(text: &str) -> (String, usize) {
    let Some(end) = text[1..]
        .find(';')
        .map(|at| at + 1)
        .filter(|&end| end <= 10)
    else {
        return ("&".into(), 1);
    };
    let body = &text[1..end];
    let decoded = if let Some(number) = body.strip_prefix('#') {
        let code = match number.strip_prefix(['x', 'X']) {
            Some(hex) => u32::from_str_radix(hex, 16).ok(),
            None => number.parse().ok(),
        };
        code.and_then(char::from_u32).filter(|&c| c != '\0')
    } else {
        Some(match body {
            "amp" => '&',
            "lt" => '<',
            "gt" => '>',
            "quot" => '"',
            "apos" => '\'',
            "nbsp" => ' ',
            "hellip" => '…',
            "mdash" => '—',
            "ndash" => '–',
            "lsquo" => '‘',
            "rsquo" => '’',
            "ldquo" => '“',
            "rdquo" => '”',
            "laquo" => '«',
            "raquo" => '»',
            "middot" => '·',
            "bull" => '•',
            "copy" => '©',
            "reg" => '®',
            "trade" => '™',
            _ => return ("&".into(), 1),
        })
    };
    match decoded {
        Some(c) => (c.to_string(), end + 1),
        None => ("&".into(), 1),
    }
}

#[cfg(test)]
mod tests {
    use super::plain_text;

    #[test]
    fn a_source_synopsis_reads_as_paragraphs_without_its_markup() {
        let raw = "A boy finds a lantern.<br><br>It leads him <i>somewhere</i> else.<br />\
                   Read more on <a href=\"https://example.org/novel\" target=\"_blank\">the site</a>.";
        assert_eq!(
            plain_text(raw),
            "A boy finds a lantern.\n\nIt leads him somewhere else.\nRead more on the site."
        );
        let paragraphs = "<p class=\"intro\">First part.</p>\n<p>Second part.</p>";
        assert_eq!(plain_text(paragraphs), "First part.\n\nSecond part.");
        assert_eq!(plain_text("One<BR>Two<br/>Three"), "One\nTwo\nThree");
    }

    #[test]
    fn angle_brackets_that_are_not_markup_stay() {
        assert_eq!(
            plain_text("Book 1 <The Beginning>"),
            "Book 1 <The Beginning>"
        );
        assert_eq!(
            plain_text("Book 1 <The Beginning><br>Book 2 <The End>"),
            "Book 1 <The Beginning>\nBook 2 <The End>"
        );
        assert_eq!(
            plain_text("Rank <S> hunter, x < y"),
            "Rank <S> hunter, x < y"
        );
        assert_eq!(plain_text("<I am a cat>"), "<I am a cat>");
    }

    #[test]
    fn each_entity_is_read_once() {
        assert_eq!(
            plain_text("Write &amp;lt;b&amp;gt; for bold"),
            "Write &lt;b&gt; for bold"
        );
        assert_eq!(
            plain_text("Tom &amp; Jerry &#8211; &quot;Part&nbsp;1&quot;"),
            "Tom & Jerry – \"Part 1\""
        );
        assert_eq!(
            plain_text("AT&T & friends &unknown;"),
            "AT&T & friends &unknown;"
        );
        assert_eq!(plain_text("&lt;p&gt;shown&lt;/p&gt;"), "<p>shown</p>");
    }

    #[test]
    fn plain_text_keeps_its_own_lines() {
        assert_eq!(plain_text("  One\nTwo\n\n\n\nThree  "), "One\nTwo\n\nThree");
        assert_eq!(plain_text("<!-- note -->Shown"), "Shown");
    }
}
