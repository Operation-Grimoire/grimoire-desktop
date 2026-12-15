; Included in Tauri's NSIS installer by bundle.windows.nsis.installerHooks.

; Windows caches icons by path, so shortcuts can keep the old icon after an update replaces the .exe.
; The app sends the notification that clears them. This installer cannot: it is a 32-bit process, and
; 64-bit Windows keeps the cached icons when a 32-bit process calls SHChangeNotify.
!macro NSIS_HOOK_POSTINSTALL
  ExecWait '"$INSTDIR\${MAINBINARYNAME}.exe" --refresh-icons'
!macroend
