//! System voices run locally. Pass book text over stdin, never in process arguments.
//! The CLI engines expose paragraph completion, so word timing is an estimate.
use grimoire_core::DesktopPreferences;
use grimoire_reader::{
    ProgressEvent, ReaderEvent, ReaderModel, ReadingCheckpoint, SpokenRange, TopOfPage,
};
use std::{
    io::Write,
    process::{Child, Command, Stdio},
    time::{Duration, Instant},
};

#[derive(Default)]
pub(super) struct Speech {
    process: Option<Child>,
    offset: usize,
    cloud_text: Option<String>,
    playing: Option<CloudPlayback>,
    next_chunk: Option<usize>,
    page: usize,
    started: Option<Instant>,
    words: Vec<(usize, usize)>,
    pub advance: bool,
    pub error: Option<&'static str>,
    pub choosing_voice: bool,
    paused: bool,
}

fn engine(p: &DesktopPreferences) -> Command {
    let rate = p.rate.unwrap_or(10).clamp(5, 30);
    let pitch = p.pitch.unwrap_or(10).clamp(1, 20);
    #[cfg(target_os = "windows")]
    {
        let mut cmd = powershell();
        cmd.env("GRIMOIRE_VOICE", p.voice.as_deref().unwrap_or_default())
            .env("GRIMOIRE_RATE", (rate - 10).clamp(-10, 10).to_string())
            .env("GRIMOIRE_PITCH", format!("{:+}", (pitch - 10) * 5))
            .args(["-NoProfile", "-NonInteractive", "-Command", r#"$ErrorActionPreference='Stop'
Add-Type -AssemblyName System.Speech
$s=New-Object System.Speech.Synthesis.SpeechSynthesizer
if ($env:GRIMOIRE_VOICE) {$s.SelectVoice($env:GRIMOIRE_VOICE)}
$s.Rate=[int]$env:GRIMOIRE_RATE
[Console]::InputEncoding=[Text.Encoding]::UTF8
$text=[Security.SecurityElement]::Escape([Console]::In.ReadToEnd())
$s.SpeakSsml("<speak xmlns='http://www.w3.org/2001/10/synthesis' version='1.0' xml:lang='$($s.Voice.Culture.Name)'><prosody pitch='$env:GRIMOIRE_PITCH%'>$text</prosody></speak>")"#]);
        cmd
    }
    #[cfg(not(target_os = "windows"))]
    {
        #[cfg(target_os = "macos")]
        let mut cmd = Command::new("say");
        #[cfg(not(target_os = "macos"))]
        let mut cmd = {
            let mut c = Command::new("espeak-ng");
            c.args(["--stdin", "-p", &(pitch * 5).min(99).to_string()]);
            c
        };
        #[cfg(target_os = "macos")]
        {
            let _ = pitch;
            cmd.arg("-r");
        }
        #[cfg(not(target_os = "macos"))]
        cmd.arg("-s");
        cmd.arg((rate * 17).to_string());
        if let Some(name) = p.voice.as_ref().filter(|name| !name.is_empty()) {
            cmd.arg("-v").arg(name);
        }
        cmd
    }
}

impl Drop for Speech {
    fn drop(&mut self) {
        self.stop();
    }
}
impl Speech {
    pub fn stop(&mut self) {
        if let Some(mut child) = self.process.take() {
            let _ = child.kill();
            let _ = child.wait();
        }
        self.cloud_text = None;
        self.playing = None;
        self.next_chunk = None;
        self.paused = false;
        self.error = None;
        self.choosing_voice = false;
        self.advance = false;
        self.started = None;
    }
    pub fn toggle(&mut self, r: &mut ReaderModel, p: &DesktopPreferences) {
        if self.process.is_some() || self.playing.is_some() || self.cloud_text.is_some() {
            self.offset = r
                .speech
                .and_then(|range| range.chars)
                .map_or(self.offset, |word| word.0);
            self.stop();
            self.paused = true;
        } else if self.paused {
            self.paused = false;
            self.play(r, p);
        } else {
            self.start(r, p);
        }
    }
    pub fn command(&mut self, r: &mut ReaderModel, p: &DesktopPreferences, key: &str) -> bool {
        match key {
            "p" => self.toggle(r, p),
            "r" if r.speech.is_some() => {
                self.stop();
                r.set_speech(None);
            }
            "," | "." if r.speech.is_some() => {
                let pages = r.chapter_text().pages();
                let next = if key == "," {
                    pages[..self.page]
                        .iter()
                        .rposition(|(_, text)| !text.trim().is_empty())
                } else {
                    readable_from(pages, self.page + 1)
                };
                if let Some(index) = next {
                    let paused = self.paused;
                    self.stop();
                    self.page = index;
                    self.offset = 0;
                    if paused {
                        self.paused = true;
                        r.set_speech(Some(SpokenRange {
                            ordinal: pages[index].0,
                            chars: None,
                        }));
                    } else {
                        self.play(r, p);
                    }
                }
            }
            _ => return false,
        }
        true
    }
    pub fn voice_changed(&mut self, r: &mut ReaderModel, p: &DesktopPreferences) {
        self.choosing_voice = false;
        if self.process.is_some() || self.playing.is_some() || self.cloud_text.is_some() {
            self.offset = r
                .speech
                .and_then(|range| range.chars)
                .map_or(self.offset, |word| word.0);
            self.stop();
            self.play(r, p);
        }
    }
    pub fn paused(&self) -> bool {
        self.paused
    }
    pub fn start(&mut self, r: &mut ReaderModel, p: &DesktopPreferences) {
        let cp = r.speech_checkpoint();
        let pos = cp.paragraph_index;
        self.stop();
        let pages = r.chapter_text().pages();
        let start = pages.partition_point(|(o, _)| *o < pos);
        let Some(index) = readable_from(pages, start) else {
            self.error = Some("readAloud.noReadableText");
            r.set_speech(None);
            return;
        };
        self.page = index;
        self.offset = if pages[index].0 == pos {
            start_offset(&pages[index].1, cp.char_offset)
        } else {
            0
        };
        self.play(r, p);
    }
    fn play(&mut self, r: &mut ReaderModel, p: &DesktopPreferences) {
        self.error = None;
        let pages = r.chapter_text().pages();
        let Some((ordinal, text)) = pages.get(self.page) else {
            self.stop();
            r.set_speech(None);
            if p.auto_advance && r.info.has_next {
                self.advance = true;
                r.push_event(ReaderEvent::NextChapter);
            }
            return;
        };
        let first = text
            .char_indices()
            .nth(self.offset)
            .map_or(0, |(idx, _)| idx);
        let remaining = &text[first..];
        let spoken = if p.cloud_speech {
            cloud_chunk(remaining)
        } else {
            remaining
        };
        self.next_chunk =
            (spoken.len() < remaining.len()).then(|| self.offset + spoken.chars().count());
        if p.cloud_speech {
            if p.cloud_voice.is_none() {
                self.error = Some("readAloud.noVoice");
                r.set_speech(None);
                return;
            }
            self.cloud_text = Some(spoken.to_owned());
        } else {
            let mut cmd = engine(p);
            cmd.stdin(Stdio::piped())
                .stdout(Stdio::null())
                .stderr(Stdio::null());
            let child = cmd.spawn();
            #[cfg(not(any(target_os = "macos", target_os = "windows")))]
            let child = if child
                .as_ref()
                .is_err_and(|e| e.kind() == std::io::ErrorKind::NotFound)
            {
                Command::new("espeak")
                    .args(cmd.get_args())
                    .stdin(Stdio::piped())
                    .stdout(Stdio::null())
                    .stderr(Stdio::null())
                    .spawn()
            } else {
                child
            };
            let Ok(mut child) = child else {
                self.error = Some("readAloud.unavailable");
                r.set_speech(None);
                return;
            };
            let mut stdin = child.stdin.take().expect("piped voice input");
            let bytes = spoken.as_bytes().to_vec();
            std::thread::spawn(move || {
                let _ = stdin.write_all(&bytes);
            });
            self.process = Some(child);
            self.started = Some(Instant::now());
        }
        self.words.clear();
        let mut start = None;
        for (index, ch) in spoken.chars().chain([' ']).enumerate() {
            let i = self.offset + index;
            if ch.is_whitespace() {
                if let Some(from) = start.take() {
                    self.words.push((from, i));
                }
            } else {
                start.get_or_insert(i);
            }
        }
        r.set_speech(Some(SpokenRange {
            ordinal: *ordinal,
            chars: self.words.first().copied(),
        }));
    }
    pub fn poll(&mut self, r: &mut ReaderModel, p: &DesktopPreferences, tx: &mut rune::Tx) -> bool {
        if self.cloud_text.is_some() {
            tx.wake_after(Duration::from_millis(1));
            return false;
        }
        if self.process.is_none() && self.playing.is_none() {
            return false;
        }
        tx.wake_after(Duration::from_millis(70));
        let status = if let Some(child) = self.process.as_mut() {
            child
                .try_wait()
                .map(|status| status.map(|s| s.success()))
                .map_err(|_| "readAloud.systemVoiceFailed")
        } else {
            match self.playing.as_ref().unwrap().events.try_recv() {
                Ok(Ok(false)) => {
                    self.started.get_or_insert_with(Instant::now);
                    Ok(None)
                }
                Ok(Ok(true)) => Ok(Some(true)),
                Ok(Err(msg)) => Err(msg),
                Err(std::sync::mpsc::TryRecvError::Empty) => Ok(None),
                _ => Err("readAloud.playError"),
            }
        };
        match status {
            Ok(None) => {
                let Some(start) = self.started else {
                    return false;
                };
                let elapsed = start.elapsed().as_secs_f32();
                let index =
                    (elapsed * p.rate.unwrap_or(10).clamp(5, 30) as f32 * 17. / 60.) as usize;
                if let Some(mut range) = r.speech
                    && let Some(&word) = self.words.get(index)
                    && range.chars != Some(word)
                {
                    range.chars = Some(word);
                    r.set_speech(Some(range));
                    return true;
                }
                false
            }
            Ok(Some(true)) => {
                self.process = None;
                self.playing = None;
                self.started = None;
                if let Some(next) = self.next_chunk.take() {
                    self.offset = next;
                    self.play(r, p);
                    return true;
                }
                self.offset = 0;
                let pages = r.chapter_text().pages();
                self.page = readable_from(pages, self.page + 1).unwrap_or(pages.len());
                let top = r.chapter_text().pages().get(self.page).map_or(
                    TopOfPage::End,
                    |(ordinal, _)| TopOfPage::Text {
                        ordinal: *ordinal,
                        letter: 0,
                    },
                );
                let checkpoint =
                    ReadingCheckpoint::capture(r.flow().places(), r.chapter_text(), top);
                r.push_event(ReaderEvent::Progress(ProgressEvent::Save {
                    user_initiated: false,
                    checkpoint,
                    recording: !r.info.incognito,
                    final_save: top == TopOfPage::End,
                }));
                if top == TopOfPage::End && !r.info.incognito {
                    r.push_event(ReaderEvent::Progress(ProgressEvent::ChapterRead {
                        after_scroll: false,
                    }));
                    r.push_event(ReaderEvent::Progress(ProgressEvent::ReadingPaused));
                }
                self.play(r, p);
                true
            }
            _ => {
                self.stop();
                self.error = Some(status.err().unwrap_or("readAloud.systemVoiceFailed"));
                r.set_speech(None);
                true
            }
        }
    }
}

fn start_offset(text: &str, letter: u32) -> usize {
    let byte = grimoire_reader::progress::byte_offset_of_letter(text, letter);
    let prefix = &text[..byte];
    let inside = text[byte..]
        .chars()
        .next()
        .is_some_and(|ch| !ch.is_whitespace());
    if inside {
        prefix
            .rsplit_once(char::is_whitespace)
            .map_or(0, |(prev, _)| prev.chars().count() + 1)
    } else {
        prefix.chars().count()
    }
}

// The provider counts UTF-16 code units, including both halves of astral characters.
fn cloud_chunk(text: &str) -> &str {
    let mut units = 0;
    let mut boundary = None;
    for (index, ch) in text.char_indices() {
        units += ch.len_utf16();
        if units > 3500 {
            return &text[..boundary.unwrap_or(index)];
        }
        if ch.is_whitespace() && units >= 1700 {
            boundary = Some(index + ch.len_utf8());
        }
    }
    text
}
struct CloudPlayback {
    events: std::sync::mpsc::Receiver<Result<bool, &'static str>>,
    task: tokio::task::JoinHandle<()>,
    rpc: std::sync::Arc<grimoire_core::Rpc>,
}
impl Drop for CloudPlayback {
    fn drop(&mut self) {
        self.task.abort();
        let _ = self.rpc.notify("elevenLabsCancel");
    }
}

pub(super) fn dispatch_cloud(s: &mut crate::State) {
    let Some(text) = s.reader.speech.cloud_text.take() else {
        return;
    };
    let p = &s.settings.prefs;
    let Some((engine, rpc)) = s
        .engine
        .as_ref()
        .zip(s.rpc())
        .filter(|_| p.cloud_speech && s.startup.state.as_ref().is_some_and(|m| !m.offline))
    else {
        s.reader.speech.error = Some(if s.startup.state.as_ref().is_some_and(|m| m.offline) {
            "chapterList.offline"
        } else {
            "errors.engineUnavailable"
        });
        s.reader.model.set_speech(None);
        return;
    };
    let request = serde_json::json!({"text":text,"voice":p.cloud_voice,"model":p.cloud_model.as_deref().unwrap_or("eleven_multilingual_v2"),
        "rate":(p.rate.unwrap_or(10) as f64/10.).clamp(0.7,1.2)});
    let (tx, events) = std::sync::mpsc::sync_channel(1);
    let client = rpc.clone();
    let task = engine.runtime.spawn(async move {
        use base64::Engine;
        let reply = client
            .query::<serde_json::Value>("elevenLabsSynthesize", request)
            .await;
        let result = match reply {
            Ok(value) => value,
            Err(_) => {
                let _ = tx.send(Err("readAloud.request"));
                return;
            }
        };
        let Some(bytes) = result["audio"]
            .as_str()
            .and_then(|v| base64::engine::general_purpose::STANDARD.decode(v).ok())
        else {
            let _ = tx.send(Err(provider_error(&result)));
            return;
        };
        tokio::task::spawn_blocking(move || {
            let play = || -> Option<()> {
                let stream = rodio::OutputStreamBuilder::open_default_stream().ok()?;
                let source = rodio::Decoder::try_from(std::io::Cursor::new(bytes)).ok()?;
                let sink = rodio::Sink::connect_new(stream.mixer());
                sink.append(source);
                // Closing the session drops the receiver and stops playback within one tick.
                while !sink.empty() {
                    // Coalesce playback ticks if the window is idle.
                    if let Err(std::sync::mpsc::TrySendError::Disconnected(_)) =
                        tx.try_send(Ok(false))
                    {
                        return None;
                    }
                    std::thread::sleep(Duration::from_millis(60));
                }
                Some(())
            };
            let status = play().map(|_| true).ok_or("readAloud.playError");
            let _ = tx.send(status);
        });
    });
    s.reader.speech.playing = Some(CloudPlayback { events, task, rpc });
}
pub(super) fn provider_error(value: &serde_json::Value) -> &'static str {
    match value["error"].as_str() {
        Some("auth") => "readAloud.auth",
        Some("plan") => "readAloud.plan",
        Some("limit") => "readAloud.limit",
        Some("missing") => "readAloud.missing",
        Some("storage") => "readAloud.storage",
        _ => "readAloud.request",
    }
}

fn readable_from(pages: &[(u32, String)], start: usize) -> Option<usize> {
    pages
        .iter()
        .enumerate()
        .skip(start)
        .find(|(_, (_, text))| !text.trim().is_empty())
        .map(|(index, _)| index)
}

#[cfg(windows)]
fn powershell() -> Command {
    use std::os::windows::process::CommandExt;
    let mut command = Command::new("powershell.exe");
    command.creation_flags(0x08000000); // CREATE_NO_WINDOW
    command
}

pub(super) fn system_voices() -> Vec<String> {
    #[cfg(target_os = "macos")]
    let output = std::process::Command::new("say").args(["-v", "?"]).output();
    #[cfg(target_os = "windows")]
    let output = powershell()
        .args([
            "-NoProfile",
            "-NonInteractive",
            "-Command",
            r#"
[Console]::OutputEncoding=[Text.Encoding]::UTF8
Add-Type -AssemblyName System.Speech
(New-Object System.Speech.Synthesis.SpeechSynthesizer).GetInstalledVoices() |
  Where-Object Enabled | ForEach-Object { $_.VoiceInfo.Name }"#,
        ])
        .output();
    #[cfg(not(any(target_os = "macos", target_os = "windows")))]
    let output = std::process::Command::new("espeak-ng")
        .arg("--voices")
        .output()
        .or_else(|_| {
            std::process::Command::new("espeak")
                .arg("--voices")
                .output()
        });
    let Ok(output) = output else { return vec![] };
    if !output.status.success() {
        return vec![];
    }
    parse_voices(
        std::env::consts::OS,
        &String::from_utf8_lossy(&output.stdout),
    )
}

fn parse_voices(os: &str, list: &str) -> Vec<String> {
    let mut voices: Vec<_> = list
        .lines()
        .filter_map(|line| {
            if os == "windows" {
                Some(line.trim().to_owned())
            } else if os == "macos" {
                let mut parts = line
                    .split('#')
                    .next()?
                    .split_whitespace()
                    .collect::<Vec<_>>();
                parts.pop();
                Some(parts.join(" "))
            } else {
                let mut words = line.split_whitespace();
                words.next()?.parse::<u32>().ok()?;
                Some(words.nth(2)?.to_owned())
            }
        })
        .filter(|v| !v.is_empty())
        .collect();
    voices.sort();
    voices.dedup();
    voices
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn speech_boundaries_respect_emoji_and_provider_limit() {
        assert_eq!(start_offset("Hi 🌍 world", 5), 5);
        let text = "🎉".repeat(2000);
        assert_eq!(cloud_chunk(&text).chars().count(), 1750);
        let mut r = grimoire_reader::samples::model(
            "<p>One two three</p>",
            "Book",
            1,
            1,
            Default::default(),
        );
        let p = DesktopPreferences {
            cloud_speech: true,
            cloud_voice: Some("sample".into()),
            ..Default::default()
        };
        let mut voice = Speech::default();
        voice.start(&mut r, &p);
        r.speech.as_mut().unwrap().chars = Some((4, 7));
        voice.toggle(&mut r, &p);
        assert!(voice.paused());
        voice.toggle(&mut r, &p);
        assert_eq!(voice.cloud_text.as_deref(), Some("two three"));
        voice.stop();
    }

    #[test]
    fn cloud_unavailable_distinguishes_offline_and_disconnected() {
        let mut s = crate::State::default();
        s.scene("en", false);
        s.settings.prefs.cloud_speech = true;
        for (offline, key) in [
            (true, "chapterList.offline"),
            (false, "errors.engineUnavailable"),
        ] {
            std::sync::Arc::make_mut(s.startup.state.as_mut().unwrap()).offline = offline;
            s.reader.speech.cloud_text = Some("Chapter".into());
            dispatch_cloud(&mut s);
            assert_eq!(s.reader.speech.error, Some(key));
            assert!(s.reader.speech.cloud_text.is_none());
        }
    }

    #[test]
    fn voice_names_match_engine_selectors() {
        assert_eq!(
            parse_voices(
                "linux",
                "Pty Language Age/Gender VoiceName File\n 5 ar M Arabic sem/ar\n 5 ar M Arabic sem/ar"
            ),
            ["Arabic"]
        );
        assert_eq!(
            parse_voices(
                "macos",
                "Sandy (English (US)) en_US # Hello\nMajed ar_SA # مرحبا"
            ),
            ["Majed", "Sandy (English (US))"]
        );
        assert_eq!(
            parse_voices("windows", "Microsoft Zira Desktop\r\nMicrosoft هدى\r\n").len(),
            2
        );
    }

    // Isolate PATH in a subprocess so no other test can accidentally use the fixture.
    #[cfg(target_os = "linux")]
    #[test]
    fn local_engine_receives_text_on_stdin_and_resumes_with_selected_voice() {
        use std::{fs, os::unix::fs::PermissionsExt};
        if std::env::var_os("GRIMOIRE_TEST_VOICE").is_none() {
            let dir = tempfile::tempdir().unwrap();
            let program = dir.path().join("espeak-ng");
            fs::write(
                &program,
                r#"#!/bin/sh
if [ "$1" = "--voices" ]; then
  echo ' 5 ar M Arabic sem/ar'
  exit
fi
echo "$@" > args
/bin/cat > input
exec /bin/sleep 10
"#,
            )
            .unwrap();
            fs::set_permissions(&program, fs::Permissions::from_mode(0o700)).unwrap();
            let status = Command::new(std::env::current_exe().unwrap())
                .current_dir(dir.path())
                .env("PATH", dir.path())
                .env("GRIMOIRE_TEST_VOICE", "1")
                .arg("local_engine_receives_text_on_stdin_and_resumes_with_selected_voice")
                .output()
                .unwrap();
            assert!(
                status.status.success(),
                "{}",
                String::from_utf8_lossy(&status.stdout)
            );
            return;
        }
        let mut r = grimoire_reader::samples::model(
            "<p>مرحبا بالعالم</p>",
            "Title",
            1,
            1,
            Default::default(),
        );
        let mut speech = Speech::default();
        let mut prefs = DesktopPreferences::default();
        speech.start(&mut r, &prefs);
        assert!(r.speech.is_some());
        speech.command(&mut r, &prefs, "p");
        assert!(speech.paused());
        prefs.voice = system_voices().pop();
        assert_eq!(prefs.voice.as_deref(), Some("Arabic"));
        let _ = fs::remove_file("input");
        speech.command(&mut r, &prefs, "p");
        for _ in 0..200 {
            if fs::read_to_string("input").is_ok_and(|text| text == "مرحبا بالعالم") {
                break;
            }
            std::thread::sleep(Duration::from_millis(10));
        }
        speech.command(&mut r, &prefs, "r");
        assert_eq!(fs::read_to_string("input").unwrap(), "مرحبا بالعالم");
        let args = fs::read_to_string("args").unwrap();
        assert!(args.contains("-v Arabic") && !args.contains("مرحبا"));
        assert!(speech.process.is_none() && r.speech.is_none());
    }

    #[test]
    fn empty_chapter_does_not_skip_to_another_chapter() {
        let mut r = ReaderModel::default();
        r.info.has_next = true;
        let mut speech = Speech::default();
        speech.start(
            &mut r,
            &DesktopPreferences {
                auto_advance: true,
                ..Default::default()
            },
        );
        assert_eq!(speech.error, Some("readAloud.noReadableText"));
        assert!(r.speech.is_none() && !speech.advance);
    }

    #[test]
    fn paused_navigation_skips_images_and_stop_clears_highlight() {
        let mut r = grimoire_reader::samples::model(
            "<p>One</p><img src='image.png'><p>Two</p>",
            "Chapter",
            1,
            1,
            Default::default(),
        );
        let pages = r.chapter_text().pages();
        let last = pages.last().unwrap().0;
        r.set_speech(Some(SpokenRange {
            ordinal: pages[0].0,
            chars: None,
        }));
        let mut speech = Speech::default();
        speech.paused = true;
        let p = DesktopPreferences::default();
        speech.command(&mut r, &p, ".");
        assert!(speech.paused());
        assert_eq!(r.speech.unwrap().ordinal, last);
        speech.command(&mut r, &p, ",");
        assert_eq!(speech.page, 0);
        speech.command(&mut r, &p, "r");
        assert!(r.speech.is_none() && !speech.paused());
    }
}
