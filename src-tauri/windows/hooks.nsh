; Included in Tauri's NSIS installer by bundle.windows.nsis.installerHooks.

; Windows caches icons by path, so shortcuts can keep the old icon after an update replaces the .exe.
; SHCNE_ASSOCCHANGED (0x08000000) with SHCNF_IDLIST (0) tells the shell to drop its cached icons.
!macro NSIS_HOOK_POSTINSTALL
  System::Call 'shell32::SHChangeNotify(i 0x08000000, i 0, p 0, p 0)'
!macroend
