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
    page: usize,
    started: Option<Instant>,
    words: Vec<(usize, usize)>,
    pub advance: bool,
    pub failed: bool,
    paused: bool,
}

fn engine(p: &DesktopPreferences) -> Command {
    let rate = p.rate.unwrap_or(10).clamp(5, 30);
    let pitch = p.pitch.unwrap_or(10).clamp(1, 20);
    #[cfg(target_os = "windows")]
    {
        let mut cmd = Command::new("powershell");
        cmd.env("GRIMOIRE_VOICE",p.voice.as_deref().unwrap_or_default())
            .env("GRIMOIRE_RATE",(rate-10).clamp(-10,10).to_string())
            .env("GRIMOIRE_PITCH",((pitch-10)*5).to_string())
            .args(["-NoProfile","-NonInteractive","-Command",r#"Add-Type -AssemblyName System.Speech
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
        if let Some(name) = &p.voice {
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
        self.paused = false;
        self.advance = false;
        self.started = None;
    }
    pub fn toggle(&mut self, r: &mut ReaderModel, p: &DesktopPreferences) {
        if self.process.is_some() {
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
                let next = if key == "," {
                    self.page.saturating_sub(1)
                } else {
                    self.page + 1
                };
                if next < r.chapter_text().pages().len() {
                    self.stop();
                    self.page = next;
                    self.play(r, p);
                }
            }
            _ => return false,
        }
        true
    }
    pub fn paused(&self) -> bool {
        self.paused
    }
    pub fn start(&mut self, r: &mut ReaderModel, p: &DesktopPreferences) {
        let pos = r.checkpoint().paragraph_index;
        self.page = r.chapter_text().pages().partition_point(|(o, _)| *o < pos);
        self.play(r, p);
    }
    fn play(&mut self, r: &mut ReaderModel, p: &DesktopPreferences) {
        self.failed = false;
        let pages = r.chapter_text().pages();
        while self.page < pages.len() && pages[self.page].1.trim().is_empty() {
            self.page += 1;
        }
        let Some((ordinal, text)) = pages.get(self.page) else {
            r.set_speech(None);
            if p.auto_advance && r.info.has_next {
                self.advance = true;
                r.push_event(ReaderEvent::NextChapter);
            }
            return;
        };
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
            self.failed = true;
            r.set_speech(None);
            return;
        };
        let mut stdin = child.stdin.take().expect("piped voice input");
        let bytes = text.as_bytes().to_vec();
        std::thread::spawn(move || {
            let _ = stdin.write_all(&bytes);
        });
        self.process = Some(child);
        self.started = Some(Instant::now());
        self.words.clear();
        let mut start = None;
        for (i, ch) in text.chars().chain([' ']).enumerate() {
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
        let Some(child) = self.process.as_mut() else {
            return false;
        };
        tx.wake_after(Duration::from_millis(70));
        match child.try_wait() {
            Ok(None) => {
                let elapsed = self.started.unwrap().elapsed().as_secs_f32();
                let index = (elapsed * p.rate.unwrap_or(10) as f32 * 17. / 60.) as usize;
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
            Ok(Some(status)) if status.success() => {
                self.process = None;
                self.page += 1;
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
                    checkpoint,
                    recording: !r.info.incognito,
                    final_save: top == TopOfPage::End,
                }));
                if top == TopOfPage::End && !r.info.incognito {
                    r.push_event(ReaderEvent::Progress(ProgressEvent::ChapterRead));
                    r.push_event(ReaderEvent::Progress(ProgressEvent::ReadingPaused));
                }
                self.play(r, p);
                true
            }
            _ => {
                self.stop();
                self.failed = true;
                r.set_speech(None);
                true
            }
        }
    }
}
