; The stock per-user NSIS template migrates MainBinaryName and its shortcuts,
; handles /P /UPDATE /R and checks the new executable with Restart Manager.
!macro NSIS_HOOK_PREINSTALL
  ; Allow the previous host to finish draining the sidecar before replacement.
  ${If} $UpdateMode = 1
    nsExec::ExecToStack '"$SYSDIR\WindowsPowerShell\v1.0\powershell.exe" -NoProfile -NonInteractive -Command "Get-Process grimoire-desktop,grimoire-app -ErrorAction SilentlyContinue | Wait-Process -Timeout 30"'
    Pop $0
    Pop $1
  ${EndIf}
  !insertmacro CheckIfAppIsRunning "$INSTDIR\grimoire-desktop.exe" "${PRODUCTNAME}"
!macroend

!macro NSIS_HOOK_POSTINSTALL
  ; Keep the old path working for pinned links outside the installer's control.
  Delete "$INSTDIR\grimoire-desktop.exe"
  System::Call 'kernel32::CreateHardLinkW(w "$INSTDIR\grimoire-desktop.exe", w "$INSTDIR\${MAINBINARYNAME}.exe", p 0) i .r0'
  ${If} $0 = 0
    CopyFiles /SILENT "$INSTDIR\${MAINBINARYNAME}.exe" "$INSTDIR\grimoire-desktop.exe"
  ${EndIf}
  ExecWait '"$WINDIR\Sysnative\ie4uinit.exe" -show'
!macroend

!macro NSIS_HOOK_PREUNINSTALL
  Delete "$INSTDIR\grimoire-desktop.exe"
!macroend
