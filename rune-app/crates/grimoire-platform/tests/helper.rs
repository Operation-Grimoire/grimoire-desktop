#![cfg(feature = "browser-helper")]

use std::{
    io::Write,
    process::{Command, Stdio},
};

#[test]
fn invalid_request_exits_before_opening_a_window() {
    let mut helper = Command::new(env!("CARGO_BIN_EXE_grimoire-source-browser"))
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .unwrap();
    helper.stdin.take().unwrap().write_all(
        br#"{"sourceId":"demo","url":"file:///invalid","title":"Test","sites":["example.org"]}"#
    ).unwrap();
    let result = helper.wait_with_output().unwrap();
    assert!(!result.status.success());
    assert!(result.stdout.is_empty());
    assert!(String::from_utf8_lossy(&result.stderr).contains("invalid source URL"));
}
