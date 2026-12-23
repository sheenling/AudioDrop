; AudioDrop desktop installer (NSIS 3.11, MUI2).
; Build: put the freshly built audiodrop.exe next to bundle\README.txt in one
; folder, then from the repo root run:
;   makensis.exe /DBUNDLEDIR=<that folder> desktop\installer\AudioDrop.nsi
; Output: dist\AudioDrop-windows-x64.exe

Unicode true
!include "MUI2.nsh"
!include "FileFunc.nsh"
!include "LogicLib.nsh"

!define APPNAME      "AudioDrop"
!define APPVERSION   "0.3.0"
!define PUBLISHER    "sheenling"
!define UNINSTKEY    "AudioDrop"
!define EXE          "audiodrop.exe"
; BUNDLEDIR = a folder holding audiodrop.exe + README.txt (see the header).
; Default points at the bundle/ folder in this directory; override with /DBUNDLEDIR=<folder>.
!ifndef BUNDLEDIR
    !define BUNDLEDIR "bundle"
!endif

Name "${APPNAME} ${APPVERSION}"
OutFile "..\..\dist\AudioDrop-windows-x64.exe"
; Per-user install: no UAC, and the folder is writable so settings.ini / audiodrop.log can live
; next to the exe (the app expects that). Program Files would be read-only for the app.
InstallDir "$LOCALAPPDATA\Programs\${APPNAME}"
InstallDirRegKey HKCU "Software\${APPNAME}" "InstallDir"
RequestExecutionLevel user
SetCompressor /SOLID lzma

VIProductVersion "${APPVERSION}.0"
VIAddVersionKey ProductName "${APPNAME}"
VIAddVersionKey FileVersion "${APPVERSION}"
VIAddVersionKey ProductVersion "${APPVERSION}"
VIAddVersionKey CompanyName "${PUBLISHER}"
VIAddVersionKey LegalCopyright "Copyright 2026 the AudioDrop authors"
VIAddVersionKey FileDescription "${APPNAME} installer"

!define MUI_ABORTWARNING
!define MUI_FINISHPAGE_RUN "$INSTDIR\${EXE}"
!define MUI_FINISHPAGE_RUN_TEXT "$(RunAfter)"

!insertmacro MUI_PAGE_WELCOME
!insertmacro MUI_PAGE_COMPONENTS
!insertmacro MUI_PAGE_DIRECTORY
!insertmacro MUI_PAGE_INSTFILES
!insertmacro MUI_PAGE_FINISH

!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES

!insertmacro MUI_LANGUAGE "SimpChinese"
!insertmacro MUI_LANGUAGE "English"

LangString AppRunning ${LANG_SIMPCHINESE} "${APPNAME} 正在运行。请先从托盘图标退出，然后重新运行安装程序。"
LangString AppRunning ${LANG_ENGLISH}    "${APPNAME} is running. Quit it from the tray icon, then run this installer again."

; Installing over a running copy would hit a locked exe: File would fail or keep the old
; binary while the registry claims the new version.
!macro CheckRunning
    System::Call 'kernel32::OpenMutexW(i 0x00100000, i 0, w "Local\AudioDropInstance") p .r0'
    ${If} $0 != 0
        System::Call 'kernel32::CloseHandle(p r0)'
        MessageBox MB_ICONSTOP|MB_OK "$(AppRunning)" /SD IDOK
        Abort
    ${EndIf}
!macroend

LangString SecCore ${LANG_SIMPCHINESE} "${APPNAME} 主程序（必需）"
LangString SecCore ${LANG_ENGLISH}    "${APPNAME} core (required)"
LangString SecDesktop ${LANG_SIMPCHINESE} "桌面快捷方式"
LangString SecDesktop ${LANG_ENGLISH}    "Desktop shortcut"
LangString SecStartMenu ${LANG_SIMPCHINESE} "开始菜单快捷方式"
LangString SecStartMenu ${LANG_ENGLISH}    "Start menu shortcut"
LangString RunAfter ${LANG_SIMPCHINESE} "安装完成后运行 ${APPNAME}"
LangString RunAfter ${LANG_ENGLISH}    "Run ${APPNAME} after installation"

Section "!$(SecCore)" SEC_CORE
    SectionIn RO
    SetOutPath "$INSTDIR"
    File "${BUNDLEDIR}\audiodrop.exe"
    File "${BUNDLEDIR}\README.txt"
    File "${BUNDLEDIR}\LICENSE.txt"
    File "${BUNDLEDIR}\THIRD-PARTY-NOTICES.txt"
    WriteUninstaller "$INSTDIR\Uninstall.exe"

    ; Apps & features shows this as the installed size; without it the Size column is blank.
    ${GetSize} "$INSTDIR" "/S=0K" $0 $1 $2
    WriteRegDWORD HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\${UNINSTKEY}" \
        "EstimatedSize" $0

    ; Add/Remove Programs entry (per-user install → HKCU)
    WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\${UNINSTKEY}" \
        "DisplayName" "${APPNAME} ${APPVERSION}"
    WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\${UNINSTKEY}" \
        "DisplayVersion" "${APPVERSION}"
    WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\${UNINSTKEY}" \
        "Publisher" "${PUBLISHER}"
    WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\${UNINSTKEY}" \
        "DisplayIcon" '"$INSTDIR\${EXE}"'
    WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\${UNINSTKEY}" \
        "InstallLocation" "$INSTDIR"
    WriteRegStr HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\${UNINSTKEY}" \
        "UninstallString" '"$INSTDIR\Uninstall.exe"'
    WriteRegDWORD HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\${UNINSTKEY}" \
        "NoModify" 1
    WriteRegDWORD HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\${UNINSTKEY}" \
        "NoRepair" 1

    ; Remember the chosen directory for the next run/upgrade
    WriteRegStr HKCU "Software\${APPNAME}" "InstallDir" $INSTDIR
SectionEnd

Section "$(SecDesktop)" SEC_DESKTOP
    CreateShortcut "$DESKTOP\${APPNAME}.lnk" "$INSTDIR\${EXE}"
SectionEnd

Section "$(SecStartMenu)" SEC_STARTMENU
    CreateDirectory "$SMPROGRAMS\${APPNAME}"
    CreateShortcut "$SMPROGRAMS\${APPNAME}\${APPNAME}.lnk" "$INSTDIR\${EXE}"
    CreateShortcut "$SMPROGRAMS\${APPNAME}\Uninstall ${APPNAME}.lnk" "$INSTDIR\Uninstall.exe"
SectionEnd

LangString UnDesc ${LANG_SIMPCHINESE} "卸载 ${APPNAME}"
LangString UnDesc ${LANG_ENGLISH}    "Uninstall ${APPNAME}"

Function .onInit
    !insertmacro CheckRunning
FunctionEnd

Function un.onInit
    !insertmacro CheckRunning
FunctionEnd

Section "Uninstall"
    Delete "$INSTDIR\${EXE}"
    Delete "$INSTDIR\README.txt"
    Delete "$INSTDIR\LICENSE.txt"
    Delete "$INSTDIR\THIRD-PARTY-NOTICES.txt"
    Delete "$INSTDIR\settings.ini"
    Delete "$INSTDIR\audiodrop.log"
    Delete "$INSTDIR\Uninstall.exe"
    RMDir "$INSTDIR"
    Delete "$DESKTOP\${APPNAME}.lnk"
    RMDir /r "$SMPROGRAMS\${APPNAME}"
    DeleteRegKey HKCU "Software\Microsoft\Windows\CurrentVersion\Uninstall\${UNINSTKEY}"
    DeleteRegKey HKCU "Software\${APPNAME}"
SectionEnd
