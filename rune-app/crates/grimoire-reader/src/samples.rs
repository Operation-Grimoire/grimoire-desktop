//! Deterministic sample chapters used by the headless PNG scenes, the tests and the benchmark.

use crate::model::{ChapterInfo, ReaderModel};
use crate::parser::ChapterDocument;
use crate::theme::ReaderSettings;

/// A smooth RGBA gradient standing in for an illustration (`w`×`h`).
pub fn gradient_image(w: u32, h: u32) -> Vec<u8> {
    let mut out = Vec::with_capacity((w * h * 4) as usize);
    for y in 0..h {
        for x in 0..w {
            let fx = x as f32 / w as f32;
            let fy = y as f32 / h as f32;
            let wave = ((fx * 9.0).sin() * 0.5 + 0.5) * (1.0 - fy);
            let r = (30.0 + 160.0 * fx + 40.0 * wave) as u8;
            let g = (60.0 + 120.0 * (1.0 - fy) + 50.0 * wave) as u8;
            let b = (140.0 + 90.0 * fy + 25.0 * wave) as u8;
            out.extend_from_slice(&[r, g, b, 255]);
        }
    }
    out
}

pub const EN_HTML: &str = r#"
<h2>Chapter 12: The Lantern Road</h2>
<p>The rain had stopped an hour before dawn, but the road still shone like a strip of hammered tin. Mara kept her hood up anyway. <em>Habits keep you alive</em>, her grandfather used to say, and she had not yet found a reason to doubt him.</p>
<p>Behind her, the <strong>Lantern Road</strong> wound down through the pines toward the sea. Ahead lay the pass, and beyond it the city of Vesk, where nobody would ask what she carried or why her boots were worn through at the heel.</p>
<blockquote><p>"A map is only a promise someone made before they knew the weather."</p></blockquote>
<p>She repeated it under her breath until the words lost their meaning, then began again. It was a good way to walk.</p>
<img src="illustration-1.png" alt="The Lantern Road at dawn"/>
<p>By midmorning the pines gave way to scrub and loose stone. A <u>cairn</u> stood where the track forked, and someone had left a <s>broken</s> mended lantern on top of it, its glass patched with wax. Mara touched the cold brass and, for no reason she could name, lit it.</p>
<p>The flame caught at once. Far below, in the valley she had spent three days crossing, a second light answered, and then a third, as though the whole country had been waiting for a signal.</p>
<h3>What the lanterns meant</h3>
<p>Nobody had told her about the lanterns. She stood very still, listening to the wind move through the stones, and understood that whatever she had been running from had just learned exactly where she was.</p>
<p>She picked up her pack and went on, faster now, not toward the pass but off the road entirely, into the scrub where a lantern could not follow.</p>
"#;

pub const AR_HTML: &str = r#"
<h2>الفصل الثالث: طريق الفوانيس</h2>
<p>توقف المطر قبل الفجر بساعة، لكن الطريق ظل يلمع كشريط من الصفيح المطروق. أبقت مَيْسون غطاء رأسها مرفوعاً رغم ذلك، فقد كان جدّها يقول: <em>العادات هي التي تُبقيك حيّاً</em>، ولم تجد بعد سبباً للشك فيه.</p>
<p>خلفها كان <strong>طريق الفوانيس</strong> يلتف نازلاً بين الصنوبر نحو البحر. وأمامها الممر، وما وراءه مدينة فاسك التي لن يسألها فيها أحد عمّا تحمله ولا لماذا تآكلت أحذيتها عند الكعب.</p>
<blockquote><p>«الخريطة ليست إلا وعداً قطعه أحدهم قبل أن يعرف حال الطقس.»</p></blockquote>
<p>ظلت تردد العبارة همساً حتى فقدت كلماتها معناها، ثم بدأت من جديد. كانت طريقة جيدة للمشي.</p>
<p>مع منتصف الصباح تراجع الصنوبر أمام الشجيرات والحجارة المتناثرة. وعند مفترق المسار وقف كومة حجارة، وقد ترك أحدهم فوقها فانوساً نحاسياً مرمَّماً بالشمع. لمست مَيْسون النحاس البارد وأشعلته دون أن تعرف لماذا.</p>
<p>اشتعلت الشعلة فوراً. وفي الوادي البعيد الذي قضت ثلاثة أيام في عبوره أجاب ضوء ثانٍ، ثم ثالث، كأن البلاد كلها كانت تنتظر إشارة.</p>
"#;

pub const TABLE_HTML: &str = r##"
<p>Mara kept a ledger of what the caravan carried<sup><a href="#fn1" epub:type="noteref">1</a></sup>. The totals, as she copied them out that night:</p>
<table>
<thead><tr><th>Cargo</th><th>Weight</th><th>Destination</th></tr></thead>
<tbody>
<tr><td>Lamp oil</td><td>40 casks</td><td>Vesk</td></tr>
<tr><td>Salt fish</td><td>12 crates</td><td>The pass</td></tr>
<tr><td>Brass fittings</td><td>3 chests</td><td>Vesk</td></tr>
</tbody>
</table>
<hr/>
<p>Three rules governed the road:</p>
<ul>
<li>Never light a lantern you did not trim yourself.</li>
<li>Answer every light with a light.</li>
<li>Leave the cairn as you found it, <em>mostly</em>.</li>
</ul>
<p>An old guidebook gave the pass its name as <ruby>隘<rt>ai</rt></ruby>, a character nobody in the caravan could read aloud, and the water formula scrawled beside it: H<sub>2</sub>O, and E = mc<sup>2</sup> for luck.</p>
<aside epub:type="footnote" id="fn1"><p>1. Oil first, then fish, then brass. The order never changed in nine years.</p></aside>
"##;

pub fn info(title: &str, number: usize, total: usize) -> ChapterInfo {
    ChapterInfo {
        title: title.to_owned(),
        book_title: "The Lantern Road".to_owned(),
        number,
        total,
        has_previous: number > 1,
        has_next: number < total,
        read: false,
        incognito: false,
    }
}

/// A model with `html` opened as chapter `number` of `total`.
pub fn model(html: &str, title: &str, number: usize, total: usize, settings: ReaderSettings) -> ReaderModel {
    let mut m = ReaderModel::new(settings);
    m.set_viewport(1280.0, 800.0);
    m.open_chapter(ChapterDocument::parse(html), info(title, number, total), None);
    m
}

/// `words` words of deterministic prose in paragraphs of about 90 words each.
pub fn long_html(words: usize) -> String {
    const VOCAB: [&str; 24] = [
        "the", "lantern", "road", "wound", "through", "quiet", "pines", "and", "she", "walked", "slowly", "under", "grey", "morning", "light", "while",
        "somewhere", "a", "bell", "rang", "once", "twice", "never", "again",
    ];
    let mut out = String::new();
    let mut n = 0;
    let mut seed = 7u32;
    while n < words {
        out.push_str("<p>");
        for k in 0..90.min(words - n) {
            seed = seed.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
            if k > 0 {
                out.push(' ');
            }
            out.push_str(VOCAB[(seed >> 16) as usize % VOCAB.len()]);
            if k % 17 == 16 {
                out.push(',');
            }
            n += 1;
        }
        out.push_str(".</p>\n");
    }
    out
}
