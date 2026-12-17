use crate::SidecarManager;
use serde_json::json;
use std::sync::Arc;
use tauri::{State, WebviewWindow};

const UNLOCK: &str = "verifiedShelfUnlock";

// Only the native prompt may issue this RPC. No caller-supplied success flag.
pub fn check_public_method(method: &str) -> Result<(), String> {
    if method == UNLOCK || method == "shelfChallenge" {
        return Err("Reserved method".into());
    }
    Ok(())
}

#[tauri::command]
pub async fn biometric_available(window: WebviewWindow) -> bool {
    verify(window, None).await
}

#[tauri::command]
pub async fn biometric_authenticate(
    window: WebviewWindow,
    sidecar: State<'_, Arc<SidecarManager>>,
    reason: String,
) -> Result<bool, String> {
    if reason.trim().is_empty() || reason.contains('\0') {
        return Ok(false);
    }
    let challenge = sidecar.query("shelfChallenge", json!({})).await?;
    if !challenge.is_string() || !verify(window, Some(reason)).await {
        return Ok(false);
    }
    sidecar
        .call(UNLOCK, json!({"challenge": challenge}))
        .await?;
    Ok(true)
}

#[cfg(target_os = "windows")]
async fn verify(window: WebviewWindow, reason: Option<String>) -> bool {
    use windows::Security::Credentials::UI::{
        UserConsentVerificationResult as ResultCode, UserConsentVerifier as Verifier,
        UserConsentVerifierAvailability as Availability,
    };
    use windows::Win32::System::WinRT::IUserConsentVerifierInterop;
    let Ok(check) = Verifier::CheckAvailabilityAsync() else {
        return false;
    };
    if !matches!(check.await, Ok(Availability::Available)) {
        return false;
    }
    let operation = {
        let Ok(factory) = windows::core::factory::<Verifier, IUserConsentVerifierInterop>() else {
            return false;
        };
        let Ok(hwnd) = window.hwnd() else {
            return false;
        };
        let Some(reason) = reason else { return true };
        // SAFETY: Tauri owns this live window and the operation returns the WinRT result enum.
        let operation: windows::core::Result<windows_future::IAsyncOperation<ResultCode>> = unsafe {
            factory.RequestVerificationForWindowAsync(hwnd, &windows::core::HSTRING::from(reason))
        };
        let Ok(operation) = operation else {
            return false;
        };
        operation
    };
    matches!(operation.await, Ok(ResultCode::Verified))
}

#[cfg(target_os = "macos")]
async fn verify(_: WebviewWindow, reason: Option<String>) -> bool {
    extern "C" {
        fn grimoire_touch_id(reason: *const std::ffi::c_char) -> i32;
    }
    tauri::async_runtime::spawn_blocking(move || {
        let Ok(text) = reason.map(std::ffi::CString::new).transpose() else {
            return false;
        };
        // SAFETY: the string stays live until the synchronous function returns.
        unsafe { grimoire_touch_id(text.as_ref().map_or(std::ptr::null(), |s| s.as_ptr())) == 1 }
    })
    .await
    .unwrap_or(false)
}

#[cfg(not(any(target_os = "macos", target_os = "windows")))]
async fn verify(_: WebviewWindow, _: Option<String>) -> bool {
    false
}

#[test]
fn only_native_prompt_can_unlock_without_pin() {
    assert!(check_public_method("verifiedShelfUnlock").is_err());
    assert!(check_public_method("shelfChallenge").is_err());
    assert!(check_public_method("unlockHiddenShelves").is_ok());
}
