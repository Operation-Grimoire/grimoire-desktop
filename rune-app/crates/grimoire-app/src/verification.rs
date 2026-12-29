//! Capture the native parent on the event thread before the asynchronous prompt.
pub fn window() -> isize {
    #[cfg(windows)]
    // SAFETY: reads the active window of this thread, never dereferenced by Rust.
    unsafe {
        windows::Win32::UI::Input::KeyboardAndMouse::GetActiveWindow().0 as isize
    }
    #[cfg(not(windows))]
    {
        0
    }
}
#[cfg(target_os = "windows")]
pub async fn verify(window: isize, reason: Option<String>) -> bool {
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
        let hwnd = windows::Win32::Foundation::HWND(window as *mut _);
        if hwnd.0.is_null() {
            return false;
        };
        let Some(reason) = reason else { return true };
        // SAFETY: Rune owns this live window and the operation returns the WinRT result enum.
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
pub async fn verify(_: isize, reason: Option<String>) -> bool {
    unsafe extern "C" {
        fn grimoire_touch_id(reason: *const std::ffi::c_char) -> i32;
    }
    tokio::task::spawn_blocking(move || {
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
pub async fn verify(_: isize, _: Option<String>) -> bool {
    false
}
